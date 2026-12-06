package io.jenkins.plugins.onmonit;

import static io.jenkins.plugins.onmonit.testing.JenkinsFixtures.globalEnv;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.sun.net.httpserver.HttpServer;
import hudson.model.Result;
import io.jenkins.plugins.onmonit.testing.DefaultPortLock;
import io.jenkins.plugins.onmonit.testing.Loopback;
import io.jenkins.plugins.onmonit.testing.StandIns;
import io.jenkins.plugins.onmonit.testing.TestAgents;
import io.jenkins.plugins.onmonit.util.RemoteComputerInfoRetriever;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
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
 * {@code stop()} interrupts once it has stopped what was launched so far: the start-up has to end there.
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

    @BeforeEach
    void setUp() throws Exception {
        assumeTrue(StandIns.supported());
        markerDir = Files.createDirectories(tmp.resolve("markers"));
        TestAgents.deleteResourceRoot();
    }

    @AfterEach
    void tearDown() {
        if (markerDir != null) {
            StandIns.killAll(markerDir);
            TestAgents.deleteResourceRoot();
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

    /** A job whose {@code node} block runs {@code onMonit}, then {@link #HOLD_AFTER_ONMONIT}, however it ended. */
    private static WorkflowJob job(JenkinsRule j, String onMonit) throws Exception {
        WorkflowJob job = j.createProject(WorkflowJob.class, "p");
        job.setDefinition(new CpsFlowDefinition(
                "node('t') {\n  try {\n    " + onMonit + "\n  } finally {\n    " + HOLD_AFTER_ONMONIT + "\n  }\n}",
                true));
        return job;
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

    /** Waits up to a minute for {@code condition}, failing with the build log. */
    private static void await(WorkflowRun run, String what, Callable<Boolean> condition) throws IOException {
        try {
            Awaitility.await().atMost(Duration.ofMinutes(1)).until(condition);
        } catch (ConditionTimeoutException e) {
            throw new AssertionError("Timed out waiting for " + what + "; build log:\n" + JenkinsRule.getLog(run), e);
        }
    }
}
