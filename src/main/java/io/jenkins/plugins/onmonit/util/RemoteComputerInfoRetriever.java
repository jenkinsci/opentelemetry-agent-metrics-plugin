package io.jenkins.plugins.onmonit.util;

import hudson.Launcher;
import hudson.remoting.VirtualChannel;
import jenkins.security.MasterToSlaveCallable;

import java.io.Serial;
import java.util.Locale;

public class RemoteComputerInfoRetriever {
	public static ComputerInfo getRemoteInfo(Launcher launcher) {
		try {
			VirtualChannel ch = launcher.getChannel();
			if (ch == null) {
				throw new IllegalArgumentException("Channel is null");
			}
			return ch.call(new InfoCallable());
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new RuntimeException(e);
		} catch (Throwable e) {
			throw new RuntimeException(e);
		}
	}

	public static class InfoCallable extends MasterToSlaveCallable<ComputerInfo, Throwable> {
		@Serial
		private static final long serialVersionUID = 5982559307031083756L;

		@Override
		public ComputerInfo call() throws Throwable {
			return new ComputerInfo(getOs(), getArch());
		}
	}

	public static String getOs() {
		if (isWindows()) {
			return "win";
		} else if (isDarwin()) {
			return "darwin";
		}
		return "linux";
	}

	public static boolean isWindows() {
		return System.getProperty("os.name").toLowerCase(Locale.ENGLISH).contains("win");
	}

	public static boolean isDarwin() {
		String os = System.getProperty("os.name").toLowerCase(Locale.ENGLISH);
		return os.contains("mac") || os.contains("darwin");
	}

	/** The architecture of this JVM, e.g. {@code amd64}, {@code aarch64} or {@code ppc64le}. */
	private static String getArch() {
		return System.getProperty("os.arch");
	}

	public static boolean isAmd64() {
		return isAmd64(getArch());
	}

	/** Whether {@code arch}, an {@code os.arch} value, is x86-64. */
	static boolean isAmd64(String arch) {
		String lower = arch.toLowerCase(Locale.ENGLISH);
		return lower.contains("amd64") || lower.contains("x64") || lower.contains("x86-64") || lower.contains("x86_64");
	}

	/** Whether {@code arch}, an {@code os.arch} value, is 64-bit ARM. */
	static boolean isArm64(String arch) {
		String lower = arch.toLowerCase(Locale.ENGLISH);
		return lower.equals("aarch64") || lower.equals("arm64");
	}
}
