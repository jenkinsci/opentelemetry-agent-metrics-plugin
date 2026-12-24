package io.jenkins.plugins.onmonit;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import hudson.AbortException;
import hudson.EnvVars;
import hudson.remoting.Channel;
import hudson.remoting.VirtualChannel;
import io.jenkins.plugins.onmonit.exec.TempFiles;
import hudson.model.Computer;
import hudson.model.TaskListener;
import hudson.security.ACL;
import hudson.security.ACLContext;
import io.jenkins.plugins.onmonit.exec.ExecRemoteNodeExporterProcess;
import io.jenkins.plugins.onmonit.exec.ExecRemoteOtelContribProcess;
import io.jenkins.plugins.onmonit.util.AvailablePortRetriever;
import io.jenkins.plugins.onmonit.util.ComputerInfo;
import io.jenkins.plugins.onmonit.util.RemoteComputerInfoRetriever;
import jenkins.model.Jenkins;
import org.apache.commons.lang3.StringUtils;
import org.springframework.security.core.Authentication;
import org.jenkinsci.plugins.workflow.steps.BodyExecutionCallback;
import org.jenkinsci.plugins.workflow.steps.GeneralNonBlockingStepExecution;
import org.jenkinsci.plugins.workflow.steps.StepContext;
import org.jenkinsci.plugins.workflow.steps.SynchronousResumeNotSupportedException;
import hudson.FilePath;
import hudson.Launcher;
import hudson.model.Run;
import hudson.slaves.WorkspaceList;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.Serial;
import java.io.Serializable;
import java.io.StringWriter;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Starts node_exporter and otel-contrib, runs the body, and stops the processes again.
 *
 * <p>Detecting the agent, transferring binaries and waiting for both processes to become ready can take many seconds,
 * so it runs on a worker thread ({@link GeneralNonBlockingStepExecution}) rather than the CPS VM thread, which would
 * otherwise block every other {@code parallel} branch of the build (#126). {@link #stop(Throwable)} may therefore run
 * concurrently with a startup in progress; see {@link #cleanUp()}. For the same reason, stopping the processes once the
 * body has ended runs on a worker thread as well, after which the step completes with the body's outcome (#149); see
 * {@link BodyCallback}. The flags the threads share have a lock of their own, {@link #flags}, which no kill holds, so
 * that the body's end, and an abort during the body-end cleanup once its worker has started, never wait for a kill on
 * the CPS VM thread. An abort before that, or while the body runs, still stops the processes on it, in {@link
 * #stop(Throwable)}.
 */
public class ONMonitoringStepExecution extends GeneralNonBlockingStepExecution implements LauncherProvider {

	@Serial
	private static final long serialVersionUID = 1L;

	private int port;

	private boolean debug;

	private boolean launchCollector;

	private String dashboardUrl;

	private String neAdditionalOptions;

	private String ocAdditionalOptions;

	private String neCookie;

	private String ocCookie;

	@CheckForNull
	private String nodeName;

	private static final Logger LOGGER = Logger.getLogger(ONMonitoringStepExecution.class.getName());

	/** How often to retry starting node_exporter on another port after its port was taken. */
	private static final int PORT_RETRIES = 3;

	private static final ONTemplating templating = new ONTemplating();

	/**
	 * The proxy for the real remote node_exporter process that is on the other side of the channel (as the process needs to
	 * run on a remote machine)
	 */
	private transient volatile RemoteNodeExporterProcess nodeExporter = null;

	/**
	 * The proxy for the real remote otel-contrib process that is on the other side of the channel (as the process needs to
	 * run on a remote machine)
	 */
	private transient volatile RemoteOtelContribProcess otelContrib = null;

	/**
	 * Guards {@link #stopping}, {@link #bodyEnded}, {@link #bodyOutcome}, {@link #bodyEndCleanup}, {@link
	 * #bodyEndCleanupStarted} and {@link #completed}, and the decisions taken on them: whether to start the body, whether a restart stops its own
	 * processes, and whether the body-end cleanup or {@link #stop(Throwable)} completes the step. Unlike the
	 * execution's own monitor, which {@link #cleanUp()} holds while it kills the processes, possibly over a slow agent
	 * channel, it is only ever held briefly, so that the CPS VM thread, which takes it in {@link #stop(Throwable)} and
	 * {@link #endBody}, never waits for a kill. Recreated by {@link #readResolve()}.
	 */
	private transient Object flags = new Object();

	/**
	 * Set by {@link #stop(Throwable)} before it interrupts a startup in progress, which then launches nothing more, see
	 * {@link #checkNotStopping()}. A startup that finishes launching after this is set cleans up itself instead of
	 * running the body.
	 */
	private transient volatile boolean stopping;

	/**
	 * Set when the body has ended. After a controller restart the processes are restarted while the body runs; a
	 * restart that finishes launching after this is set cleans up itself, as nothing else would stop those processes.
	 */
	private transient volatile boolean bodyEnded;

	/**
	 * Set once the body has been started, and saved with the program, unlike {@link #blocksRestart()}'s state alone:
	 * that is also true while {@link #onResume()} restarts the processes, so if the controller goes down hard during
	 * that restart, the next resume must not take the body for one that never started. {@code false} in executions
	 * saved before this field was added, which then resume as before.
	 *
	 * <p>Set by {@link BodyCallback#onStart} (or, in executions saved with it, the legacy {@link Callback#onStart}) as
	 * the body launches, on the CPS VM thread, which also saves the program: every saved program that contains the body
	 * has it set, and one saved before the body launched does not.
	 */
	private volatile boolean bodyStarted;

	/**
	 * Set in the constructor, and saved with the program: {@code false} only in executions saved by a version that did
	 * not record {@link #bodyStarted}, for which {@link #onResume()} has to go by {@link #blocksRestart()} alone.
	 */
	private boolean tracksBodyStart;

	/**
	 * How the body ended, saved with the program from the moment it ended until the step completes. The processes are
	 * stopped on a worker thread before the step completes; if the controller goes down meanwhile, {@link #onResume()}
	 * finishes that instead of restarting the processes for a body that has already ended. {@code null} while the body
	 * runs, and always in executions that use the legacy {@link Callback}.
	 */
	@CheckForNull
	private volatile BodyOutcome bodyOutcome;

	/**
	 * The worker stopping the processes once the body has ended, which {@link #stop(Throwable)} cancels. Tracked here
	 * rather than through {@link #run}, whose single task a restart or the start-up may still be using.
	 */
	@CheckForNull
	private transient Future<?> bodyEndCleanup;

	/**
	 * Set by {@link #finishBody} once it has got past its check of {@link #stopping}, after which it stops the processes
	 * whatever happens. Until then, cancelling {@link #bodyEndCleanup} may keep it from ever running, so {@link
	 * #stop(Throwable)} stops them itself.
	 */
	private transient boolean bodyEndCleanupStarted;

	/**
	 * Set while the body-end cleanup is queued or running. A safe restart waits for it, see {@link #blocksRestart()}:
	 * {@link GeneralNonBlockingStepExecution#blocksRestart()} only knows of tasks started through {@link #run}.
	 */
	private transient volatile boolean bodyEndCleanupPending;

	/** Set when the body-end cleanup has completed the step, after which {@link #stop(Throwable)} has nothing to do. */
	private transient boolean completed;

	ONMonitoringStepExecution(StepContext context, int port, boolean debug, boolean launchCollector, String dashboardUrl, String neAdditionalOptions, String ocAdditionalOptions) {
		super(context);
		this.port = port;
		this.debug = debug;
		this.launchCollector = launchCollector;
		this.dashboardUrl = dashboardUrl;
		this.neAdditionalOptions = neAdditionalOptions;
		this.ocAdditionalOptions = ocAdditionalOptions;
		this.neCookie = UUID.randomUUID().toString();
		this.ocCookie = UUID.randomUUID().toString();
		this.tracksBodyStart = true;
	}

	protected Object readResolve() {
		flags = new Object();
		return this;
	}

	@Override
	public boolean start() throws Exception {
		run(this::doStart);
		return false;
	}

	/**
	 * Runs on a worker thread: starts the processes, then the body. On failure the processes started so far are
	 * stopped and the exception is rethrown, so that {@link GeneralNonBlockingStepExecution} fails the step.
	 */
	private void doStart() throws Exception {
		// Kept for the cleanup below, as for a restart: an abort fails the step at once, and the enclosing node block
		// may then end while the start-up is still under way. The step context can then no longer provide a launcher,
		// without which whatever the start-up launched meanwhile would be left running, nor the workspace, from whose
		// temporary directory a collector killed by its cookie has its config deleted.
		Launcher launcher = null;
		FilePath tmpDir = null;

		if (launchCollector) {
			// Outside the try: nothing has been launched yet, so there is nothing to clean up if this fails.
			launcher = getLauncher();
			if (launcher == null) {
				throw new AbortException("onMonit must run inside a node block to start node_exporter and "
						+ "otelcol-contrib. Use launchCollector: false to skip collector startup.");
			}
			tmpDir = fallbackTempDir();
		}

		try {
			initRemoteProcesses();
			addActionOnce();
			// Check and start under the lock stop() sets the flag with, so a concurrent stop() either prevents the
			// body from starting or comes after it. Starting the body only queues it on the CPS VM thread.
			synchronized (flags) {
				if (!stopping) {
					getContext().newBodyInvoker().
							withCallback(new BodyCallback(this)).start();
					return;
				}
			}
			throw new InterruptedException("onMonit was stopped while starting");
		} catch (Exception e) {
			cleanUpAfterFailedStart(launcher, tmpDir);
			throw e;
		}
	}

	private void cleanUpAfterFailedStart(@CheckForNull Launcher launcher, @CheckForNull FilePath tmpDir) {
		cleanUpQuietly(Messages.ONMonitoringStep_CouldNotStartProcesses(), "Could not clean up after a failed onMonit start",
				launcher, tmpDir);
	}

	/**
	 * Prints {@code buildLogLine} (unless {@code null}) and runs {@link #cleanUp()}, logging {@code failureMessage}
	 * instead of throwing if either fails. An abort interrupts the calling thread; the flag is cleared meanwhile, so
	 * that the remote kill calls are not cut short, and restored afterwards.
	 */
	private void cleanUpQuietly(@CheckForNull String buildLogLine, String failureMessage) {
		cleanUpQuietly(buildLogLine, failureMessage, null, null);
	}

	/**
	 * Like {@link #cleanUpQuietly(String, String)}, but if the cleanup fails, stops the processes with
	 * {@code fallback} (unless {@code null}), see {@link #stopWith(Launcher, FilePath)}. The step context resolves
	 * everything through the CPS thread of the enclosing {@code node} body, so once that block has ended every lookup,
	 * including the ones for the launcher and the workspace, fails with {@code IOException: cannot find current
	 * thread}; a launcher and a temporary directory obtained earlier still work.
	 */
	private void cleanUpQuietly(@CheckForNull String buildLogLine, String failureMessage, @CheckForNull Launcher fallback,
			@CheckForNull FilePath fallbackTmpDir) {
		boolean interrupted = Thread.interrupted();
		try {
			if (buildLogLine != null) {
				getListener().getLogger().println(buildLogLine);
			}
			cleanUp();
		} catch (Exception x) {
			if (x instanceof InterruptedException) {
				interrupted = true;
			}
			if (fallback == null) {
				LOGGER.log(Level.WARNING, failureMessage, x);
			} else {
				LOGGER.log(Level.FINE, failureMessage + "; stopping the processes with the launcher looked up earlier", x);
				try {
					stopWith(fallback, fallbackTmpDir);
				} catch (Exception killFailure) {
					if (killFailure instanceof InterruptedException) {
						interrupted = true;
					}
					killFailure.addSuppressed(x);
					LOGGER.log(Level.WARNING, failureMessage, killFailure);
				}
			}
		} finally {
			if (interrupted) {
				Thread.currentThread().interrupt();
			}
		}
	}

	@Override
	public void stop(@NonNull Throwable cause) throws Exception {
		synchronized (flags) {
			if (completed) {
				// The body ended and its cleanup has completed the step: nothing left to stop.
				return;
			}
			stopping = true;
			if (bodyEndCleanup != null) {
				// The body has ended and a worker is to stop the processes. Cancelled under the lock, so that it sees
				// the interrupt once it sees the flag.
				bodyEndCleanup.cancel(true);
				if (bodyEndCleanupStarted) {
					// It finishes the cleanup itself, without completing the step. Waiting for it here would hold the
					// CPS VM thread for as long as a kill takes.
					super.stop(cause);
					return;
				}
				// It had not started: cancelled, it never will, or it returns at its first check. Stop the processes
				// here, while the step context can still provide what that takes.
				bodyEndCleanupPending = false;
			}
		}
		try {
			// Interrupts a startup in progress (which then cleans up itself as well) and fails the step.
			super.stop(cause);
		} finally {
			cleanUp();
		}
	}

	@Override
	public void onResume() {
		BodyOutcome outcome = bodyOutcome;
		if (outcome != null) {
			// Jenkins went down after the body had ended, while the processes were being stopped: there is nothing to
			// restart, just finish stopping them (those of an inbound agent may still be running) and complete the step.
			synchronized (flags) {
				bodyEnded = true;
				startBodyEndCleanup(outcome);
			}
			return;
		}
		if (stillStarting(tracksBodyStart, bodyStarted, blocksRestart())) {
			// Jenkins went down before the body started, while the processes were being started or before the start-up
			// had even begun, which cannot be resumed. Kill them before failing the step: once it has failed, the
			// enclosing node block may end, and with it the launcher.
			run(() -> {
				cleanUpQuietly(null, "Could not clean up onMonit processes started before a restart");
				getContext().onFailure(new SynchronousResumeNotSupportedException(getContext()));
			});
			return;
		}
		// The body is still running: restart the processes. Those from before the restart may still be running (on an
		// inbound agent, whose JVM survives the restart), so kill them first. This also covers a controller that went
		// down while an earlier resume was restarting them: blocksRestart() is then true, but the body was running.
		run(() -> {
			// Kept for the cleanups below: if the enclosing node block ends during the restart, the step context can no
			// longer provide a launcher, and without one the processes launched here would be left running. The same
			// goes for the workspace's temporary directory, from which a collector killed by its cookie has its config
			// deleted.
			Launcher launcher = null;
			FilePath tmpDir = null;
			try {
				launcher = getLauncher();
				tmpDir = fallbackTempDir();
				cleanUp(launcher);
				initRemoteProcesses();
			} catch (InterruptedException e) {
				// stop() interrupted the restart. Like doStart(), kill what was launched so far before passing it on.
				cleanUpQuietly(null, "Could not clean up after an interrupted onMonit restart", launcher, tmpDir);
				throw e;
			} catch (Exception x) {
				boolean ended;
				synchronized (flags) {
					ended = bodyEnded || stopping;
				}
				if (ended) {
					// The step is ending anyway, and the body-end cleanup (finishBody(), or onBodyEnd() with the legacy
					// Callback) may have killed the processes this restart was waiting for, which is why it failed: no
					// warning, just stop whatever was launched after that kill. The failure may still have had a cause of
					// its own, so record it.
					LOGGER.log(Level.FINE, "onMonit restart failed after the step had ended", x);
					cleanUpQuietly(null, "Could not clean up after onMonit ended during a failed restart", launcher, tmpDir);
					return;
				}
				// Losing metrics must not interrupt a body that may have been running for hours: stop what was started,
				// then warn and carry on. Clean up first, as the listener lookup fails once the node block has ended.
				cleanUpQuietly(null, "Could not clean up after a failed onMonit restart", launcher, tmpDir);
				try {
					TaskListener listener = getListener();
					x.printStackTrace(listener.getLogger());
					listener.getLogger().println(Messages.ONMonitoringStep_CouldNotRestartProcesses());
				} catch (IOException lookupFailure) {
					lookupFailure.addSuppressed(x);
					LOGGER.log(Level.FINE, "onMonit ended while reporting a failed restart", lookupFailure);
				}
				return;
			}
			// Checked under the lock the body's end sets the flag with: either it comes later and its cleanup stops the
			// processes, which are registered by now, or they are stopped here.
			synchronized (flags) {
				if (!bodyEnded && !stopping) {
					return;
				}
			}
			cleanUpQuietly(null, "Could not clean up after onMonit ended during a restart", launcher, tmpDir);
		});
	}

	/**
	 * Whether {@link #onResume()} finds the step still starting, which cannot be resumed, rather than with its body
	 * running. Once the body's start is recorded, that decides: {@link #blocksRestart()} is also true while an earlier
	 * resume restarts the processes, and still false if the controller went down after the start-up was queued but
	 * before its worker thread ran. Without that record, as in executions saved by earlier versions, it decides.
	 */
	static boolean stillStarting(boolean tracksBodyStart, boolean bodyStarted, boolean blocksRestart) {
		return tracksBodyStart ? !bodyStarted : blocksRestart;
	}

	/**
	 * Used by executions saved before {@link BodyCallback} replaced it, which still refer to it: stops the processes on
	 * the CPS VM thread once the body has ended.
	 *
	 * @deprecated use {@link BodyCallback}.
	 */
	@Deprecated
	private static class Callback extends BodyExecutionCallback.TailCall {

		@Serial
		private static final long serialVersionUID = 1L;

		private final ONMonitoringStepExecution execution;

		Callback (ONMonitoringStepExecution execution) {
			this.execution = execution;
		}

		@Override
		public void onStart(StepContext context) {
			execution.bodyStarted = true;
		}

		@Override
		protected void finished(StepContext context) throws Exception {
			execution.onBodyEnd();
		}

	}

	/**
	 * Stops the processes once the body has ended, on the CPS VM thread, for executions saved with the legacy {@link
	 * Callback}, and has a restart still in progress stop its own.
	 */
	private void onBodyEnd() throws Exception {
		synchronized (flags) {
			bodyEnded = true;
		}
		cleanUpAtBodyEnd(null);
	}

	/**
	 * Records the start and the end of the body, and stops the processes once it has ended. Its methods run on the CPS
	 * VM thread, which runs every branch of the build, so stopping the processes, which may wait on a slow agent
	 * channel or a process that is slow to exit, is handed to a worker thread, as {@link
	 * GeneralNonBlockingStepExecution.TailCall} does. That class cannot be used here: it is bound to the execution
	 * without saving the body's outcome, which {@link #onResume()} needs after a restart during the cleanup.
	 */
	private static class BodyCallback extends BodyExecutionCallback {

		@Serial
		private static final long serialVersionUID = 1L;

		private final ONMonitoringStepExecution execution;

		BodyCallback(ONMonitoringStepExecution execution) {
			this.execution = execution;
		}

		@Override
		public void onStart(StepContext context) {
			execution.bodyStarted = true;
		}

		@Override
		public void onSuccess(StepContext context, Object result) {
			execution.endBody(new BodyOutcome(result, null));
		}

		@Override
		public void onFailure(StepContext context, Throwable t) {
			execution.endBody(new BodyOutcome(null, t));
		}

	}

	/**
	 * Runs on the CPS VM thread when the body has ended: records how, so that it is saved with the program, and has a
	 * worker thread stop the processes and complete the step. Only takes {@link #flags}, which no kill holds. Setting
	 * {@link #bodyEnded} under it has a restart still in progress stop its own processes.
	 */
	private void endBody(BodyOutcome outcome) {
		synchronized (flags) {
			bodyEnded = true;
			bodyOutcome = outcome;
			if (stopping) {
				// stop() came first: it has failed the step and stopped the processes.
				return;
			}
			startBodyEndCleanup(outcome);
		}
	}

	/** Has a worker thread run {@link #finishBody}, as the build's user, like {@link #run}. Called under {@link #flags}. */
	private void startBodyEndCleanup(BodyOutcome outcome) {
		Authentication auth = Jenkins.getAuthentication2();
		bodyEndCleanupPending = true;
		bodyEndCleanup = bodyEndExecutor().submit(() -> {
			try (ACLContext ignored = ACL.as2(auth)) {
				finishBody(outcome);
			}
		});
	}

	/**
	 * Also true while the processes are being stopped once the body has ended, so that a safe restart waits for that
	 * rather than cutting it short: {@link #onResume()} could finish it, but without the body's result, which is not
	 * saved, and without the processes' temporary files, which only the live process objects know of.
	 */
	@Override
	public boolean blocksRestart() {
		return super.blocksRestart() || bodyEndCleanupPending;
	}

	@Override
	public String getStatus() {
		return bodyEndCleanupPending ? "stopping node_exporter and otel-contrib after the body ended" : super.getStatus();
	}

	/** The threads the body-end cleanup runs on; tests may delay it. */
	ExecutorService bodyEndExecutor() {
		return Computer.threadPoolForRemoting;
	}

	/**
	 * Runs on a worker thread: stops the processes, then completes the step with the body's outcome. As with {@link
	 * GeneralNonBlockingStepExecution.TailCall}, a failure to stop them fails a step whose body succeeded, and is
	 * added to the failure of one whose body failed.
	 *
	 * <p>If {@link #stop(Throwable)} comes before this has started, it stops the processes itself, and this returns at
	 * once. If it comes later, it fails the step and interrupts this thread, which may cut the kills short, making
	 * {@link #cleanUp()} throw. They are then retried, with the launcher and temporary directory looked up first, as
	 * the step context can no longer provide them once the enclosing {@code node} block has ended.
	 */
	private void finishBody(BodyOutcome outcome) {
		try {
			stopAndComplete(outcome);
		} finally {
			bodyEndCleanupPending = false;
		}
	}

	private void stopAndComplete(BodyOutcome outcome) {
		// Looked up once, before the check below, for the cleanup and for its retry if stop() cuts it short: from the
		// check on, stop() interrupts this thread, and the lookups, which can block until the Pipeline program has been
		// loaded (CpsStepContext waits for the execution's program promise), must not be what it interrupts. An
		// interrupt before it just means that stop() has taken over.
		Launcher launcher = null;
		FilePath tmpDir = null;
		if (launchCollector) {
			try {
				launcher = getLauncher();
				tmpDir = fallbackTempDir();
			} catch (IOException e) {
				LOGGER.log(Level.FINE, "Could not look up the launcher for the onMonit body-end cleanup", e);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		}
		synchronized (flags) {
			if (stopping) {
				// stop() came before this started, and has stopped the processes itself.
				return;
			}
			bodyEndCleanupStarted = true;
		}
		Throwable cleanUpFailure = null;
		try {
			cleanUpAtBodyEnd(launcher);
		} catch (Throwable t) {
			cleanUpFailure = t;
		}
		synchronized (flags) {
			if (!stopping) {
				completed = true;
				outcome.complete(getContext(), cleanUpFailure);
				return;
			}
		}
		if (cleanUpFailure == null) {
			// Done before the interrupt could cut it short.
			return;
		}
		LOGGER.log(Level.FINE, "onMonit was stopped while stopping its processes", cleanUpFailure);
		cleanUpQuietly(null, "Could not clean up after onMonit was stopped while stopping its processes", launcher, tmpDir);
	}

	/** How the body ended: with a result, or with a failure. */
	private static final class BodyOutcome implements Serializable {

		@Serial
		private static final long serialVersionUID = 1L;

		/**
		 * The body's result, passed on as is. Not saved with the program, as it need not be serialisable (a
		 * {@code Matcher}, say, or a {@code JsonSlurper} map), just as {@code CpsStepContext} does not save its outcome:
		 * a step whose cleanup is cut short by a controller restart completes with {@code null}.
		 */
		@SuppressFBWarnings(value = "SE_TRANSIENT_FIELD_NOT_RESTORED", justification = "Not restored on purpose, see above")
		@CheckForNull
		private final transient Object result;

		@CheckForNull
		private final Throwable failure;

		BodyOutcome(@CheckForNull Object result, @CheckForNull Throwable failure) {
			this.result = result;
			this.failure = failure;
		}

		void complete(StepContext context, @CheckForNull Throwable cleanUpFailure) {
			if (failure != null) {
				if (cleanUpFailure != null && cleanUpFailure != failure) {
					failure.addSuppressed(cleanUpFailure);
				}
				context.onFailure(failure);
			} else if (cleanUpFailure != null) {
				context.onFailure(cleanUpFailure);
			} else {
				context.onSuccess(result);
			}
		}
	}

	static FilePath tempDir(FilePath ws) throws IOException, InterruptedException {
		FilePath tmpDir = WorkspaceList.tempDir(ws);
		if (tmpDir == null) {
			throw new IOException("Could not create a tempDirectory in " + ws);
		}
		tmpDir.mkdirs();
		return tmpDir;
	}

	/**
	 * Initializes the node_exporter and otel-contrib processes.
	 *
	 * @throws IOException
	 */
	private void initRemoteProcesses() throws IOException, InterruptedException {
		TaskListener listener = getListener();
		if (!launchCollector) {
			listener.getLogger().println("[on-monit] Skipping launch of node_exporter and otel-contrib processes.");
			return;
		}

		// TODO UI could be streamlined by unifying implementation (trying remote and fallback to upload)
		Run<?, ?> build = getBuild();
		FilePath workspace = getWorkspace();
		Launcher launcher = getLauncher();
		ComputerInfo info = RemoteComputerInfoRetriever.getRemoteInfo(launcher);
		Semaphore portSync = AvailablePortRetriever.getSyncOjbectForLauncher(launcher);
		Map<String, Throwable> faults = new LinkedHashMap<>();
		// The fields let stop() find the processes; stop() may also clear them concurrently, so use these locals here.
		RemoteNodeExporterProcess ne = null;
		RemoteOtelContribProcess oc = null;
		listener.getLogger().println("[on-monit] Detected agent info: " + info);
		listener.getLogger().println("[on-monit] Looking for node_exporter implementation...");
		for (RemoteNodeExporterProcessFactory factory : Jenkins.get().getExtensionList(RemoteNodeExporterProcessFactory.class)) {
			if (factory.isSupported(launcher, listener, info)) {
				try {
					listener.getLogger().println("[on-monit]   " + factory.getDisplayName());
					ne = factory.create(this, listener, info, tempDir(workspace), neCookie, getEffectiveNeAdditionalOptions(), debug);
					nodeExporter = ne;
					break;
				} catch (InterruptedException e) {
					// stop() interrupted the search: it is not a provider's failure.
					throw e;
				} catch (Throwable t) {
					faults.put(factory.getDisplayName(), t);
				}
			}
		}
		listener.getLogger().println("[on-monit] Looking for otel-contrib implementation...");
		for (RemoteOtelContribProcessFactory factory : Jenkins.get().getExtensionList(RemoteOtelContribProcessFactory.class)) {
			if (factory.isSupported(launcher, listener, info)) {
				try {
					listener.getLogger().println("[on-monit]   " + factory.getDisplayName());
					oc = factory.create(this, listener, info, tempDir(workspace), ocCookie, getEffectiveOcAdditionalOptions(), debug);
					otelContrib = oc;
					break;
				} catch (InterruptedException e) {
					throw e;
				} catch (Throwable t) {
					faults.put(factory.getDisplayName(), t);
				}
			}
		}
		if (ne == null) {
			listener.getLogger().println("[on-monit] FATAL: Could not find a suitable node_exporter provider");
			listener.getLogger().println("[on-monit] Diagnostic report");
			for (Map.Entry<String, Throwable> fault : faults.entrySet()) {
				listener.getLogger().println("[on-monit] * " + fault.getKey());
				StringWriter sw = new StringWriter();
				fault.getValue().printStackTrace(new PrintWriter(sw));
				for (String line : StringUtils.split(sw.toString(), "\n")) {
					listener.getLogger().println("[on-monit]     " + line);
				}
			}
			throw new RuntimeException("[on-monit] Could not find a suitable node_exporter provider.");
		}
		if (oc == null) {
			listener.getLogger().println("[on-monit] FATAL: Could not find a suitable otel-contrib provider");
			listener.getLogger().println("[on-monit] Diagnostic report");
			for (Map.Entry<String, Throwable> fault : faults.entrySet()) {
				listener.getLogger().println("[on-monit] * " + fault.getKey());
				StringWriter sw = new StringWriter();
				fault.getValue().printStackTrace(new PrintWriter(sw));
				for (String line : StringUtils.split(sw.toString(), "\n")) {
					listener.getLogger().println("[on-monit]     " + line);
				}
			}
			throw new RuntimeException("[on-monit] Could not find a suitable otel-contrib provider.");
		}
		int usedPort;
		checkNotStopping();
		// Acquire outside the try: an interrupted acquire must not release a permit it never got.
		portSync.acquire();
		try {
			usedPort = startNodeExporter(ne, launcher, listener);
		} finally {
			portSync.release();
			register(ne);
		}
		if (build == null) {
			throw new NullPointerException("build is null");
		}
		EnvVars environment = getEnvironment();
		if (nodeName == null) {
			// Not the NODE_NAME variable, which the Pipeline may override.
			Computer computer = getContext().get(Computer.class);
			nodeName = computer != null ? computer.getName() : null;
		}
		OtlpExporterSettings otlp = OtlpExporterSettings.resolve(environment);
		printOtlpWarnings(listener, otlp);
		OtlpHeaders.LaunchHeaders headers = new OtlpHeaders.LaunchHeaders(otlp.headers());
		String config = templating.renderTemplate(templating.getJobContext(build, environment, usedPort, otlp, headers, debug));
		if (debug) {
			listener.getLogger().println("[on-monit] otel-collector config:\n" + config);
		}
		checkNotStopping();
		try {
			oc.start(listener, config, headers.environment());
		} finally {
			register(oc);
		}
		listener.getLogger().println(Messages.ONMonitoringStep_Started());
	}

	/**
	 * Ends the start-up, or a restart, before it launches another process, once {@link #stop(Throwable)} has been
	 * called. An abort does not always reach the start-up as an interrupt: a source may report it as a failure of its
	 * own, with the interrupt flag cleared, after which the next source is tried, or the start-up may miss it
	 * altogether. It would then launch the processes after stop() has stopped what was launched so far, only for its
	 * own cleanup to kill them again.
	 */
	private void checkNotStopping() throws InterruptedException {
		if (stopping) {
			throw new InterruptedException("onMonit was stopped while starting");
		}
	}

	/**
	 * Records {@code ne} again once it has been started. A cleanup that ran meanwhile (for example the body-end
	 * cleanup, {@link #finishBody} or the legacy {@link #onBodyEnd()}, during a restart) stopped it before it was running and cleared the field, so without this the cleanup that
	 * follows could only kill the process by its cookie and would leave its temporary files behind.
	 */
	private synchronized void register(RemoteNodeExporterProcess ne) {
		nodeExporter = ne;
	}

	/** Like {@link #register(RemoteNodeExporterProcess)}: the collector's temporary files include the rendered config. */
	private synchronized void register(RemoteOtelContribProcess oc) {
		otelContrib = oc;
	}

	/**
	 * Starts node_exporter on the first free port from {@link #port}. The port is free when it is checked, but nothing
	 * reserves it, so another process may take it before node_exporter starts. In that case this searches again from
	 * the next port, up to {@value #PORT_RETRIES} times.
	 *
	 * @return the port node_exporter listens on.
	 */
	private int startNodeExporter(RemoteNodeExporterProcess ne, Launcher launcher, TaskListener listener)
			throws IOException, InterruptedException {
		int from = port;
		for (int retry = 0; ; retry++) {
			int usedPort = AvailablePortRetriever.getAvailablePort(launcher, from, port + 100).getPort();
			listener.getLogger().println("[on-monit] node_exporter will listen on " + usedPort);
			try {
				ne.start(listener, usedPort);
				return usedPort;
			} catch (PortInUseException e) {
				// Give up when the retries are used up, or when no port is left in the range to search.
				if (retry >= PORT_RETRIES || usedPort + 1 >= port + 100) {
					throw e;
				}
				listener.getLogger().println("[on-monit] port " + usedPort + " taken, retrying");
				from = usedPort + 1;
			}
		}
	}

	/**
	 * Prints the OTLP settings' warnings, and warns about otelcol options for an exporter the config no longer has.
	 * That only applies when the template picks the exporter from {@code otlpExporter} (the built-in one does); a
	 * custom template that hard-codes {@code otlp:} keeps the gRPC exporter and still needs such options.
	 */
	private void printOtlpWarnings(TaskListener listener, OtlpExporterSettings otlp) {
		for (String warning : otlp.warnings()) {
			listener.getLogger().println("[on-monit] " + warning);
		}
		String ocOptions = getEffectiveOcAdditionalOptions();
		String template = ONMonitConfig.get().getOtelConfigTemplate();
		boolean templateFollowsProtocol = template.isEmpty() || template.contains("otlpExporter");
		if (otlp.protocol() != OtlpProtocol.GRPC && templateFollowsProtocol
				&& ocOptions != null && ocOptions.contains("exporters.otlp.")) {
			listener.getLogger().println("[on-monit] WARNING: otel-contrib options set exporters.otlp.* but "
					+ "OTEL_EXPORTER_OTLP_PROTOCOL selects the otlphttp exporter; remove those options, "
					+ "otherwise the collector may fail to start");
		}
	}

	private String getEffectiveNeAdditionalOptions() {
		return StringUtils.isNotBlank(neAdditionalOptions) ? neAdditionalOptions : ONMonitConfig.get().getNeDefaultAdditionalOptions();
	}

	private String getEffectiveOcAdditionalOptions() {
		return StringUtils.isNotBlank(ocAdditionalOptions) ? ocAdditionalOptions : ONMonitConfig.get().getOcDefaultAdditionalOptions();
	}

	private void addActionOnce() throws IOException, InterruptedException {
		Run<?, ?> build = getBuild();
		ONTemplating.UrlContext urlContext = templating.getUrlContext(getEnvironment());
		build.addOrReplaceAction(new MonitoringAction(urlContext, dashboardUrl));
	}

	/**
	 * Shuts down the current remote processes. Safe to call more than once and from several threads: {@link #stop}
	 * and a failing startup may both call it. A process that was launched but not yet assigned to its field (or whose
	 * field an earlier call already cleared) is killed through its environment cookie.
	 */
	private void cleanUp() throws Exception {
		cleanUp(null);
	}

	/** Like {@link #cleanUp()}, with {@code launcher} if given, rather than looking one up. */
	private synchronized void cleanUp(@CheckForNull Launcher launcher) throws Exception {
		if (!launchCollector) {
			return;
		}

		Launcher cleanupLauncher = launcher;

		if (cleanupLauncher == null) {
			try {
				cleanupLauncher = getLauncher();
			} catch (IOException e) {
				LOGGER.log(Level.FINE, "Could not obtain the original launcher for cleanup", e);
				// Try the computer's current channel below, in case the agent reconnected.
			}
		}

		if (cleanupLauncher == null && nodeName != null) {
			Jenkins jenkins = Jenkins.get();
			Computer computer = jenkins.getComputer(nodeName);

			// Jenkins' built-in node is represented by Jenkins itself.
			if (computer == null && nodeName.equals(jenkins.getSelfLabel().getName())) {
				computer = jenkins.toComputer();
			}

			VirtualChannel channel = computer != null ? computer.getChannel() : null;

			if (channel != null) {
				cleanupLauncher = new Launcher.RemoteLauncher(TaskListener.NULL, channel, true);
			}
		}

		if (cleanupLauncher == null) {
			throw new IOException("Could not obtain a launcher for onMonit cleanup");
		}

		TaskListener listener = getContext().get(TaskListener.class);

		stopProcesses(listener, cleanupLauncher, this::workspaceTempDir);

		listener.getLogger().println(Messages.ONMonitoringStep_Stopped());
	}

	private void cleanUpAtBodyEnd(@CheckForNull Launcher launcher) throws Exception {
		if (isAgentUnavailable()) {
			getListener().getLogger().println(
					Messages.ONMonitoringStep_AgentUnavailable(nodeName));
			return;
		}

		try {
			cleanUp(launcher);
		} catch (IOException | RuntimeException e) {
			// The agent may have disconnected while the processes were being stopped.
			if (!isAgentUnavailable()) {
				throw e;
			}

			LOGGER.log(Level.FINE, "Agent disconnected while cleaning up onMonit processes", e);
			getListener().getLogger().println(
					Messages.ONMonitoringStep_AgentUnavailable(nodeName));
		}
	}

	private boolean isAgentUnavailable() {
		if (!launchCollector || nodeName == null) {
			return false;
		}

		Jenkins jenkins = Jenkins.get();
		Computer computer = jenkins.getComputer(nodeName);

		// Jenkins' built-in node is represented by Jenkins itself.
		if (computer == null && nodeName.equals(jenkins.getSelfLabel().getName())) {
			computer = jenkins.toComputer();
		}

		VirtualChannel channel = computer != null ? computer.getChannel() : null;

		// The computer may briefly return a channel that has already failed.
		return channel == null || channel instanceof Channel c && c.isClosingOrClosed();
	}



	/** The workspace's temporary directory, in which the collector's config lies. */
	@CheckForNull
	private FilePath workspaceTempDir() throws IOException, InterruptedException {
		FilePath workspace = getWorkspace();
		return workspace != null ? WorkspaceList.tempDir(workspace) : null;
	}

	/**
	 * The workspace's temporary directory, looked up as the start-up, a restart or the body-end cleanup begins, for
	 * the cleanups that may need it once the step context can no longer provide it, see {@link #cleanUpQuietly(String,
	 * String, Launcher, FilePath)}. {@code null} without processes to stop, and if the lookup fails
	 * (the workspace lookup throws while the agent is offline, unlike the launcher lookup), in which case a collector
	 * killed through its cookie keeps its config, as with {@link #deleteConfigByCookie}.
	 */
	@CheckForNull
	private FilePath fallbackTempDir() throws InterruptedException {
		if (!launchCollector) {
			return null;
		}
		try {
			return workspaceTempDir();
		} catch (IOException e) {
			LOGGER.log(Level.FINE, "Could not look up the workspace for an onMonit cleanup", e);
			return null;
		}
	}

	/** Looks up the directory in which the collector's config lies; it may be {@code null}. */
	@FunctionalInterface
	private interface TempDirLookup {
		@CheckForNull
		FilePath get() throws IOException, InterruptedException;
	}

	/**
	 * Like {@link #cleanUp()}, but without the step context: stops both processes with {@code launcher}, including
	 * deleting their temporary files, and forgets them. A collector killed through its cookie has its config deleted
	 * from {@code tmpDir}, the workspace's temporary directory, unless that is {@code null}.
	 */
	private synchronized void stopWith(Launcher launcher, @CheckForNull FilePath tmpDir) throws Exception {
		if (!launchCollector) {
			return;
		}
		stopProcesses(TaskListener.NULL, launcher, tmpDir != null ? () -> tmpDir : null);
	}

	/**
	 * Stops each process with {@code launcher}, through its environment cookie if it has no field. Each is stopped
	 * even if stopping the other fails, and the config of a collector killed through its cookie is deleted even if the
	 * kill fails; the first failure is thrown, with the others added as suppressed.
	 *
	 * @param tmpDir looks up the workspace's temporary directory, in which a collector killed through its cookie (after
	 *     a controller restart, for example) left its config, or {@code null} to leave it.
	 */
	private synchronized void stopProcesses(
			TaskListener listener,
			Launcher launcher,
			@CheckForNull TempDirLookup tmpDir)
			throws Exception {
		Exception failure = null;

		try {
			if (nodeExporter != null) {
				nodeExporter.stop(listener, launcher);
				nodeExporter = null;
			} else {
				killByCookie(launcher, ExecRemoteNodeExporterProcess.PROC_COOKIE_NAME, neCookie);
			}
		} catch (Exception e) {
			failure = e;
		}

		boolean byCookie = otelContrib == null;

		try {
			if (otelContrib != null) {
				otelContrib.stop(listener, launcher);
				otelContrib = null;
			} else {
				killByCookie(launcher, ExecRemoteOtelContribProcess.PROC_COOKIE_NAME, ocCookie);
			}
		} catch (Exception e) {
			failure = addFailure(failure, e);
		}

		if (byCookie) {
			// Delete the config even if killing the process failed.
			try {
				deleteConfigByCookie(tmpDir, launcher, listener);
			} catch (Exception e) {
				failure = addFailure(failure, e);
			}
		}

		if (failure != null) {
			throw failure;
		}
	}

	/** Returns {@code failure}, or {@code e} if there is none yet, with {@code e} added to {@code failure} as suppressed. */
	private static Exception addFailure(@CheckForNull Exception failure, Exception e) {
		if (failure == null) {
			return e;
		}
		failure.addSuppressed(e);
		return failure;
	}

	/**
	 * Deletes the config of a collector killed through its cookie. Its process field is gone, and with it the config's
	 * name, so this uses the name the cookie gives.
	 *
	 * <p>Only the directory lookup is allowed to fail: it does when the agent is offline, and a build that only lost
	 * metrics must not fail at the end for that. The kills before it need no more than a launcher, which is then one
	 * that does nothing.
	 */
	private void deleteConfigByCookie(
			@CheckForNull TempDirLookup lookup,
			Launcher launcher,
			TaskListener listener)
			throws IOException, InterruptedException {
		if (lookup == null) {
			return;
		}

		FilePath tmpDir;
		try {
			tmpDir = lookup.get();
		} catch (IOException e) {
			LOGGER.log(
					Level.WARNING,
					"Could not look up the workspace to delete the onMonit collector config",
					e);
			return;
		}

		if (tmpDir != null) {
			TempFiles.delete(
					tmpDir.child(ExecRemoteOtelContribProcess.configFileName(ocCookie)),
					launcher,
					listener);
		}
	}

	private static void killByCookie(Launcher launcher, String cookieName, String cookie)
			throws IOException, InterruptedException {
		Map<String, String> cookieEnv = new HashMap<>();
		cookieEnv.put(cookieName, cookie);
		launcher.kill(cookieEnv);
	}

	@Override
	public Launcher getLauncher() throws IOException, InterruptedException {
		return getContext().get(Launcher.class);
	}

	public TaskListener getListener() throws IOException, InterruptedException {
		return getContext().get(TaskListener.class);
	}

	/**
	 * The environment of this step: build-level variables, then the enclosing {@code node} block's computer
	 * variables (including agent node properties), then enclosing wrappers such as {@code withEnv} or a declarative
	 * {@code environment} block, with the innermost one winning.
	 */
	EnvVars getEnvironment() throws IOException, InterruptedException {
		EnvVars environment = getContext().get(EnvVars.class);
		return environment != null ? environment : getBuild().getEnvironment(getListener());
	}

	public Run<?, ?> getBuild() throws IOException, InterruptedException {
		return getContext().get(Run.class);
	}

	public FilePath getWorkspace() throws IOException, InterruptedException {
		return getContext().get(FilePath.class);
	}

}
