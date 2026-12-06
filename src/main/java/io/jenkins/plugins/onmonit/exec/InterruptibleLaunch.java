package io.jenkins.plugins.onmonit.exec;

import hudson.Launcher;
import hudson.Proc;

import java.io.IOException;

/**
 * Starts a process, passing on an interrupt, as when the build is aborted, as an {@link InterruptedException}.
 * {@link Launcher.ProcStarter#start()} cannot throw one: on an agent, it reports an interrupt while launching wrapped
 * in an {@link java.io.InterruptedIOException} or, depending on when the interrupt comes, in an unchecked exception of
 * the remoting library, with the interrupt flag cleared either way.
 */
final class InterruptibleLaunch {

	private InterruptibleLaunch() {
	}

	static Proc start(Launcher.ProcStarter starter) throws IOException, InterruptedException {
		try {
			return starter.start();
		} catch (IOException | RuntimeException e) {
			if (e.getCause() instanceof InterruptedException) {
				InterruptedException interrupted = new InterruptedException("Interrupted while launching a process");
				interrupted.initCause(e);
				throw interrupted;
			}
			throw e;
		}
	}
}
