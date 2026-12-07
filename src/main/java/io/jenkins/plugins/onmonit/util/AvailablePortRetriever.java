package io.jenkins.plugins.onmonit.util;

import hudson.Launcher;
import hudson.remoting.Channel;
import hudson.remoting.ChannelProperty;
import hudson.remoting.VirtualChannel;
import jenkins.security.MasterToSlaveCallable;

import java.io.IOException;
import java.io.Serial;
import java.net.ServerSocket;
import java.util.concurrent.Semaphore;

public class AvailablePortRetriever {

	/**
	 * The semaphore of an agent connection. It is a property of the {@link Channel}, so it goes away with the channel
	 * instead of keeping every closed channel (and the agent's {@code SlaveComputer}) reachable from a static field.
	 */
	private static final ChannelProperty<Semaphore> PORT_SYNC =
			new ChannelProperty<>(Semaphore.class, "on-monit port retrieval lock");

	/** For channels that are not a {@link Channel}, which means the controller's own {@code LocalChannel}. */
	private static final Semaphore LOCAL_SYNC = new Semaphore(1);

	public static Semaphore getSyncOjbectForLauncher(Launcher launcher) {
		return getSyncObject(launcher.getChannel());
	}

	private static Semaphore getSyncObject(VirtualChannel ch) {
		if (ch == null) {
			throw new IllegalArgumentException("Channel is null");
		}
		if (!(ch instanceof Channel channel)) {
			return LOCAL_SYNC;
		}
		Semaphore existing = channel.getProperty(PORT_SYNC);
		if (existing != null) {
			return existing;
		}
		// Channel has no atomic put-if-absent for properties. setProperty takes the channel's monitor anyway, so
		// create under it: a send that is stuck on this channel then only holds up callers for this channel.
		synchronized (channel) {
			Semaphore semaphore = channel.getProperty(PORT_SYNC);
			if (semaphore == null) {
				semaphore = new Semaphore(1);
				channel.setProperty(PORT_SYNC, semaphore);
			}
			return semaphore;
		}
	}

	public static AvailablePort getAvailablePort(Launcher launcher, int basePort, int maxPort) {
		VirtualChannel ch = launcher.getChannel();
		Semaphore syncObj = getSyncObject(ch);
		try {
			if (syncObj.availablePermits() != 0) {
				throw new IllegalArgumentException("Caller is supposed to sync");
			}
			return ch.call(new AvailablePortCallable(basePort, maxPort));
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new RuntimeException(e);
		} catch (Throwable e) {
			throw new RuntimeException(e);
		}
	}

	public static class AvailablePortCallable extends MasterToSlaveCallable<AvailablePort, Throwable> {

		@Serial
		private static final long serialVersionUID = -4472949825725190221L;

		private int basePort;
		private int maxPort;

		AvailablePortCallable(int basePort, int maxPort) {
			this.basePort = basePort;
			this.maxPort = maxPort;
		}

		@Override
		public AvailablePort call() throws Throwable {
			for (int tryPort = basePort; tryPort < maxPort; tryPort++) {
				try (ServerSocket serverSocket = new ServerSocket(tryPort)) {
					return new AvailablePort(tryPort);
				} catch (IOException e) {
					// could not bind to this port
				}
			}
			throw new RuntimeException("Could not find open port in range " + basePort + "-" + maxPort);
		}
	}

}
