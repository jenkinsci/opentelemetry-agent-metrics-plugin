package io.jenkins.plugins.onmonit.exec;

import hudson.FilePath;
import hudson.Launcher;
import hudson.Proc;
import hudson.model.TaskListener;
import io.jenkins.plugins.onmonit.LauncherProvider;
import io.jenkins.plugins.onmonit.util.BinaryCache;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * Checks a downloaded or uploaded executable before it is cached on the agent, and a cached one before it is used: runs
 * it with {@code --version}, and accepts it if it exits with status 0 and prints the version this plugin requires, as
 * {@link ExecRemoteNodeExporterProcessFactory#isSupported} and {@link ExecRemoteOtelContribProcessFactory#isSupported}
 * do for the executables on the PATH.
 */
final class VersionCheck implements BinaryCache.Check {

	/**
	 * The most characters of the output of {@code --version} that a message quotes: a file that is not an executable,
	 * such as an HTML page run as a shell script, can print an error for each of its lines.
	 */
	static final int MAX_QUOTED = 1000;

	private final LauncherProvider launcherProvider;

	private final TaskListener listener;

	private final String executable;

	private final String requiredVersion;

	/**
	 * @param executable      the executable and where it comes from, for messages, e.g.
	 *                        {@code node_exporter downloaded from https://example.com/node_exporter-1.13.1.linux-amd64}
	 * @param requiredVersion what {@code --version} has to print, e.g. {@code version 1.13.1}
	 */
	VersionCheck(LauncherProvider launcherProvider, TaskListener listener, String executable, String requiredVersion) {
		this.launcherProvider = launcherProvider;
		this.listener = listener;
		this.executable = executable;
		this.requiredVersion = requiredVersion;
	}

	@Override
	public void verify(FilePath file) throws IOException, InterruptedException {
		Launcher launcher = launcherProvider.getLauncher();
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		Proc proc;
		try {
			proc = InterruptibleLaunch.start(
					launcher.launch().cmds(file.getRemote(), "--version").quiet(true).stdout(out).stderr(out));
		} catch (IOException e) {
			// For example a file that is not an executable on Windows.
			throw new IOException(executable + " does not work: `--version` could not be run: " + e.getMessage(), e);
		}
		// Returns once the process has exited (it is killed after the timeout) and its output has been copied.
		int status = proc.joinWithTimeout(1, TimeUnit.MINUTES, listener);
		String output = out.toString(StandardCharsets.UTF_8);
		if (status != 0) {
			throw new IOException(executable + " does not work: `--version` exited with status " + status + " and "
					+ printed(output));
		}
		if (!output.contains(requiredVersion)) {
			throw new IOException(executable + " is not " + requiredVersion + ": `--version` " + printed(output));
		}
	}

	/** Says what {@code output} was printed, cut after {@value #MAX_QUOTED} characters. */
	static String printed(String output) {
		String stripped = output.strip();
		if (stripped.isEmpty()) {
			return "printed nothing";
		}
		if (stripped.length() > MAX_QUOTED) {
			return "printed: " + stripped.substring(0, MAX_QUOTED) + " [...]";
		}
		return "printed: " + stripped;
	}
}
