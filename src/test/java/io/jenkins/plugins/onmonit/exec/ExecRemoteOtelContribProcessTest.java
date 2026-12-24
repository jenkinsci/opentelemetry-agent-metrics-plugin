package io.jenkins.plugins.onmonit.exec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import hudson.AbortException;
import hudson.FilePath;
import hudson.Launcher;
import hudson.Proc;
import hudson.model.TaskListener;
import hudson.util.ArgumentListBuilder;
import hudson.util.StreamTaskListener;
import io.jenkins.plugins.onmonit.testing.StandIn;
import io.jenkins.plugins.onmonit.testing.StandIns;
import io.jenkins.plugins.onmonit.util.ComputerInfo;
import io.jenkins.plugins.onmonit.util.RemoteComputerInfoRetriever;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** {@link ExecRemoteOtelContribProcess} against the otelcol stand-in, launched locally. */
class ExecRemoteOtelContribProcessTest {

    private static final boolean WINDOWS = RemoteComputerInfoRetriever.isWindows();

    @TempDir
    Path tmp;

    private Path bin;

    private Path markerDir;

    private final ByteArrayOutputStream log = new ByteArrayOutputStream();

    private TaskListener listener;

    @BeforeEach
    void setUp() throws Exception {
        assumeTrue(StandIns.supported(), "stand-in launchers cannot be built on this machine");
        bin = StandIns.create(tmp.resolve("bin"));
        markerDir = Files.createDirectories(tmp.resolve("markers"));
        listener = new StreamTaskListener(log, StandardCharsets.UTF_8);
    }

    @AfterEach
    void tearDown() {
        if (markerDir != null) {
            StandIns.killAll(markerDir);
            StandIns.deleteWithRetry(bin);
        }
    }

    /** A collector that exits on its own while starting is reported in the build log, with its output. */
    @Test
    void collectorExitingWhileStartingIsReported() throws Exception {
        Path fail = Files.writeString(tmp.resolve("fail"), "fail");
        ExecRemoteOtelContribProcess oc = process(StandIn.FAIL_FILE_ARG + fail);
        assertThatThrownBy(() -> oc.start(listener, "receivers: {}\n"))
                .isInstanceOf(AbortException.class)
                .hasMessage("Failed to start otelcol-contrib");
        // Its output is complete: the process has exited, but its output may still be on its way.
        assertThat(log())
                .contains("Failed to start otelcol-contrib: ")
                .contains("stand-in failing: " + fail + " exists");
        oc.stop(listener);
    }

    /**
     * The collector keeps printing after it is ready (its debug exporter prints every scrape). None of that is kept:
     * the controller would otherwise hold it until the collector stops.
     */
    @Test
    void outputAfterTheReadyLineIsNotKept() throws Exception {
        ExecRemoteOtelContribProcess oc = process(StandIn.CHATTER_LINES_ARG + 3000);
        try {
            oc.start(listener, "receivers: {}\n");
            Path done = markerDir.resolve(StandIn.CHATTER_DONE_FILE);
            Awaitility.await().atMost(Duration.ofSeconds(60)).until(() -> Files.exists(done));
            // three million characters were printed after the ready line
            assertThat(oc.retainedOutputSize()).isLessThan(64 * 1024);
        } finally {
            oc.stop(listener);
        }
    }

    /**
     * The output of a collector that has exited is read only once it is complete: on an agent, the process can report
     * that it has ended while its last output is still on its way to the controller, and only {@code join()} waits for
     * it. The fake process here writes its output only when joined.
     */
    @Test
    void outputOfExitedCollectorIsReadAfterJoin() throws Exception {
        Launcher lateOutput = new Launcher.DecoratedLauncher(new Launcher.LocalLauncher(listener)) {
            @Override
            public Proc launch(ProcStarter starter) {
                OutputStream out = starter.stdout();
                return new Proc() {
                    @Override
                    public boolean isAlive() {
                        return false;
                    }

                    @Override
                    public void kill() {}

                    @Override
                    public int join() throws IOException {
                        out.write("Error: invalid configuration\n".getBytes(StandardCharsets.UTF_8));
                        out.flush();
                        return 1;
                    }

                    @Override
                    public InputStream getStdout() {
                        return null;
                    }

                    @Override
                    public InputStream getStderr() {
                        return null;
                    }

                    @Override
                    public OutputStream getStdin() {
                        return null;
                    }
                };
            }
        };
        ExecRemoteOtelContribProcess oc = process("test-cookie-" + System.nanoTime(), "", lateOutput);
        assertThatThrownBy(() -> oc.start(listener, "receivers: {}\n"))
                .isInstanceOf(AbortException.class)
                .hasMessage("Failed to start otelcol-contrib");
        assertThat(log()).contains("Failed to start otelcol-contrib: Error: invalid configuration");
    }

    /**
     * A collector stopped while it is starting, as {@code onMonit} does when its body ends during a restart, fails the
     * start without reporting a failed start in the build log: nothing went wrong with the collector.
     */
    @Test
    void collectorStoppedWhileStartingIsNotReported() throws Exception {
        Path gate = tmp.resolve("gate");
        ExecRemoteOtelContribProcess oc = process(StandIn.GATE_FILE_ARG + gate);
        CompletableFuture<Void> start = CompletableFuture.runAsync(() -> {
            try {
                oc.start(listener, "receivers: {}\n");
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        // the collector waits for the gate, which never opens
        Awaitility.await().atMost(Duration.ofSeconds(30)).until(() -> !StandIns.markers(markerDir).isEmpty());
        oc.stop(listener);
        Throwable failure = catchThrowable(() -> start.get(30, TimeUnit.SECONDS));
        assertThat(log()).doesNotContain("Failed to start");
        assertThat(failure)
                .isInstanceOf(ExecutionException.class)
                .rootCause()
                .isInstanceOf(AbortException.class)
                .hasMessage("otelcol-contrib was stopped while starting");
    }

    /**
     * The rendered config is named after the environment cookie, which is all that is left of the collector after a
     * controller restart, so that {@code onMonit} can still delete it then. Stopping the collector deletes it too.
     */
    @Test
    void configIsNamedAfterCookie() throws Exception {
        String cookie = "test-cookie-" + System.nanoTime();
        ExecRemoteOtelContribProcess oc = process(cookie, "");
        Path config = tmp.resolve("ws@tmp").resolve(ExecRemoteOtelContribProcess.configFileName(cookie));
        assertThat(config.getFileName()).hasToString("otel-" + cookie + ".yaml");
        oc.start(listener, "receivers: {}\n");
        assertThat(Files.readString(config)).isEqualTo("receivers: {}\n");
        oc.stop(listener);
        assertThat(config).doesNotExist();
    }

    /**
     * Killing the collector fails, as over a closed channel: its config, which holds the OTLP headers, is deleted
     * anyway, and the kill's failure is still thrown.
     */
    @Test
    void configIsDeletedWhenKillFails() throws Exception {
        String cookie = "test-cookie-" + System.nanoTime();
        ExecRemoteOtelContribProcess oc = process(cookie, "");
        Path config = tmp.resolve("ws@tmp").resolve(ExecRemoteOtelContribProcess.configFileName(cookie));
        oc.start(listener, "receivers: {}\n");
        try {
            Launcher failingKill = new Launcher.DecoratedLauncher(new Launcher.LocalLauncher(listener)) {
                @Override
                public void kill(Map<String, String> modelEnvVars) throws IOException {
                    throw new IOException("kill failed");
                }
            };
            assertThatThrownBy(() -> oc.stop(listener, failingKill))
                    .isInstanceOf(IOException.class)
                    .hasMessage("kill failed");
            assertThat(config).doesNotExist();
        } finally {
            oc.stop(listener);
        }
    }

    @Test
    void configIsDeletedWhenKillThrowsUnchecked() throws Exception {
        String cookie = "test-cookie-" + System.nanoTime();
        ExecRemoteOtelContribProcess oc = process(cookie, "");
        Path config = tmp.resolve("ws@tmp").resolve(ExecRemoteOtelContribProcess.configFileName(cookie));
        oc.start(listener, "receivers: {}\n");
        try {
            Launcher droppedChannel = new Launcher.DecoratedLauncher(new Launcher.LocalLauncher(listener)) {
                @Override
                public void kill(Map<String, String> modelEnvVars) {
                    throw new IllegalStateException("channel dropped");
                }
            };
            assertThatThrownBy(() -> oc.stop(listener, droppedChannel))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("channel dropped");
            assertThat(config).doesNotExist();
        } finally {
            oc.stop(listener);
        }
    }

    @Test
    void executableIsDeletedWhenConfigDeleteFails() throws Exception {
        String cookie = "test-cookie-" + System.nanoTime();
        Path wsTmp = Files.createDirectories(tmp.resolve("ws@tmp"));
        // A non-empty directory in place of the config cannot be deleted.
        Path config = wsTmp.resolve(ExecRemoteOtelContribProcess.configFileName(cookie));
        Files.createDirectories(config.resolve("locked"));
        Path[] executable = new Path[1];
        ExecRemoteOtelContribProcess oc = new ExecRemoteOtelContribProcess(
                () -> new Launcher.LocalLauncher(listener),
                listener,
                localInfo(),
                new FilePath(wsTmp.toFile()),
                cookie,
                "",
                false) {
            @Override
            protected ArgumentListBuilder getCmd() throws IOException, InterruptedException {
                FilePath file = createTempExecutableFile();
                executable[0] = Path.of(file.getRemote());
                return new ArgumentListBuilder(file.getRemote());
            }
        };
        assertThat(executable[0]).exists();
        Throwable failure = catchThrowable(() -> oc.stop(listener));
        assertThat(failure).isNull();
        assertThat(log()).contains("[on-monit] WARNING: Could not delete " + config + ":");
        assertThat(executable[0]).doesNotExist();
        assertThat(config).exists();
    }

    @Test
    void interruptIsThrownInPreference() {
        IOException io = new IOException("kill failed");
        InterruptedException interrupted = new InterruptedException("delete interrupted");
        assertThatThrownBy(() -> ExecRemoteOtelContribProcess.throwFirst(List.of(io, interrupted)))
                .isSameAs(interrupted)
                .satisfies(t -> assertThat(t.getSuppressed()).containsExactly(io));
    }

    private ExecRemoteOtelContribProcess process(String option) throws Exception {
        return process("test-cookie-" + System.nanoTime(), option);
    }

    private ExecRemoteOtelContribProcess process(String cookie, String option) throws Exception {
        return process(cookie, option, new Launcher.LocalLauncher(listener));
    }

    private ExecRemoteOtelContribProcess process(String cookie, String option, Launcher launcher) throws Exception {
        Path executable = bin.resolve(WINDOWS ? "otelcol-contrib.exe" : "otelcol-contrib");
        return new ExecRemoteOtelContribProcess(
                () -> launcher,
                listener,
                localInfo(),
                new FilePath(Files.createDirectories(tmp.resolve("ws@tmp")).toFile()),
                cookie,
                StandIn.MARKER_DIR_ARG + markerDir + " " + option,
                false) {
            @Override
            protected ArgumentListBuilder getCmd() {
                return new ArgumentListBuilder(executable.toString());
            }
        };
    }

    private static ComputerInfo localInfo() throws Exception {
        try {
            return new RemoteComputerInfoRetriever.InfoCallable().call();
        } catch (Exception | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new AssertionError(t);
        }
    }

    private String log() {
        return log.toString(StandardCharsets.UTF_8);
    }
}
