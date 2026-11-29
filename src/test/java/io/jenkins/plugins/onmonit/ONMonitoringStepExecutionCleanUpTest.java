package io.jenkins.plugins.onmonit;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.common.util.concurrent.ListenableFuture;
import hudson.FilePath;
import hudson.Launcher;
import hudson.model.Result;
import hudson.model.TaskListener;
import hudson.util.StreamTaskListener;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.Serial;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jenkinsci.plugins.workflow.steps.BodyInvoker;
import org.jenkinsci.plugins.workflow.steps.StepContext;
import org.junit.jupiter.api.Test;

/**
 * Stopping the processes when onMonit only knows them by their cookies, as after a controller restart whose process
 * restart failed. Runs {@code cleanUp()} through {@link ONMonitoringStepExecution#stop}; the body's end runs the same
 * cleanup. The step context is a stub, so that the test can make its lookups fail.
 */
class ONMonitoringStepExecutionCleanUpTest {

    private final ByteArrayOutputStream log = new ByteArrayOutputStream();

    private final TaskListener listener = new StreamTaskListener(log, StandardCharsets.UTF_8);

    /** The cookie environments the launcher was asked to kill. */
    private final List<Map<String, String>> kills = new ArrayList<>();

    /**
     * The workspace cannot be looked up, as when the agent is offline: the processes are still killed through their
     * cookies and the step does not fail, as losing metrics must not fail the build. Only the config is left.
     */
    @Test
    void workspaceLookupFailingDoesNotFailCleanUp() throws Exception {
        // what the lookup throws for an offline agent: workflow-durable-task-step's AgentOfflineException, which is
        // not public
        Stub context = new Stub(recordingLauncher(), () -> {
            throw new IOException("agent offline");
        });
        ONMonitoringStepExecution execution = execution(context);
        Exception cause = new Exception("stopped");
        execution.stop(cause);
        assertThat(kills).hasSize(2);
        assertThat(context.failure).isSameAs(cause);
        assertThat(log()).contains(Messages.ONMonitoringStep_Stopped());
    }

    private static ONMonitoringStepExecution execution(StepContext context) {
        return new ONMonitoringStepExecution(context, 9100, false, true, null, null, null);
    }

    /** A launcher that records each kill instead of looking for processes. */
    private Launcher recordingLauncher() {
        return new Launcher.LocalLauncher(listener) {
            @Override
            public void kill(Map<String, String> modelEnvVars) {
                kills.add(modelEnvVars);
            }
        };
    }

    private String log() {
        return log.toString(StandardCharsets.UTF_8);
    }

    /** Looks up the workspace, which may fail. */
    @FunctionalInterface
    interface WorkspaceLookup {
        FilePath get() throws IOException, InterruptedException;
    }

    /** A step context that provides the listener, a launcher and a workspace lookup, and records a failure. */
    private final class Stub extends StepContext {

        @Serial
        private static final long serialVersionUID = 1L;

        private final transient Launcher launcher;

        private final transient WorkspaceLookup workspace;

        private Throwable failure;

        Stub(Launcher launcher, WorkspaceLookup workspace) {
            this.launcher = launcher;
            this.workspace = workspace;
        }

        @Override
        public <T> T get(Class<T> key) throws IOException, InterruptedException {
            if (key == TaskListener.class) {
                return key.cast(listener);
            }
            if (key == Launcher.class) {
                return key.cast(launcher);
            }
            if (key == FilePath.class) {
                return key.cast(workspace.get());
            }
            return null;
        }

        @Override
        public void onSuccess(Object result) {}

        @Override
        public void onFailure(Throwable t) {
            failure = t;
        }

        @Override
        public boolean isReady() {
            return true;
        }

        @Override
        public ListenableFuture<Void> saveState() {
            throw new UnsupportedOperationException();
        }

        @Override
        public void setResult(Result r) {}

        @Override
        public BodyInvoker newBodyInvoker() {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean equals(Object o) {
            return this == o;
        }

        @Override
        public int hashCode() {
            return System.identityHashCode(this);
        }
    }
}
