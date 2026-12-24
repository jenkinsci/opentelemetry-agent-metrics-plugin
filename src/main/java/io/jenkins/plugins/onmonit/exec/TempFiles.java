package io.jenkins.plugins.onmonit.exec;

import hudson.FilePath;
import hudson.Launcher;
import hudson.model.TaskListener;
import hudson.remoting.VirtualChannel;

import java.io.IOException;

/** Deletes the temporary files of the processes once they have been stopped. */
public final class TempFiles {

    private TempFiles() {
    }

    /**
     * Deletes {@code file} over the channel of {@code launcher}: the one it was created over is closed if the agent has
     * reconnected since. A failure is only a warning in the build log, as a file left behind must not fail the build.
     */
    public static void delete(FilePath file, Launcher launcher, TaskListener listener) throws InterruptedException {
        VirtualChannel channel = launcher.getChannel();
        FilePath current = channel != null ? new FilePath(channel, file.getRemote()) : file;
        try {
            current.delete();
        } catch (IOException | RuntimeException e) {
            listener.getLogger().println("[on-monit] WARNING: Could not delete " + file.getRemote() + ": " + e);
        }
    }
}