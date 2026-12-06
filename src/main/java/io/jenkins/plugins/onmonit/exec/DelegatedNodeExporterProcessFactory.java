package io.jenkins.plugins.onmonit.exec;

import hudson.Extension;
import hudson.FilePath;
import hudson.Launcher;
import hudson.model.TaskListener;
import io.jenkins.plugins.onmonit.LauncherProvider;
import io.jenkins.plugins.onmonit.RemoteNodeExporterProcess;
import io.jenkins.plugins.onmonit.RemoteNodeExporterProcessFactory;
import io.jenkins.plugins.onmonit.util.ComputerInfo;
import org.apache.commons.lang3.StringUtils;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A factory that delegates to other factories for node_exporter execution.
 */
@Extension
public class DelegatedNodeExporterProcessFactory extends RemoteNodeExporterProcessFactory {

	private static final List<RemoteNodeExporterProcessFactory> delegates;

	static {
		delegates = List.of(new ExecRemoteNodeExporterProcessFactory(), new ExecDownloadedNodeExporterProcessFactory(), new ExecUploadedNodeExporterProcessFactory());
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	public String getDisplayName() {
		return "Delegated exec node_exporter (fixed order delegation to other process factories)";
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	public boolean isSupported(Launcher launcher, final TaskListener listener, ComputerInfo info) {
		/*for (RemoteNodeExporterProcessFactory factory : delegates) {
			if (factory.isSupported(launcher, listener, info)) {
				return true;
			}
		}*/
		// TODO: perform better check for actually supported systems
		return true;
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	public RemoteNodeExporterProcess create(LauncherProvider launcherProvider, final TaskListener listener, ComputerInfo info, FilePath temp, String envCookie, String additionalOptions, boolean debug)
			throws Throwable {
		Launcher launcher = launcherProvider.getLauncher();
		Map<String, Throwable> faults = new LinkedHashMap<>();
		for (RemoteNodeExporterProcessFactory factory : delegates) {
			if (factory.isSupported(launcher, listener, info)) {
				try {
					listener.getLogger().println("[on-monit]   " + factory.getDisplayName());
					return factory.create(launcherProvider, listener, info, temp, envCookie, additionalOptions, debug);
				} catch (InterruptedException e) {
					// Aborted rather than failed: no other source is to be tried.
					throw e;
				} catch (Throwable t) {
					if (Thread.interrupted()) {
						// Aborted as well, but reported as a failure, with the interrupt restored (as the download
						// and the upload do).
						InterruptedException e = new InterruptedException("Interrupted while starting node_exporter");
						e.addSuppressed(t);
						throw e;
					}
					faults.put(factory.getDisplayName(), t);
				}
			}
		}
		for (Map.Entry<String, Throwable> fault : faults.entrySet()) {
			listener.getLogger().println("[on-monit] * " + fault.getKey());
			StringWriter sw = new StringWriter();
			fault.getValue().printStackTrace(new PrintWriter(sw));
			for (String line : StringUtils.split(sw.toString(), "\n")) {
				listener.getLogger().println("[on-monit]     " + line);
			}
		}
		throw new RuntimeException("Could not start process node_exporter");
	}
}