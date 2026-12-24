package io.jenkins.plugins.onmonit.exec;

import hudson.AbortException;
import hudson.FilePath;
import hudson.Launcher;
import hudson.Proc;
import hudson.model.TaskListener;
import hudson.util.ArgumentListBuilder;
import io.jenkins.plugins.onmonit.LauncherProvider;
import io.jenkins.plugins.onmonit.RemoteOtelContribProcess;
import io.jenkins.plugins.onmonit.util.ComputerInfo;
import org.apache.commons.io.output.TeeOutputStream;
import org.apache.commons.lang3.StringUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class ExecRemoteOtelContribProcess implements RemoteOtelContribProcess {

	/** What the collector prints when it is up. */
	static final String READY_LINE = "Everything is ready.";

	public static final String PROC_COOKIE_NAME = "_JENKINS_PM_OTEL_COLLECTOR_COOKIE";

	protected final LauncherProvider launcherProvider;

	protected final TaskListener listener;

	protected final ComputerInfo info;

	protected final FilePath temp;

	protected final Map<String, String> envOverrides;

	protected final boolean debug;

	private final String configTmpChild;

	private FilePath executableTmpChild;

	/** What the collector printed during start-up, for the tests: it keeps nothing after the ready line. */
	private volatile StartupOutput startupOutput;

	private final ArgumentListBuilder cmd;

	/** Set by {@link #start} on the thread that starts the process, and read by {@link #stop}, which may run on another. */
	private volatile boolean started;

	/** Set by {@link #stop}: a start in progress whose process then exits was stopped, rather than failing. */
	private volatile boolean stopped;

	ExecRemoteOtelContribProcess(LauncherProvider launcherProvider, TaskListener listener, ComputerInfo info, FilePath temp, String envCookie, String additionalOptions, boolean debug) throws Exception {
		this.launcherProvider = launcherProvider;
		this.listener = listener;
		this.info = info;
		this.temp = temp;
		this.envOverrides = Map.of(PROC_COOKIE_NAME, envCookie);
		this.debug = debug;
		FilePath configFile = temp.child(configFileName(envCookie));
		this.configTmpChild = configFile.getName();
		this.cmd = getCmd();
		if (StringUtils.isNotBlank(additionalOptions)) {
			cmd.addTokenized(additionalOptions);
		}
		cmd.add("--config=file:" + configFile.getRemote());
	}

	/**
	 * The name of the rendered config of the collector with environment cookie {@code envCookie}, in its temporary
	 * directory. It is named after the cookie, which is saved with the build, so that the config can still be deleted
	 * after a controller restart, when only the cookie is left to find the collector by.
	 */
	public static String configFileName(String envCookie) {
		return "otel-" + envCookie + ".yaml";
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	public void start(TaskListener listener, String config) throws IOException, InterruptedException {
		start(listener, config, Map.of());
	}

	@Override
	public void start(TaskListener listener, String config, Map<String, String> headerEnvironment)
			throws IOException, InterruptedException {
		Map<String, String> launchEnvironment = new HashMap<>(envOverrides);
		// Preserve literal dollars through both Jenkins' launcher macro expansion and the collector's expansion.
		headerEnvironment.forEach((name, value) -> launchEnvironment.put(name, value.replace("$", "$$$$")));
		this.started = true;
		this.stopped = false;

		FilePath configFile = temp.child(configTmpChild);
		configFile.write(config, StandardCharsets.UTF_8.name());

		StartupOutput output = new StartupOutput(READY_LINE);
		this.startupOutput = output;
		Proc proc = launcherProvider.getLauncher().launch()
				.cmds(cmd)
				.envs(launchEnvironment)
				.stdout(debug ? new TeeOutputStream(listener.getLogger(), output) : output)
				.stderr(debug ? new TeeOutputStream(listener.getLogger(), output) : output)
				.start();
		Instant timeout = Instant.now().plus(1, ChronoUnit.MINUTES);
		while (proc.isAlive() && Instant.now().isBefore(timeout)) {
			if (output.isReady()) {
				return;
			}
			Thread.sleep(100);
		}
		if (!proc.isAlive()) {
			awaitOutput(proc);
		}
		if (stopped && !proc.isAlive()) {
			// Killed by stop(), for example when the onMonit body ended during a restart: nothing to report.
			throw new AbortException("otelcol-contrib was stopped while starting");
		}
		if (proc.isAlive()) {
			if (!debug) {
				listener.getLogger().println("Failed to start otelcol-contrib, timeout after 1 minute: " + output);
			}
			throw new AbortException("Failed to start otelcol-contrib, timeout after 1 minute");
		}
		if (!debug) {
			listener.getLogger().println("Failed to start otelcol-contrib: " + output);
		}
		throw new AbortException("Failed to start otelcol-contrib");
	}

	/** The number of bytes of collector output the process keeps. */
	int retainedOutputSize() {
		StartupOutput output = startupOutput;
		return output == null ? 0 : output.size();
	}

	/**
	 * Waits until all output of the ended collector has arrived, before it is reported. On an agent, the process can
	 * be reported as ended while its last output, often the reason it ended, is still on its way to the controller:
	 * only {@link Proc#join()} waits for that.
	 */
	private static void awaitOutput(Proc proc) throws InterruptedException {
		try {
			proc.join();
		} catch (IOException e) {
			// The channel failed: report the output that has arrived.
		}
	}

	protected ArgumentListBuilder getCmd() throws IOException, InterruptedException {
		return new ArgumentListBuilder("win".equals(info.getOs()) ? "otelcol-contrib.exe" : "otelcol-contrib");
	}

	protected FilePath createTempExecutableFile() throws IOException, InterruptedException {
		FilePath result;
		if ("win".equals(info.getOs())) {
			result = this.temp.createTempFile("otelcol-contrib", ".exe");
		} else {
			result = this.temp.createTempFile("otelcol-contrib", "");
		}
		this.executableTmpChild = result;
		return result;
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	public void stop(TaskListener listener) throws IOException, InterruptedException {
		stop(listener, launcherProvider.getLauncher());
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	public void stop(TaskListener listener, Launcher launcher) throws IOException, InterruptedException {
		stopped = true;
		// The temporary files are deleted whatever the kill throws, an unchecked exception from a dropped channel too.
		// Each delete is tried on its own, so that a failed one (a file locked on
		// Windows, say) does not keep the other file.
		List<Exception> failures = new ArrayList<>();
		try {
			// Kills again when called again: a launch still in progress when stop() was first called may have completed since.
			if (started) {
				launcher.kill(envOverrides);
			}
		} catch (Exception e) {
			failures.add(e);
		}
		delete(temp.child(configTmpChild), launcher, listener, failures);
		if (executableTmpChild != null) {
			delete(executableTmpChild, launcher, listener, failures);
		}
		throwFirst(failures);
	}

	private static void delete(FilePath file, Launcher launcher, TaskListener listener, List<Exception> failures) {
		try {
			TempFiles.delete(file, launcher, listener);
		} catch (InterruptedException e) {
			failures.add(e);
		}
	}

	/**
	 * Throws the first of {@code failures}, if any, with the others added as suppressed. An {@link
	 * InterruptedException} is thrown in preference, as catching it cleared the thread's interrupt status.
	 */
	static void throwFirst(List<Exception> failures) throws IOException, InterruptedException {
		if (failures.isEmpty()) {
			return;
		}
		Exception first = failures.stream()
				.filter(InterruptedException.class::isInstance)
				.findFirst()
				.orElse(failures.get(0));
		for (Exception other : failures) {
			if (other != first) {
				first.addSuppressed(other);
			}
		}
		if (first instanceof InterruptedException interrupted) {
			throw interrupted;
		}
		if (first instanceof IOException io) {
			throw io;
		}
		if (first instanceof RuntimeException runtime) {
			throw runtime;
		}
		throw new IOException(first);
	}

}
