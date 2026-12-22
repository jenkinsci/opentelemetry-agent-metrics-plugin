package io.jenkins.plugins.onmonit.exec;

import hudson.FilePath;
import hudson.model.TaskListener;
import hudson.util.ArgumentListBuilder;
import io.jenkins.plugins.onmonit.LauncherProvider;
import io.jenkins.plugins.onmonit.ResourceUtil;
import io.jenkins.plugins.onmonit.util.BinaryCache;
import io.jenkins.plugins.onmonit.util.ComputerInfo;
import io.jenkins.plugins.onmonit.util.ReleaseChecks;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Path;

public class ExecUploadedNodeExporterProcess extends ExecRemoteNodeExporterProcess {

	ExecUploadedNodeExporterProcess(LauncherProvider launcherProvider, TaskListener listener, ComputerInfo info, FilePath temp, String envCookie, String additionalOptions, boolean debug) throws Exception {
		super(launcherProvider, listener, info, temp, envCookie, additionalOptions, debug);
	}

	@Override
	protected ArgumentListBuilder getCmd() throws IOException, InterruptedException {
		try {
			String filename = ResourceUtil.getNodeExporterFilename(info.getOs(), info.isAmd64());
			Path source = ResourceUtil.getNodeExporterPath(info.getOs(), info.isAmd64());
			String origin = "uploaded from controller file " + source;
			FilePath executableFile = BinaryCache.obtain(temp, listener, getExecutableName(), BinaryCache.uploadKey(source),
					filename, this::createTempExecutableFile, target -> {
						try (OutputStream w = target.write()) {
							ResourceUtil.writeNodeExporter(w, info.getOs(), info.isAmd64());
						}
					}, ReleaseChecks.forExecutable(filename, origin),
					new VersionCheck(launcherProvider, listener, getExecutableName() + " " + origin,
							ExecRemoteNodeExporterProcessFactory.requiredVersion(info)));
			return new ArgumentListBuilder(executableFile.getRemote());
		} catch (InterruptedException e) {
			listener.fatalError("InterruptedException while writing node_exporter executable %s", e);
			Thread.currentThread().interrupt();
		} catch (IOException e) {
			listener.fatalError("IOException while writing node_exporter executable %s", e);
		}
		throw new RuntimeException("could not start node_exporter");
	}

}
