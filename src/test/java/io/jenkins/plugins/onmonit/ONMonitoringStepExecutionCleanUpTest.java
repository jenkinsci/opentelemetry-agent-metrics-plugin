package io.jenkins.plugins.onmonit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.util.concurrent.ListenableFuture;
import hudson.FilePath;
import hudson.Launcher;
import hudson.model.Result;
import hudson.model.TaskListener;
import hudson.util.StreamTaskListener;
import io.jenkins.plugins.onmonit.exec.ExecRemoteOtelContribProcess;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.Serial;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import org.awaitility.Awaitility;
import org.jenkinsci.plugins.workflow.steps.BodyInvoker;
import org.jenkinsci.plugins.workflow.steps.StepContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Stopping the processes when onMonit only knows them by their cookies, as after a controller restart whose process
 * restart failed. Runs {@code cleanUp()} through {@link ONMonitoringStepExecution#stop}; the body's end runs the same
 * cleanup. The step context is a stub, so that the test can make its lookups fail.
 */
class ONMonitoringStepExecutionCleanUpTest {

    @TempDir
    Path tmp;

    private final ByteArrayOutputStream log = new ByteArrayOutputStream();

    private final TaskListener listener = new StreamTaskListener(log, StandardCharsets.UTF_8);

    /** The cookie environments the launcher was asked to kill. */
    private final List<Map<String, String>> kills = new CopyOnWriteArrayList<>();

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

    /**
     * Killing the collector through its cookie fails: its config, which holds the OTLP headers, is deleted anyway, and
     * the kill's failure is still thrown.
     */
    @Test
    void configIsDeletedWhenKillByCookieFails() throws Exception {
        Path workspace = Files.createDirectories(tmp.resolve("ws"));
        Stub context = new Stub(failingLauncher(), () -> new FilePath(workspace.toFile()));
        ONMonitoringStepExecution execution = execution(context);
        Path config = Files.createDirectories(tmp.resolve("ws@tmp"))
                .resolve(ExecRemoteOtelContribProcess.configFileName(ocCookie(execution)));
        Files.writeString(config, "headers: {}\n");
        assertThatThrownBy(() -> execution.stop(new Exception("stopped")))
                .isInstanceOf(IOException.class)
                .hasMessage("kill failed");
        assertThat(config).doesNotExist();
    }

    /**
     * After a controller restart, restarting the processes fails because the step context can no longer provide the
     * listener, as once the enclosing {@code node} block has ended. The restart then stops the processes with the
     * launcher and workspace it looked up at its start: the collector, known only by its cookie, has its config deleted
     * as well.
     */
    @Test
    void restartFallbackDeletesConfig() throws Exception {
        Path workspace = Files.createDirectories(tmp.resolve("ws"));
        Stub context = new Stub(recordingLauncher(), () -> new FilePath(workspace.toFile()));
        ONMonitoringStepExecution execution = execution(context);
        Path config = Files.createDirectories(tmp.resolve("ws@tmp"))
                .resolve(ExecRemoteOtelContribProcess.configFileName(ocCookie(execution)));
        Files.writeString(config, "headers: {}\n");
        // the body was running when the controller went down
        Field bodyStarted = ONMonitoringStepExecution.class.getDeclaredField("bodyStarted");
        bodyStarted.setAccessible(true);
        bodyStarted.setBoolean(execution, true);
        context.listenerGone = true;
        execution.onResume();
        Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(config)
                .doesNotExist());
        assertThat(context.failure).isNull();
    }

    /**
     * After a controller restart, the agent is offline: the launcher lookup still succeeds, with a launcher that does
     * nothing, but the workspace lookup throws. A step with {@code launchCollector: false} launched nothing, so its
     * restart does not look up the workspace at all, and has nothing to report. The lookup here throws an {@link
     * AssertionError}, which, unlike an {@code IOException}, is not tolerated: it would fail the step.
     */
    @Test
    void restartWithoutCollectorDoesNotLookUpWorkspace() throws Exception {
        Stub context = new Stub(recordingLauncher(), () -> {
            throw new AssertionError("the workspace must not be looked up");
        });
        ONMonitoringStepExecution execution = new ONMonitoringStepExecution(context, 9100, false, false, null, null, null);
        Field bodyStarted = ONMonitoringStepExecution.class.getDeclaredField("bodyStarted");
        bodyStarted.setAccessible(true);
        bodyStarted.setBoolean(execution, true);
        execution.onResume();
        Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> log().contains("Skipping launch")
                || log().contains(Messages.ONMonitoringStep_CouldNotRestartProcesses()));
        assertThat(log()).doesNotContain(Messages.ONMonitoringStep_CouldNotRestartProcesses());
        assertThat(context.failure).isNull();
    }

    /**
     * The build is aborted after the body has ended but before the worker that is to stop the processes has started:
     * cancelled, it never runs, so {@code stop()} stops them itself, the collector's config included.
     */
    @Test
    void abortBeforeBodyEndCleanupStartsStopsProcesses() throws Exception {
        Path workspace = Files.createDirectories(tmp.resolve("ws"));
        Stub context = new Stub(recordingLauncher(), () -> new FilePath(workspace.toFile()));
        CountDownLatch busy = new CountDownLatch(1);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            // Keeps the pool's only thread busy, so that the body-end cleanup stays queued.
            pool.submit(() -> {
                busy.await();
                return null;
            });
            ONMonitoringStepExecution execution =
                    new ONMonitoringStepExecution(context, 9100, false, true, null, null, null) {
                        @Override
                        ExecutorService bodyEndExecutor() {
                            return pool;
                        }
                    };
            Path config = Files.createDirectories(tmp.resolve("ws@tmp"))
                    .resolve(ExecRemoteOtelContribProcess.configFileName(ocCookie(execution)));
            Files.writeString(config, "headers: {}\n");
            endBody(execution);
            Exception cause = new Exception("aborted");
            execution.stop(cause);
            assertThat(kills).hasSize(2);
            assertThat(config).doesNotExist();
            assertThat(context.failure).isSameAs(cause);
        } finally {
            busy.countDown();
            pool.shutdown();
        }
    }

    /**
     * The build is aborted while the body-end cleanup runs, but the cleanup gets done regardless: it is not run
     * again, which would repeat the kills and log the processes as stopped twice.
     */
    @Test
    void abortDuringSuccessfulBodyEndCleanupDoesNotRepeatIt() throws Exception {
        Path workspace = Files.createDirectories(tmp.resolve("ws"));
        AtomicReference<ONMonitoringStepExecution> holder = new AtomicReference<>();
        Exception cause = new Exception("aborted");
        Launcher abortingOnFirstKill = new Launcher.DecoratedLauncher(new Launcher.LocalLauncher(listener)) {
            @Override
            public void kill(Map<String, String> modelEnvVars) throws IOException, InterruptedException {
                if (kills.isEmpty()) {
                    try {
                        holder.get().stop(cause);
                    } catch (Exception e) {
                        throw new IOException(e);
                    }
                }
                kills.add(modelEnvVars);
            }
        };
        Stub context = new Stub(abortingOnFirstKill, () -> new FilePath(workspace.toFile()));
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            ONMonitoringStepExecution execution =
                    new ONMonitoringStepExecution(context, 9100, false, true, null, null, null) {
                        @Override
                        ExecutorService bodyEndExecutor() {
                            return pool;
                        }
                    };
            holder.set(execution);
            endBody(execution);
            pool.shutdown();
            assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
            assertThat(kills).hasSize(2);
            assertThat(log().split(Pattern.quote(Messages.ONMonitoringStep_Stopped()), -1))
                    .as("stopped logged once")
                    .hasSize(2);
            assertThat(context.failure).isSameAs(cause);
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * The body-end cleanup looks the launcher up once: with the agent disconnected, each lookup prints an error to the
     * build log.
     */
    @Test
    void bodyEndCleanupLooksUpLauncherOnce() throws Exception {
        Path workspace = Files.createDirectories(tmp.resolve("ws"));
        Stub context = new Stub(recordingLauncher(), () -> new FilePath(workspace.toFile()));
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            ONMonitoringStepExecution execution =
                    new ONMonitoringStepExecution(context, 9100, false, true, null, null, null) {
                        @Override
                        ExecutorService bodyEndExecutor() {
                            return pool;
                        }
                    };
            endBody(execution);
            pool.shutdown();
            assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
            assertThat(kills).hasSize(2);
            assertThat(context.launcherLookups).hasValue(1);
        } finally {
            pool.shutdownNow();
        }
    }

    /** Ends the body successfully, as the body callback does, which is private. */
    private static void endBody(ONMonitoringStepExecution execution) throws ReflectiveOperationException {
        Class<?> outcomeType = Class.forName(ONMonitoringStepExecution.class.getName() + "$BodyOutcome");
        Constructor<?> outcome = outcomeType.getDeclaredConstructor(Object.class, Throwable.class);
        outcome.setAccessible(true);
        Method endBody = ONMonitoringStepExecution.class.getDeclaredMethod("endBody", outcomeType);
        endBody.setAccessible(true);
        endBody.invoke(execution, outcome.newInstance("result", null));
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

    /** A launcher whose kills fail, as over a closed channel. */
    private Launcher failingLauncher() {
        return new Launcher.DecoratedLauncher(new Launcher.LocalLauncher(listener)) {
            @Override
            public void kill(Map<String, String> modelEnvVars) throws IOException {
                kills.add(modelEnvVars);
                throw new IOException("kill failed");
            }
        };
    }

    /** The collector's cookie, which is private: after a restart, it is all that is left to find the collector by. */
    private static String ocCookie(ONMonitoringStepExecution execution) throws ReflectiveOperationException {
        Field cookie = ONMonitoringStepExecution.class.getDeclaredField("ocCookie");
        cookie.setAccessible(true);
        return (String) cookie.get(execution);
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

        private volatile Throwable failure;

        /** How often the launcher was looked up. */
        private final AtomicInteger launcherLookups = new AtomicInteger();

        /** Set to make the listener lookup fail, as it does once the enclosing {@code node} block has ended. */
        private volatile boolean listenerGone;

        Stub(Launcher launcher, WorkspaceLookup workspace) {
            this.launcher = launcher;
            this.workspace = workspace;
        }

        @Override
        public <T> T get(Class<T> key) throws IOException, InterruptedException {
            if (key == TaskListener.class) {
                if (listenerGone) {
                    throw new IOException("cannot find current thread");
                }
                return key.cast(listener);
            }
            if (key == Launcher.class) {
                launcherLookups.incrementAndGet();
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
