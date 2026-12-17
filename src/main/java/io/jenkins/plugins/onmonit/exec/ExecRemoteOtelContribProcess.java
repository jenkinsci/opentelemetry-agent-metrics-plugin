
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

	ExecRemoteOtelContribProcess(
			LauncherProvider launcherProvider,
			TaskListener listener,
			ComputerInfo info,
			FilePath temp,
			String envCookie,
			String additionalOptions,
			boolean debug) throws Exception {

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
	 * The name of the rendered config of the collector with environment cookie
	 * {@code envCookie}, in its temporary directory.
	 */
	public static String configFileName(String envCookie) {
		return "otel-" + envCookie + ".yaml";
	}

	@Override
	public void start(TaskListener listener, String config)
			throws IOException, InterruptedException {
		start(listener, config, Map.of());
	}

	@Override
	public void start(
			TaskListener listener,
			String config,
			Map<String, String> headerEnvironment)
			throws IOException, InterruptedException {

		Map<String, String> launchEnvironment = new HashMap<>(envOverrides);

		// Preserve literal dollars through Jenkins' launcher macro expansion
		// and the collector's expansion.
		headerEnvironment.forEach(
				(name, value) -> launchEnvironment.put(name, value.replace("$", "$$$$")));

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
			// Killed by stop(), for example when the onMonit body ended during a restart.
			throw new AbortException("otelcol-contrib was stopped while starting");
		}

		if (proc.isAlive()) {
			if (!debug) {
				listener.getLogger().println(
						"Failed to start otelcol-contrib, timeout after 1 minute: " + output);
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
	 * Waits until all output of the ended collector has arrived.
	 */
	private static void awaitOutput(Proc proc) throws InterruptedException {
		try {
			proc.join();
		} catch (IOException e) {
			// The channel failed: report the output that has arrived.
		}
	}

	protected ArgumentListBuilder getCmd() throws IOException, InterruptedException {
		return new ArgumentListBuilder(
				"win".equals(info.getOs()) ? "otelcol-contrib.exe" : "otelcol-contrib");
	}

	protected FilePath createTempExecutableFile() throws IOException, InterruptedException {
		FilePath result;

		if ("win".equals(info.getOs())) {
			result = this.temp.createTempFile("otelcol-contrib", "exe");
		} else {
			result = this.temp.createTempFile("otelcol-contrib", "");
		}

		this.executableTmpChild = result;
		return result;
	}

	/**
	 * Identifies a failure specifically related to deleting the collector config.
	 */
	public static final class ConfigDeletionException extends IOException {

		private static final long serialVersionUID = 1L;

		public ConfigDeletionException(Exception cause) {
			super("Could not delete the temporary otel-contrib config", cause);
		}
	}

	@Override
	public void stop(TaskListener listener)
			throws IOException, InterruptedException {
		stop(listener, launcherProvider.getLauncher());
	}

	@Override
	public void stop(TaskListener listener, Launcher launcher)
			throws IOException, InterruptedException {

		stopped = true;

		List<Exception> failures = new ArrayList<>();

		try {
			// Always attempt to kill, including after an agent reconnects.
			if (started) {
				launcher.kill(envOverrides);
			}
		} catch (Exception e) {
			failures.add(e);
		}

		try {
			temp.child(configTmpChild).delete();
		} catch (InterruptedException e) {
			failures.add(e);
		} catch (IOException | RuntimeException e) {
			failures.add(new ConfigDeletionException(e));
		}

		if (executableTmpChild != null) {
			delete(executableTmpChild, failures);
		}

		throwFirst(failures);
	}

	private static void delete(FilePath file, List<Exception> failures) {
		try {
			file.delete();
		} catch (Exception e) {
			failures.add(e);
		}
	}

	/**
	 * Throws the first of {@code failures}, if any, with the others added
	 * as suppressed. An {@link InterruptedException} is thrown in preference.
	 */
	static void throwFirst(List<Exception> failures)
			throws IOException, InterruptedException {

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
