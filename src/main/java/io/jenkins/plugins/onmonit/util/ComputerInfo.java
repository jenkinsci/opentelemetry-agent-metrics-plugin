package io.jenkins.plugins.onmonit.util;

import hudson.model.TaskListener;

import java.io.Serial;
import java.io.Serializable;

public class ComputerInfo implements Serializable {

	@Serial
	private static final long serialVersionUID = 1L;

	private final String os;

	/** The {@code os.arch} of the agent's JVM. */
	private final String arch;

	public ComputerInfo(String os, String arch) {
		this.os = os;
		this.arch = arch;
	}

	public String getOs() {
		return os;
	}

	/** The {@code os.arch} of the agent's JVM, e.g. {@code amd64}, {@code aarch64} or {@code ppc64le}. */
	public String getArch() {
		return arch;
	}

	public boolean isAmd64() {
		return RemoteComputerInfoRetriever.isAmd64(arch);
	}

	/**
	 * Whether there are binaries of {@code executable} to upload to or download on this agent: on Linux and macOS
	 * only for amd64 and arm64, while on Windows the amd64 ones are used whatever the architecture. If not, says so in
	 * the build log: a binary on the agent's PATH works on any architecture.
	 *
	 * @param verb {@code uploading} or {@code downloading}, for the message
	 * @param executable the name of the executable, for the message
	 */
	public boolean hasBinaries(TaskListener listener, String verb, String executable) {
		if ("win".equals(os) || isAmd64() || RemoteComputerInfoRetriever.isArm64(arch)) {
			return true;
		}
		listener.getLogger().println("[on-monit] Not " + verb + " " + executable
				+ ": only amd64 and arm64 binaries can be uploaded or downloaded, and the agent's architecture is " + arch
				+ ". Put " + executable + " on the agent's PATH instead, which works on any architecture.");
		return false;
	}

	@Override
	public String toString() {
		return "ComputerInfo{" +
				"os='" + os + '\'' +
				", arch='" + arch + '\'' +
				'}';
	}
}
