package io.jenkins.plugins.onmonit;

import static io.jenkins.plugins.onmonit.testing.JenkinsFixtures.globalEnv;
import static io.jenkins.plugins.onmonit.testing.Lifecycle.awaitDead;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.sun.net.httpserver.HttpServer;
import hudson.ExtensionList;
import hudson.FilePath;
import hudson.Launcher;
import hudson.model.Result;
import hudson.model.TaskListener;
import hudson.slaves.DumbSlave;
import io.jenkins.plugins.onmonit.exec.DelegatedOtelContribProcessFactory;
import io.jenkins.plugins.onmonit.exec.ExecRemoteOtelContribProcessFactory;
import io.jenkins.plugins.onmonit.testing.DefaultPortLock;
import io.jenkins.plugins.onmonit.testing.Loopback;
import io.jenkins.plugins.onmonit.testing.Marker;
import io.jenkins.plugins.onmonit.testing.StandIn;
import io.jenkins.plugins.onmonit.testing.StandIns;
import io.jenkins.plugins.onmonit.testing.TestAgents;
import io.jenkins.plugins.onmonit.util.BinaryCache;
import io.jenkins.plugins.onmonit.util.ComputerInfo;
import io.jenkins.plugins.onmonit.util.RemoteComputerInfoRetriever;
import io.jenkins.plugins.onmonit.util.StandInPins;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.awaitility.Awaitility;
import org.awaitility.core.ConditionTimeoutException;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.flow.FlowExecution;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.test.steps.SemaphoreStep;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/**
 * Aborting a build while {@code onMonit} is still starting its processes. The start-up runs on a worker thread, which
 * {@code stop()} interrupts once it has stopped what was launched so far: the start-up has to end there, and whatever
 * it launches regardless has to be stopped by the start-up itself, even once the enclosing {@code node} block has
 * ended, as nothing else would.
 *
 * <p>The start-up's own messages cannot tell when it has ended: once the step has failed, its log is closed, and what
 * the start-up prints after that is lost. The tests wait for its worker thread instead, which keeps the step's {@link
 * ONMonitoringStepExecution#blocksRestart()} true while it runs.
 */
@ExtendWith(DefaultPortLock.class)
@WithJenkins
class ONMonitoringStepStartupAbortTest {

    /** The {@code semaphore} step in {@link #HOLD_AFTER_ONMONIT}: each test has its own Jenkins home and runs one build. */
    private static final String HOLD_ID = "hold/1";

    /**
     * Keeps the {@code node} block going after {@code onMonit} has failed, as a {@code post} section does, until the
     * test releases {@link #HOLD_ID}.
     */
    private static final String HOLD_AFTER_ONMONIT = "semaphore 'hold'";

    @TempDir
    Path tmp;

    private Path markerDir;
    private AutoCloseable standInPins;

    @BeforeEach
    void setUp() throws Exception {
        assumeTrue(StandIns.supported());
        markerDir = Files.createDirectories(tmp.resolve("markers"));
        TestAgents.deleteResourceRoot();
        standInPins = StandInPins.install();
    }

    @AfterEach
    void tearDown() throws Exception {
        try {
            if (markerDir != null) {
                StandIns.killAll(markerDir);
                TestAgents.deleteResourceRoot();
            }
        } finally {
            if (standInPins != null) {
                standInPins.close();
            }
        }
    }

    /**
     * The abort comes while the PATH source runs {@code node_exporter --version}. The start-up ends there: it neither
     * reports node_exporter as missing nor falls back to uploading it, and launches nothing.
     */
    @Test
    void abortDuringVersionProbeEndsStartup(JenkinsRule j) throws Exception {
        // The probe that waits for the abort is a shell script.
        assumeTrue(!RemoteComputerInfoRetriever.isWindows());
        globalEnv(j, "OTEL_EXPORTER_OTLP_ENDPOINT", "http://localhost:4317");
        // What the start-up would fall back to if it carried on.
        StandIns.writeResourceRoot(TestAgents.jenkinsHomeEnv());
        Path bin = StandIns.create(tmp.resolve("bin"));
        Path probing = tmp.resolve("probing");
        // The agent's PATH is only bin, so the script sets its own. It reports the probe only after a while, once its
        // launch has surely completed, so that the abort comes while the probe runs: an abort while it is being
        // launched reaches the probe in another form, see ExecRemoteProcessFactoryTest.
        Path exporter = bin.resolve("node_exporter");
        Files.writeString(exporter, "#!/bin/sh\n"
                + "PATH=/usr/bin:/bin\n"
                + "if [ \"$1\" = \"--version\" ]; then sleep 2; touch '" + probing + "'; exec sleep 60; fi\n"
                + "exit 1\n");
        Files.setPosixFilePermissions(exporter, PosixFilePermissions.fromString("rwxr-xr-x"));
        TestAgents.agent(j, "t", bin, markerDir);
        WorkflowRun run = job(j, "onMonit { echo 'inside' }").scheduleBuild2(0).waitForStart();
        try {
            await(run, "the version probe to start", () -> Files.exists(probing));
            ONMonitoringStepExecution execution = execution(run);
            run.doStop();
            SemaphoreStep.waitForStart(HOLD_ID, run);
            await(run, "the start-up to end", () -> !execution.blocksRestart());
            String log = JenkinsRule.getLog(run);
            assertThat(StandIns.markers(markerDir))
                    .as("stand-ins launched after the abort; build log:\n%s", log)
                    .isEmpty();
            assertThat(log).doesNotContain("Could not find node_exporter");
            assertThat(log).doesNotContain("(uploaded node_exporter from master to remote machine)");
        } finally {
            SemaphoreStep.success(HOLD_ID, null);
        }
        j.assertBuildStatus(Result.ABORTED, j.waitForCompletion(run));
        j.assertLogNotContains("inside", run);
    }

    /**
     * The abort comes while the agent downloads node_exporter. The download reports the interrupt as a failure of its
     * own, but the start-up ends there all the same, rather than falling back to uploading node_exporter.
     */
    @Test
    void abortDuringDownloadEndsStartup(JenkinsRule j) throws Exception {
        globalEnv(j, "OTEL_EXPORTER_OTLP_ENDPOINT", "http://localhost:4317");
        // What the start-up would fall back to if it carried on.
        StandIns.writeResourceRoot(TestAgents.jenkinsHomeEnv());
        CountDownLatch requested = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        // Answers only once released, so that the download is still running when the build is aborted.
        server.createContext("/", exchange -> {
            try (exchange) {
                requested.countDown();
                release.await(2, TimeUnit.MINUTES);
                exchange.sendResponseHeaders(404, -1);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
        try {
            ONMonitConfig.get().setDownloadBaseUrl(Loopback.httpUrl(server.getAddress().getPort()));
            TestAgents.agent(j, "t", TestAgents.emptyDir(tmp), markerDir);
            WorkflowRun run = job(j, "onMonit { echo 'inside' }").scheduleBuild2(0).waitForStart();
            try {
                assertThat(requested.await(1, TimeUnit.MINUTES))
                        .as("node_exporter download requested")
                        .isTrue();
                ONMonitoringStepExecution execution = execution(run);
                run.doStop();
                SemaphoreStep.waitForStart(HOLD_ID, run);
                await(run, "the start-up to end", () -> !execution.blocksRestart());
                String log = JenkinsRule.getLog(run);
                assertThat(StandIns.markers(markerDir))
                        .as("stand-ins launched after the abort; build log:\n%s", log)
                        .isEmpty();
                assertThat(log).contains("(download node_exporter from web to remote machine)");
                // Printed right after the download fails, before onMonit's log is closed, if the start-up carries on.
                assertThat(log).doesNotContain("(uploaded node_exporter from master to remote machine)");
            } finally {
                SemaphoreStep.success(HOLD_ID, null);
            }
            j.assertBuildStatus(Result.ABORTED, j.waitForCompletion(run));
        } finally {
            release.countDown();
            server.stop(0);
        }
    }

    /**
     * When the download server accepts the connection but never responds, the download times out and {@code onMonit}
     * falls back to the next source instead of hanging.
     */
    @Test
    void downloadTimeoutFallsBackToNextSource(JenkinsRule j) throws Exception {
        globalEnv(j, "OTEL_EXPORTER_OTLP_ENDPOINT", "http://localhost:4317");
        StandIns.writeResourceRoot(TestAgents.jenkinsHomeEnv());
        CountDownLatch release = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                release.await(2, TimeUnit.MINUTES);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
        String prevConnect = System.getProperty(BinaryCache.DOWNLOAD_CONNECT_TIMEOUT_PROPERTY);
        String prevRead = System.getProperty(BinaryCache.DOWNLOAD_READ_TIMEOUT_PROPERTY);
        System.setProperty(BinaryCache.DOWNLOAD_CONNECT_TIMEOUT_PROPERTY, "1000");
        System.setProperty(BinaryCache.DOWNLOAD_READ_TIMEOUT_PROPERTY, "1000");
        try {
            ONMonitConfig.get().setDownloadBaseUrl(Loopback.httpUrl(server.getAddress().getPort()));
            TestAgents.agent(j, "t", TestAgents.emptyDir(tmp), markerDir);
            WorkflowJob job = j.createProject(WorkflowJob.class, "p");
            job.setDefinition(new CpsFlowDefinition("node('t') {\n  onMonit { echo 'inside' }\n}", true));
            WorkflowRun run = j.buildAndAssertSuccess(job);
            j.assertLogContains("inside", run);
            j.assertLogContains("(download node_exporter from web to remote machine)", run);
            j.assertLogContains("SocketTimeoutException", run);
            j.assertLogContains("(uploaded node_exporter from master to remote machine)", run);
        } finally {
            restoreProperty(BinaryCache.DOWNLOAD_CONNECT_TIMEOUT_PROPERTY, prevConnect);
            restoreProperty(BinaryCache.DOWNLOAD_READ_TIMEOUT_PROPERTY, prevRead);
            release.countDown();
            server.stop(0);
        }
    }

    /**
     * When the download server sends headers and part of the body then stalls, the download times out, the next source
     * is tried, and no partial temporary file remains in the cache.
     */
    @Test
    void stalledDownloadBodyTimesOutAndLeavesNoPartialCacheFile(JenkinsRule j) throws Exception {
        globalEnv(j, "OTEL_EXPORTER_OTLP_ENDPOINT", "http://localhost:4317");
        StandIns.writeResourceRoot(TestAgents.jenkinsHomeEnv());
        CountDownLatch release = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, 1024);
                OutputStream out = exchange.getResponseBody();
                out.write(new byte[] {1, 2, 3, 4});
                out.flush();
                release.await(2, TimeUnit.MINUTES);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
        String prevConnect = System.getProperty(BinaryCache.DOWNLOAD_CONNECT_TIMEOUT_PROPERTY);
        String prevRead = System.getProperty(BinaryCache.DOWNLOAD_READ_TIMEOUT_PROPERTY);
        System.setProperty(BinaryCache.DOWNLOAD_CONNECT_TIMEOUT_PROPERTY, "1000");
        System.setProperty(BinaryCache.DOWNLOAD_READ_TIMEOUT_PROPERTY, "1000");
        try {
            ONMonitConfig.get().setDownloadBaseUrl(Loopback.httpUrl(server.getAddress().getPort()));
            DumbSlave agent = TestAgents.agent(j, "t", TestAgents.emptyDir(tmp), markerDir);
            WorkflowJob job = j.createProject(WorkflowJob.class, "p");
            job.setDefinition(new CpsFlowDefinition("node('t') {\n  onMonit { echo 'inside' }\n}", true));
            WorkflowRun run = j.buildAndAssertSuccess(job);
            j.assertLogContains("inside", run);
            j.assertLogContains("SocketTimeoutException", run);
            j.assertLogContains("(uploaded node_exporter from master to remote machine)", run);
            Path cacheRoot = Path.of(agent.getRemoteFS(), "caches", "opentelemetry-agent-metrics");
            try (Stream<Path> files = Files.walk(cacheRoot)) {
                List<Path> partialFiles = files.filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().contains(".tmp"))
                        .toList();
                assertThat(partialFiles)
                        .as("partial temp files remaining in cache")
                        .isEmpty();
            }
        } finally {
            restoreProperty(BinaryCache.DOWNLOAD_CONNECT_TIMEOUT_PROPERTY, prevConnect);
            restoreProperty(BinaryCache.DOWNLOAD_READ_TIMEOUT_PROPERTY, prevRead);
            release.countDown();
            server.stop(0);
        }
    }

    /**
     * A download timeout is reported as a normal failure rather than a build abort, even when no fallback source
     * succeeds.
     */
    @Test
    void downloadTimeoutDoesNotAbortBuild(JenkinsRule j) throws Exception {
        globalEnv(j, "OTEL_EXPORTER_OTLP_ENDPOINT", "http://localhost:4317");
        CountDownLatch release = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                release.await(2, TimeUnit.MINUTES);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
        String prevConnect = System.getProperty(BinaryCache.DOWNLOAD_CONNECT_TIMEOUT_PROPERTY);
        String prevRead = System.getProperty(BinaryCache.DOWNLOAD_READ_TIMEOUT_PROPERTY);
        System.setProperty(BinaryCache.DOWNLOAD_CONNECT_TIMEOUT_PROPERTY, "1000");
        System.setProperty(BinaryCache.DOWNLOAD_READ_TIMEOUT_PROPERTY, "1000");
        try {
            ONMonitConfig.get().setDownloadBaseUrl(Loopback.httpUrl(server.getAddress().getPort()));
            TestAgents.agent(j, "t", TestAgents.emptyDir(tmp), markerDir);
            WorkflowJob job = j.createProject(WorkflowJob.class, "p");
            job.setDefinition(new CpsFlowDefinition(
                    "node('t') {\n  try {\n    onMonit { echo 'inside' }\n  } finally {\n    echo 'after'\n  }\n}",
                    true));
            WorkflowRun run = j.assertBuildStatus(Result.FAILURE, job.scheduleBuild2(0).get());
            j.assertLogContains("SocketTimeoutException", run);
            j.assertLogContains("after", run);
            j.assertLogNotContains("inside", run);
        } finally {
            restoreProperty(BinaryCache.DOWNLOAD_CONNECT_TIMEOUT_PROPERTY, prevConnect);
            restoreProperty(BinaryCache.DOWNLOAD_READ_TIMEOUT_PROPERTY, prevRead);
            release.countDown();
            server.stop(0);
        }
    }

    private static void restoreProperty(String key, String previousValue) {
        if (previousValue == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, previousValue);
        }
    }

    /**
     * The start-up launches the collector only after the abort has stopped the processes, and ends only after the
     * enclosing {@code node} block has: it still stops the collector and deletes its config, which holds the OTLP
     * headers, although the step context can no longer provide a launcher or the workspace by then. A collector start
     * that misses the abort's interrupt stands in for anything that lets the start-up carry on past the abort, such as
     * a launch that was already under way.
     */
    @Test
    void startupEndingAfterNodeBlockStopsWhatItLaunched(JenkinsRule j) throws Exception {
        globalEnv(j, "OTEL_EXPORTER_OTLP_ENDPOINT", "http://localhost:4317");
        HeldCollector factory = onlyCollectorFactory(new HeldCollector(Hold.START));
        DumbSlave agent = TestAgents.agent(j, "t", StandIns.create(tmp.resolve("bin")), markerDir);
        Path gate = tmp.resolve("gate");
        WorkflowRun run = job(j, "onMonit" + gated(gate) + " { echo 'inside' }")
                .scheduleBuild2(0)
                .waitForStart();
        Marker collector;
        try {
            try {
                factory.awaitEntered();
                run.doStop();
                // onMonit has failed, and stop() has stopped the processes, before the collector is launched.
                SemaphoreStep.waitForStart(HOLD_ID, run);
            } finally {
                factory.release.countDown();
            }
            await(run, "the collector to be launched", () -> collectorMarker().isPresent());
            collector = collectorMarker().orElseThrow();
        } finally {
            SemaphoreStep.success(HOLD_ID, null);
        }
        j.assertBuildStatus(Result.ABORTED, j.waitForCompletion(run));
        j.assertLogNotContains("inside", run);
        // The collector becomes ready, so its start returns, and the start-up fails at its next step context lookup.
        Files.writeString(gate, "open");
        awaitDead(List.of(collector), Duration.ofSeconds(30));
        Path wsTmp = Path.of(agent.getRemoteFS(), "workspace", "p@tmp");
        Awaitility.await()
                .atMost(Duration.ofSeconds(10))
                .untilAsserted(() -> assertThat(collectorConfigs(wsTmp))
                        .as("collector config left in " + wsTmp)
                        .isEmpty());
    }

    /**
     * A start-up that misses the abort's interrupt, as when something on the way drops it, launches nothing once the
     * step has been stopped.
     */
    @Test
    void startupMissingTheAbortLaunchesNothing(JenkinsRule j) throws Exception {
        globalEnv(j, "OTEL_EXPORTER_OTLP_ENDPOINT", "http://localhost:4317");
        HeldCollector factory = onlyCollectorFactory(new HeldCollector(Hold.CREATE));
        TestAgents.agent(j, "t", StandIns.create(tmp.resolve("bin")), markerDir);
        WorkflowRun run = job(j, "onMonit { echo 'inside' }").scheduleBuild2(0).waitForStart();
        try {
            ONMonitoringStepExecution execution;
            try {
                factory.awaitEntered();
                execution = execution(run);
                run.doStop();
                SemaphoreStep.waitForStart(HOLD_ID, run);
            } finally {
                factory.release.countDown();
            }
            await(run, "the start-up to end", () -> !execution.blocksRestart());
            assertThat(StandIns.markers(markerDir))
                    .as("stand-ins launched after the abort; build log:\n%s", JenkinsRule.getLog(run))
                    .isEmpty();
        } finally {
            SemaphoreStep.success(HOLD_ID, null);
        }
        j.assertBuildStatus(Result.ABORTED, j.waitForCompletion(run));
        j.assertLogNotContains("inside", run);
    }

    /** A job whose {@code node} block runs {@code onMonit}, then {@link #HOLD_AFTER_ONMONIT}, however it ended. */
    private static WorkflowJob job(JenkinsRule j, String onMonit) throws Exception {
        WorkflowJob job = j.createProject(WorkflowJob.class, "p");
        job.setDefinition(new CpsFlowDefinition(
                "node('t') {\n  try {\n    " + onMonit + "\n  } finally {\n    " + HOLD_AFTER_ONMONIT + "\n  }\n}",
                true));
        return job;
    }

    /** Step arguments that make the otelcol stand-in of this {@code onMonit} wait for {@code gate} before it is ready. */
    private static String gated(Path gate) {
        String arg = StandIn.GATE_FILE_ARG + gate.toAbsolutePath().toString().replace('\\', '/');
        return "(ocAdditionalOptions: '\"" + arg + "\"')";
    }

    /** The running {@code onMonit} step of {@code run}. */
    private static ONMonitoringStepExecution execution(WorkflowRun run) throws Exception {
        FlowExecution flow = run.getExecution();
        assertThat(flow).isNotNull();
        return flow.getCurrentExecutions(true).get().stream()
                .filter(ONMonitoringStepExecution.class::isInstance)
                .map(ONMonitoringStepExecution.class::cast)
                .findFirst()
                .orElseThrow();
    }

    /** Makes {@code factory} the only collector factory. */
    private static <F extends RemoteOtelContribProcessFactory> F onlyCollectorFactory(F factory) {
        // ExtensionList.add(int, T) ignores the index, so remove the real factory instead of relying on the order.
        ExtensionList<RemoteOtelContribProcessFactory> factories =
                ExtensionList.lookup(RemoteOtelContribProcessFactory.class);
        factories.remove(factories.get(DelegatedOtelContribProcessFactory.class));
        factories.add(factory);
        return factory;
    }

    private Optional<Marker> collectorMarker() {
        return StandIns.markers(markerDir).stream()
                .filter(m -> m.role() == StandIn.Role.OTELCOL)
                .findFirst();
    }

    /** The collector configs, {@code otel-<cookie>.yaml}, in the workspace's temporary directory {@code wsTmp}. */
    private static List<Path> collectorConfigs(Path wsTmp) throws IOException {
        if (!Files.isDirectory(wsTmp)) {
            return List.of();
        }
        try (Stream<Path> files = Files.list(wsTmp)) {
            return files.filter(f -> f.getFileName().toString().matches("otel-.*\\.yaml"))
                    .toList();
        }
    }

    /** Waits up to a minute for {@code condition}, failing with the build log. */
    private static void await(WorkflowRun run, String what, Callable<Boolean> condition) throws IOException {
        try {
            Awaitility.await().atMost(Duration.ofMinutes(1)).until(condition);
        } catch (ConditionTimeoutException e) {
            throw new AssertionError("Timed out waiting for " + what + "; build log:\n" + JenkinsRule.getLog(run), e);
        }
    }

    /** Where {@link HeldCollector} holds the start-up. */
    private enum Hold {
        /** Where the collector is created, before either process is launched. */
        CREATE,
        /** In the collector's start, before it is launched. */
        START
    }

    /**
     * Provides the collector like the PATH factory, but holds the start-up until the test releases it, missing an
     * interrupt meanwhile, as a start-up that does not see the abort would.
     */
    private static final class HeldCollector extends RemoteOtelContribProcessFactory {

        private final ExecRemoteOtelContribProcessFactory delegate = new ExecRemoteOtelContribProcessFactory();

        private final Hold hold;

        private final CountDownLatch entered = new CountDownLatch(1);

        final CountDownLatch release = new CountDownLatch(1);

        HeldCollector(Hold hold) {
            this.hold = hold;
        }

        void awaitEntered() throws InterruptedException {
            assertThat(entered.await(2, TimeUnit.MINUTES))
                    .as("start-up held at " + hold)
                    .isTrue();
        }

        @Override
        public String getDisplayName() {
            return "Exec otelcol-contrib, held";
        }

        @Override
        public boolean isSupported(Launcher launcher, TaskListener listener, ComputerInfo info) {
            return true;
        }

        @Override
        public RemoteOtelContribProcess create(
                LauncherProvider launcherProvider,
                TaskListener listener,
                ComputerInfo info,
                FilePath temp,
                String envCookie,
                String additionalOptions,
                boolean debug)
                throws Throwable {
            if (hold == Hold.CREATE) {
                pass();
            }
            RemoteOtelContribProcess process =
                    delegate.create(launcherProvider, listener, info, temp, envCookie, additionalOptions, debug);
            return new RemoteOtelContribProcess() {
                @Override
                public void start(TaskListener listener, String config) throws IOException, InterruptedException {
                    if (hold == Hold.START) {
                        pass();
                    }
                    process.start(listener, config);
                }

                @Override
                public void stop(TaskListener listener) throws IOException, InterruptedException {
                    process.stop(listener);
                }

                @Override
                public void stop(TaskListener listener, Launcher launcher) throws IOException, InterruptedException {
                    process.stop(listener, launcher);
                }
            };
        }

        /** Waits up to two minutes until released; an interrupt meanwhile is lost. */
        private void pass() {
            entered.countDown();
            Instant deadline = Instant.now().plus(Duration.ofMinutes(2));
            while (Instant.now().isBefore(deadline)) {
                try {
                    if (release.await(100, TimeUnit.MILLISECONDS)) {
                        return;
                    }
                } catch (InterruptedException e) {
                    // lost on purpose
                }
            }
            throw new AssertionError("start-up held at " + hold + " not released");
        }
    }
}
