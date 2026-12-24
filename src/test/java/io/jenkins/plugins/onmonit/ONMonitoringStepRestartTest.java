package io.jenkins.plugins.onmonit;

import static io.jenkins.plugins.onmonit.testing.JenkinsFixtures.globalEnv;
import static io.jenkins.plugins.onmonit.testing.Lifecycle.alive;
import static io.jenkins.plugins.onmonit.testing.Lifecycle.assertAlive;
import static io.jenkins.plugins.onmonit.testing.Lifecycle.awaitDead;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import hudson.ExtensionList;
import hudson.FilePath;
import hudson.Launcher;
import hudson.model.Computer;
import hudson.model.Node;
import hudson.model.Result;
import hudson.model.TaskListener;
import hudson.remoting.Channel;
import hudson.slaves.ComputerListener;
import io.jenkins.plugins.onmonit.testing.DefaultPortLock;
import io.jenkins.plugins.onmonit.testing.HeldBuilds;
import io.jenkins.plugins.onmonit.testing.Marker;
import io.jenkins.plugins.onmonit.testing.StandIn;
import io.jenkins.plugins.onmonit.testing.StandIns;
import io.jenkins.plugins.onmonit.testing.TestAgents;
import io.jenkins.plugins.onmonit.util.AvailablePortRetriever;
import io.jenkins.plugins.onmonit.util.BinaryCache;
import io.jenkins.plugins.onmonit.util.StandInPins;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import jenkins.slaves.restarter.SlaveRestarter;
import org.awaitility.Awaitility;
import org.awaitility.core.ConditionTimeoutException;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.test.steps.SemaphoreStep;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.jvnet.hudson.test.ChannelShutdownListener;
import org.jvnet.hudson.test.EndOfTestListener;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.TestExtension;
import org.jvnet.hudson.test.junit.jupiter.InboundAgentExtension;
import org.jvnet.hudson.test.junit.jupiter.JenkinsSessionExtension;

/**
 * {@code onMonit} across a controller restart (#143).
 *
 * <p>The agent is an inbound agent whose JVM, and with it the processes the plugin started, survives the restart, as
 * on inbound agents in production. The {@code TestAgents} agents would not do: their launcher kills the agent's whole
 * process tree when the controller shuts down, so checks for leftover processes would pass whatever the plugin does.
 *
 * <p>The inbound agent inherits the test JVM's environment, so the stand-ins are uploaded from the controller (see
 * {@link StandIns#writeResourceRoot}) and are told their marker directory through the step's options.
 */
@ExtendWith(DefaultPortLock.class)
class ONMonitoringStepRestartTest {

    private static final Duration DEAD = Duration.ofSeconds(15);

    private static final String AGENT = "remote";
    private static final String HEADER_ENV = "ONMONIT_OTLP_HEADER_1";
    private static final String RESTART_TEST_HEADER = "Bearer only-for-the-restart-test";

    /**
     * The body that holds the build across the restarts. {@code semaphore} waits without running anything and resumes
     * after a restart. {@link HeldBuilds#HOLD} would not do: its {@code waitUntil} polls with {@code fileExists}, and a
     * poll that straddles the shutdown sometimes ends the build, either because the {@code fileExists} call cannot
     * resume or because {@code waitUntil} schedules its next poll after Jenkins has stopped.
     */
    private static final String HOLD = "echo 'inside'\nsemaphore 'hold'";

    /** The {@code semaphore} step in {@link #HOLD}: each test has its own Jenkins home and runs one build. */
    private static final String HOLD_ID = "hold/1";

    /**
     * A body to abort: {@code sleep} rather than {@link HeldBuilds#HOLD}, whose {@code waitUntil} sometimes loses the
     * abort (see {@code ONMonitoringStepTest.abortInsideBlockStopsProcesses}).
     */
    private static final String SLEEPING_BODY = "echo 'inside'\nsleep 600";

    /** The warning logged when the processes cannot be restarted after a controller restart. */
    private static final String RESTART_FAILED = Messages.ONMonitoringStep_CouldNotRestartProcesses();

    @RegisterExtension
    private final JenkinsSessionExtension sessions = new JenkinsSessionExtension();

    @RegisterExtension
    private final InboundAgentExtension inboundAgents = new InboundAgentExtension();

    @TempDir
    Path tmp;

    private Path markerDir;
    private AutoCloseable standInPins;


    /** The stand-ins that were running when the controller went down. */
    private List<Marker> beforeRestart;

    @BeforeEach
    void setUp() throws Exception {
        assumeTrue(StandIns.supported());
        markerDir = Files.createDirectories(tmp.resolve("markers"));
        TestAgents.deleteResourceRoot();
        HeldReconnect.reset();
        standInPins = StandInPins.install();
    }

    @AfterEach
    void tearDown() throws Exception {
        HeldReconnect.reset();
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
     * The body is running when the controller restarts: the processes from before the restart are killed, new ones run
     * for the rest of the body, and none are left after the build.
     */
    @Test
    void bodyRunningRestartsProcesses() throws Throwable {
        sessions.then(j -> {
            globalEnv(j, "OTEL_EXPORTER_OTLP_HEADERS", "Authorization=" + RESTART_TEST_HEADER);
            WorkflowJob job = job(j, onAgent(options(null, null, StandIn.OBSERVE_ENV_ARG + HEADER_ENV), HOLD));
            hold(j, job);
            beforeRestart = awaitMarkers(2);
            assertAlive(beforeRestart);
            assertCollectorHeaderEnvironment(beforeRestart);
            HeldReconnect.hold();
        });
        sessions.then(j -> {
            WorkflowRun run = build(j);
            assertStillAliveAfterRestart();
            List<Marker> afterRestart = awaitNewMarkers(2);
            assertCollectorHeaderEnvironment(afterRestart);
            assertThat(afterRestart)
                    .extracting(Marker::role)
                    .containsExactlyInAnyOrder(StandIn.Role.OTELCOL, StandIns.exporterRole());
            awaitDead(beforeRestart, DEAD);
            awaitOccurrences(run, Messages.ONMonitoringStep_Started(), 2);
            // still inside the held body
            assertThat(run.isBuilding()).isTrue();
            assertAlive(afterRestart);
            releaseHold();
            j.assertBuildStatusSuccess(j.waitForCompletion(run));
            awaitDead(StandIns.markers(markerDir), DEAD);
            // Including the one rendered before the restart.
            assertNoCollectorConfigLeft(beforeRestart);
        });
    }

    /**
     * The controller restarts while the processes are still starting: the step fails and its processes are killed. The
     * restart happens in the same JVM, so the start-up thread from before the restart may still be alive; letting it
     * finish must not run the body or start a process.
     */
    @Test
    void restartWhileStartingFailsStepAndCleansUp() throws Throwable {
        Path gate = tmp.resolve("gate");
        sessions.then(j -> {
            WorkflowJob job = job(j, onAgent(options(gate, null), "echo 'body-ran'"));
            job.scheduleBuild2(0).waitForStart();
            beforeRestart = awaitMarkers(2);
            assertAlive(beforeRestart);
            HeldReconnect.hold();
        });
        sessions.then(j -> {
            WorkflowRun run = build(j);
            assertStillAliveAfterRestart();
            j.assertBuildStatus(Result.FAILURE, j.waitForCompletion(run));
            awaitDead(beforeRestart, DEAD);
            Files.writeString(gate, "open");
            awaitNothingAlive();
            assertThat(StandIns.markers(markerDir)).hasSize(2);
            j.assertLogNotContains("body-ran", run);
            assertNoCollectorConfigLeft(beforeRestart);
        });
    }

    /**
     * The controller goes down again while the processes are being restarted after a first restart, with the body
     * running all along: the next resume restarts the processes again and the body carries on, rather than taking the
     * still-starting path and failing the build.
     *
     * <p>{@code blocksRestart()} is true during that restart and is saved with the program, as during a startup. The
     * test harness does not wait for it before shutting down, so the second restart stands in for a hard one.
     */
    @Test
    void restartWhileProcessesRestartKeepsBody() throws Throwable {
        Path gate = tmp.resolve("gate");
        sessions.then(j -> {
            Files.writeString(gate, "open");
            WorkflowJob job = job(j, onAgent(options(gate, null), HOLD + "\necho 'after-restarts'"));
            hold(j, job);
            beforeRestart = awaitMarkers(2);
            // the collector restarted after the first restart waits for the gate
            Files.delete(gate);
            HeldReconnect.hold();
        });
        sessions.then(j -> {
            // As in the first session, or the agent re-execs its JVM when it reconnects to the next one. The agent
            // gets the list when it comes online, so it is held until the list has been cleared.
            ExtensionList.lookup(SlaveRestarter.class).clear();
            keepChannelsOpenOnShutdown();
            HeldReconnect.awaitHeld();
            HeldReconnect.release();
            WorkflowRun run = build(j);
            awaitNewMarkers(2);
            assertThat(run.isBuilding()).isTrue();
            beforeRestart = StandIns.markers(markerDir);
        });
        sessions.then(j -> {
            Files.writeString(gate, "open");
            WorkflowRun run = build(j);
            // started before the first restart and after the second one
            awaitOccurrences(run, Messages.ONMonitoringStep_Started(), 2);
            List<Marker> afterRestart = awaitNewMarkers(2);
            assertThat(afterRestart)
                    .extracting(Marker::role)
                    .containsExactlyInAnyOrder(StandIn.Role.OTELCOL, StandIns.exporterRole());
            assertThat(run.isBuilding()).isTrue();
            releaseHold();
            j.assertBuildStatusSuccess(j.waitForCompletion(run));
            j.assertLogContains("after-restarts", run);
            awaitNothingAlive();
            assertNoCollectorConfigLeft(afterRestart);
        });
    }

    /**
     * Restarting the processes after the controller restart fails (node_exporter starts, otelcol does not): the build
     * log says so, nothing is left running, and the body carries on without metrics instead of being interrupted.
     */
    @Test
    void failedRestartDoesNotFailBuild() throws Throwable {
        Path fail = tmp.resolve("fail");
        sessions.then(j -> {
            WorkflowJob job = job(j, onAgent(options(null, fail), HOLD + "\necho 'after-restart'"));
            hold(j, job);
            beforeRestart = awaitMarkers(2);
            Files.writeString(fail, "otelcol fails from now on");
        });
        sessions.then(j -> {
            WorkflowRun run = build(j);
            awaitOccurrences(run, RESTART_FAILED, 1);
            List<Marker> afterRestart = awaitNewMarkers(1);
            assertThat(afterRestart).extracting(Marker::role).containsExactly(StandIns.exporterRole());
            awaitDead(StandIns.markers(markerDir), DEAD);
            releaseHold();
            j.assertBuildStatusSuccess(j.waitForCompletion(run));
            j.assertLogContains("after-restart", run);
            j.assertLogContains("Failed to start otelcol-contrib", run);
        });
    }

    /**
     * The build is aborted while the collector started after the controller restart is not ready yet: nothing is left
     * running once it would have become ready.
     */
    @Test
    void abortWhileCollectorRestartsLeavesNothing() throws Throwable {
        Path gate = tmp.resolve("gate");
        sessions.then(j -> {
            Files.writeString(gate, "open");
            WorkflowRun run = HeldBuilds.hold(j, job(j, onAgent(options(gate, null), SLEEPING_BODY)));
            j.waitForMessage("Sleeping for", run);
            beforeRestart = awaitMarkers(2);
            // the collector started after the restart waits for the gate
            Files.delete(gate);
        });
        sessions.then(j -> {
            WorkflowRun run = build(j);
            assertThat(awaitNewMarkers(2))
                    .extracting(Marker::role)
                    .containsExactlyInAnyOrder(StandIn.Role.OTELCOL, StandIns.exporterRole());
            abort(j, run);
            Files.writeString(gate, "open");
            awaitNothingAlive();
        });
    }

    /**
     * The body ends after the controller restart while restarting the processes has not launched any yet (it waits for
     * the agent's port lock, which the test holds), and the {@code node} block carries on: the processes launched after
     * the body ended are killed too, rather than left running on the agent.
     *
     * <p>An abort instead of the body ending would not show this: once the build ends, the step has no launcher left,
     * so restarting the processes fails before it launches any.
     */
    @Test
    void bodyEndingBeforeProcessesRestartLeavesNothing() throws Throwable {
        sessions.then(j -> {
            String script = "node('t') {\n"
                    + "onMonit" + options() + " {\n" + HOLD + "\n}\n"
                    + "echo 'after-onMonit'\n"
                    + "waitUntil(initialRecurrencePeriod: 200) { fileExists('release-node') }\n"
                    + "}";
            hold(j, job(j, script));
            beforeRestart = awaitMarkers(2);
            HeldReconnect.hold();
        });
        sessions.then(j -> {
            WorkflowRun run = build(j);
            HeldReconnect.awaitHeld();
            Semaphore portLock = AvailablePortRetriever.getSyncOjbectForLauncher(
                    new Launcher.RemoteLauncher(TaskListener.NULL, HeldReconnect.channel(), true));
            portLock.acquire();
            try {
                HeldReconnect.release();
                Awaitility.await().atMost(Duration.ofSeconds(60)).until(portLock::hasQueuedThreads);
                releaseHold();
                j.waitForMessage("after-onMonit", run);
            } finally {
                portLock.release();
            }
            // the restart launches both processes once it has the port lock; wait for them so that they are checked
            awaitNewMarkers(2);
            awaitNothingAlive();
            agent(j).getWorkspaceFor(run.getParent()).child("release-node").write("x", "UTF-8");
            j.assertBuildStatusSuccess(j.waitForCompletion(run));
        });
    }

    /**
     * Like {@link #bodyEndingBeforeProcessesRestartLeavesNothing}, but the {@code node} block ends while the collector
     * launched after the body ended is not ready yet.
     */
    @Test
    void nodeBlockEndingWhileProcessesRestartLeavesNothing() throws Throwable {
        Path gate = tmp.resolve("gate");
        sessions.then(j -> {
            Files.writeString(gate, "open");
            String script = "node('t') {\n"
                    + "onMonit" + options(gate, null) + " {\n" + HOLD + "\n}\n"
                    + "echo 'after-onMonit'\n"
                    + "waitUntil(initialRecurrencePeriod: 200) { fileExists('release-node') }\n"
                    + "}";
            hold(j, job(j, script));
            beforeRestart = awaitMarkers(2);
            HeldReconnect.hold();
        });
        sessions.then(j -> {
            WorkflowRun run = build(j);
            HeldReconnect.awaitHeld();
            Semaphore portLock = AvailablePortRetriever.getSyncOjbectForLauncher(
                    new Launcher.RemoteLauncher(TaskListener.NULL, HeldReconnect.channel(), true));
            portLock.acquire();
            try {
                HeldReconnect.release();
                Awaitility.await().atMost(Duration.ofSeconds(60)).until(portLock::hasQueuedThreads);
                releaseHold();
                j.waitForMessage("after-onMonit", run);
                // the collector launched after the body ended waits for the gate
                Files.delete(gate);
            } finally {
                portLock.release();
            }
            List<Marker> afterRestart = awaitNewMarkers(2);
            agent(j).getWorkspaceFor(run.getParent()).child("release-node").write("x", "UTF-8");
            j.assertBuildStatusSuccess(j.waitForCompletion(run));
            Files.writeString(gate, "open");
            awaitNothingAlive();
            // Stopping without the step context still deletes the rendered config.
            assertThat(collectorConfig(afterRestart)).doesNotExist();
        });
    }

    /** The body ends while the collector restarted after the controller restart is not ready yet. */
    @Test
    void bodyEndingWhileCollectorRestartsLogsNoRestartFailure() throws Throwable {
        Path gate = tmp.resolve("gate");
        sessions.then(j -> {
            Files.writeString(gate, "open");
            String script = "node('t') {\n"
                    + "onMonit" + options(gate, null) + " {\n" + HOLD + "\n}\n"
                    + "echo 'after-onMonit'\n"
                    + "waitUntil(initialRecurrencePeriod: 200) { fileExists('release-node') }\n"
                    + "}";
            hold(j, job(j, script));
            beforeRestart = awaitMarkers(2);
            Files.delete(gate);
        });
        sessions.then(j -> {
            WorkflowRun run = build(j);
            awaitNewMarkers(2);
            releaseHold();
            j.waitForMessage("after-onMonit", run);
            awaitNothingAlive();
            agent(j).getWorkspaceFor(run.getParent()).child("release-node").write("x", "UTF-8");
            j.assertBuildStatusSuccess(j.waitForCompletion(run));
            j.assertLogNotContains(RESTART_FAILED, run);
            j.assertLogNotContains("Failed to start", run);
        });
    }


    @Test
    void disconnectedAgentDoesNotFailSuccessfulBuild() throws Throwable {
        sessions.then(j -> {
            WorkflowJob job = job(j, onAgent(options(), HOLD));
            WorkflowRun run = hold(j, job);

            List<Marker> markers = awaitMarkers(2);
            assertAlive(markers);

            Computer computer = agent(j).toComputer();
            assertThat(computer).isNotNull();

            // Disconnect the agent while the Pipeline body is held.
            computer.disconnect().get(30, TimeUnit.SECONDS);
            Awaitility.await()
                    .atMost(Duration.ofSeconds(30))
                    .until(() -> computer.getChannel() == null);
            // Let the body finish after the disconnect.
            releaseHold();

            j.assertBuildStatusSuccess(j.waitForCompletion(run));
            j.assertLogContains(Messages.ONMonitoringStep_AgentUnavailable(AGENT), run);
            j.assertLogNotContains(Messages.ONMonitoringStep_Stopped(), run);
        });
    }

    @Test
    void disconnectedAgentPreservesBodyFailure() throws Throwable {
        sessions.then(j -> {
            WorkflowJob job = job(j, onAgent(options(), HOLD + "\nerror 'body failure'"));
            WorkflowRun run = hold(j, job);

            List<Marker> markers = awaitMarkers(2);
            assertAlive(markers);

            Computer computer = agent(j).toComputer();
            assertThat(computer).isNotNull();

            // Disconnect the agent while the Pipeline body is held.
            computer.disconnect().get(30, TimeUnit.SECONDS);

            Awaitility.await()
                    .atMost(Duration.ofSeconds(30))
                    .until(() -> computer.getChannel() == null);

            // Let the body fail after the agent has disconnected.
            releaseHold();

            j.assertBuildStatus(Result.FAILURE, j.waitForCompletion(run));
            j.assertLogContains("body failure", run);
            j.assertLogContains(Messages.ONMonitoringStep_AgentUnavailable(AGENT), run);
        });
    }

    @Test
    void overridingNodeNameDoesNotSkipCleanup() throws Throwable {
        sessions.then(j -> {
            String script = "node('t') {\n"
                    + "withEnv(['NODE_NAME=overridden']) {\n"
                    + "onMonit" + options() + " {\n"
                    + HOLD + "\n"
                    + "}\n"
                    + "}\n"
                    + "}";

            WorkflowRun run = hold(j, job(j, script));

            List<Marker> markers = awaitMarkers(2);
            assertAlive(markers);

            // Finish the body while NODE_NAME is still overridden.
            releaseHold();

            j.assertBuildStatusSuccess(j.waitForCompletion(run));
            j.assertLogContains(Messages.ONMonitoringStep_Stopped(), run);
            j.assertLogNotContains("[on-monit] WARNING: Could not delete", run);
            j.assertLogNotContains(Messages.ONMonitoringStep_AgentUnavailable(AGENT), run);

            awaitDead(markers, DEAD);
        });
    }


    @Test
    void reconnectedAgentStopsProcessesAndDeletesConfig() throws Throwable {
        sessions.then(j -> {
            WorkflowJob job = job(j, onAgent(options(), HOLD));
            WorkflowRun run = hold(j, job);

            List<Marker> markers = awaitMarkers(2);
            assertAlive(markers);

            Computer computer = agent(j).toComputer();
            assertThat(computer).isNotNull();

            // Hold the next inbound-agent reconnection.
            HeldReconnect.hold();

            // Disconnect while the Pipeline body is held.
            computer.disconnect().get(30, TimeUnit.SECONDS);

            Awaitility.await()
                    .atMost(Duration.ofSeconds(30))
                    .until(() -> computer.getChannel() == null);

            // Wait until the new connection is held.
            HeldReconnect.awaitHeld();

            // Allow the agent to reconnect.
            HeldReconnect.release();

            Awaitility.await()
                    .atMost(Duration.ofSeconds(30))
                    .until(() -> computer.getChannel() != null);

            // Finish the Pipeline body after reconnection.
            releaseHold();

            j.assertBuildStatusSuccess(j.waitForCompletion(run));

            // Both processes and the collector config must be cleaned up using the reconnected agent.
            j.assertLogContains(Messages.ONMonitoringStep_Stopped(), run);
            j.assertLogNotContains("[on-monit] WARNING: Could not delete", run);

            awaitDead(markers, DEAD);
            assertNoCollectorConfigLeft(markers);
        });
    }

    @Test
    void reconnectedAgentStopsProcessesAndDeletesConfigWhenBinaryCacheDisabled() throws Throwable {
        System.setProperty(BinaryCache.ENABLED_PROPERTY, "false");
        try {
            sessions.then(j -> {
                WorkflowJob job = job(j, onAgent(options(), HOLD));
                WorkflowRun run = hold(j, job);

                List<Marker> markers = awaitMarkers(2);
                assertAlive(markers);

                Computer computer = agent(j).toComputer();
                assertThat(computer).isNotNull();

                // Hold the next inbound-agent reconnection.
                HeldReconnect.hold();

                // Disconnect while the Pipeline body is held.
                computer.disconnect().get(30, TimeUnit.SECONDS);

                Awaitility.await()
                        .atMost(Duration.ofSeconds(30))
                        .until(() -> computer.getChannel() == null);

                // Wait until the new connection is held.
                HeldReconnect.awaitHeld();

                // Allow the agent to reconnect.
                HeldReconnect.release();

                Awaitility.await()
                        .atMost(Duration.ofSeconds(30))
                        .until(() -> computer.getChannel() != null);

                // Finish the Pipeline body after reconnection.
                releaseHold();

                j.assertBuildStatusSuccess(j.waitForCompletion(run));

                // Both processes and the collector config must be cleaned up using the reconnected agent.
                j.assertLogContains(Messages.ONMonitoringStep_Stopped(), run);
                j.assertLogNotContains("[on-monit] WARNING: Could not delete", run);

                awaitDead(markers, DEAD);
                assertNoCollectorConfigLeft(markers);
            });
        } finally {
            System.clearProperty(BinaryCache.ENABLED_PROPERTY);
        }
    }



    @Test
    void removedAgentDoesNotFailSuccessfulBuild() throws Throwable {
        sessions.then(j -> {
            WorkflowJob job = job(j, onAgent(options(), HOLD));
            WorkflowRun run = hold(j, job);

            List<Marker> markers = awaitMarkers(2);
            assertAlive(markers);

            // Remove the agent completely while the Pipeline body is held.
            Node remoteAgent = agent(j);
            j.jenkins.removeNode(remoteAgent);

            assertThat(j.jenkins.getNode(AGENT)).isNull();

            // Let the Pipeline body finish after agent removal.
            releaseHold();

            j.assertBuildStatusSuccess(j.waitForCompletion(run));
            j.assertLogContains(Messages.ONMonitoringStep_AgentUnavailable(AGENT), run);
            j.assertLogNotContains(Messages.ONMonitoringStep_Stopped(), run);
        });
    }


    /** The config file the collector among {@code markers} was started with. */
    private static Path collectorConfig(List<Marker> markers) {
        String prefix = "--config=file:";
        return markers.stream()
                .filter(m -> m.role() == StandIn.Role.OTELCOL)
                .flatMap(m -> m.args().stream())
                .filter(a -> a.startsWith(prefix))
                .map(a -> Path.of(a.substring(prefix.length())))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no collector among " + markers));
    }

    /**
     * No collector config is left in the directory the collector among {@code markers} had its config in, which is the
     * workspace's {@code @tmp}.
     */
    private static void assertNoCollectorConfigLeft(List<Marker> markers) throws IOException {
        Path dir = collectorConfig(markers).getParent();
        try (Stream<Path> files = Files.list(dir)) {
            assertThat(files.map(f -> f.getFileName().toString()))
                    .as("collector configs in " + dir)
                    .noneMatch(name -> name.startsWith("otel") && name.endsWith(".yaml"));
        }
    }

    /**
     * The test harness closes agent channels before Jenkins shuts down, unlike a real controller, which first suspends
     * the builds. A start-up still running would then fail the build before it could be resumed.
     */
    private static void keepChannelsOpenOnShutdown() {
        ExtensionList<EndOfTestListener> endOfTest = ExtensionList.lookup(EndOfTestListener.class);
        endOfTest.remove(endOfTest.get(ChannelShutdownListener.class));
        assertThat(endOfTest.get(ChannelShutdownListener.class)).isNull();
    }

    /** Creates the inbound agent with label {@code t}, and the stand-ins it gets uploaded. */
    private void agentAndStandIns(JenkinsRule j) throws Exception {
        // Otherwise the agent JVM restarts itself when it reconnects, as it does by default where it can.
        ExtensionList.lookup(SlaveRestarter.class).clear();
        keepChannelsOpenOnShutdown();
        globalEnv(j, "OTEL_EXPORTER_OTLP_ENDPOINT", "http://localhost:4317");
        StandIns.writeResourceRoot(TestAgents.jenkinsHomeEnv());
        inboundAgents.createAgent(
                j,
                InboundAgentExtension.Options.newBuilder()
                        .name(AGENT)
                        .label("t")
                        .build());
    }

    private WorkflowJob job(JenkinsRule j, String script) throws Exception {
        agentAndStandIns(j);
        WorkflowJob job = j.createProject(WorkflowJob.class, "p");
        job.setDefinition(new CpsFlowDefinition(script, true));
        return job;
    }

    private static WorkflowRun build(JenkinsRule j) {
        WorkflowRun run = j.jenkins.getItemByFullName("p", WorkflowJob.class).getBuildByNumber(1);
        assertThat(run).isNotNull();
        return run;
    }

    /** Starts a build of {@code job}, whose body is {@link #HOLD}, and waits until it is held. */
    private static WorkflowRun hold(JenkinsRule j, WorkflowJob job) throws Exception {
        WorkflowRun run = HeldBuilds.hold(j, job);
        SemaphoreStep.waitForStart(HOLD_ID, run);
        return run;
    }

    /** Lets the body held in {@link #HOLD} end, in whichever session holds it. */
    private static void releaseHold() {
        SemaphoreStep.success(HOLD_ID, null);
    }

    private static Node agent(JenkinsRule j) {
        Node agent = j.jenkins.getNode(AGENT);
        assertThat(agent).isNotNull();
        return agent;
    }

    private static String onAgent(String options, String body) {
        return "node('t') { onMonit" + options + " {\n" + body + "\n} }";
    }

    /** Step options that only tell the stand-ins where to write their markers. */
    private String options() {
        return options(null, null);
    }

    /**
     * Step options for the stand-ins: their marker directory, and optionally a gate file (otelcol waits for it before
     * it is ready) and a fail file (otelcol exits at start if it exists).
     */
    private String options(Path gate, Path fail, String... collectorOptions) {
        List<String> oc = new ArrayList<>(List.of(arg(StandIn.MARKER_DIR_ARG, markerDir)));
        oc.addAll(List.of(collectorOptions));
        if (gate != null) {
            oc.add(arg(StandIn.GATE_FILE_ARG, gate));
        }
        if (fail != null) {
            oc.add(arg(StandIn.FAIL_FILE_ARG, fail));
        }
        return "(neAdditionalOptions: '" + arg(StandIn.MARKER_DIR_ARG, markerDir) + "', ocAdditionalOptions: '"
                + String.join(" ", oc) + "')";
    }

    /** A double-quoted stand-in argument, so that a path with spaces stays one option. */
    private static String arg(String prefix, Path path) {
        return "\"" + prefix + path.toAbsolutePath().toString().replace('\\', '/') + "\"";
    }

    private void assertCollectorHeaderEnvironment(List<Marker> markers) throws IOException {
        Marker collector = markers.stream()
                .filter(m -> m.role() == StandIn.Role.OTELCOL)
                .findFirst()
                .orElseThrow();
        assertThat(collector.observedEnvironment(markerDir).getProperty(HEADER_ENV)).isEqualTo(RESTART_TEST_HEADER);
        assertThat(Files.readString(collector.configCopy()))
                .contains("${env:" + HEADER_ENV + "}")
                .doesNotContain(RESTART_TEST_HEADER);
    }

    private List<Marker> awaitMarkers(int count) {
        Awaitility.await()
                .atMost(Duration.ofSeconds(30))
                .until(() -> StandIns.markers(markerDir).size() >= count);
        return StandIns.markers(markerDir);
    }

    /** Waits for {@code count} stand-ins started after the restart, and returns them. */
    private List<Marker> awaitNewMarkers(int count) {
        Set<Long> old = beforeRestart.stream().map(Marker::pid).collect(Collectors.toSet());
        List<Marker> fresh = new ArrayList<>();
        Awaitility.await().atMost(Duration.ofSeconds(60)).until(() -> {
            fresh.clear();
            StandIns.markers(markerDir).stream()
                    .filter(m -> !old.contains(m.pid()))
                    .forEach(fresh::add);
            return fresh.size() >= count;
        });
        return fresh;
    }

    /** Waits until the build log contains {@code text} at least {@code count} times. */
    private static void awaitOccurrences(WorkflowRun run, String text, int count) throws IOException {
        try {
            Awaitility.await()
                    .atMost(Duration.ofSeconds(60))
                    .until(() -> JenkinsRule.getLog(run).split(Pattern.quote(text), -1).length - 1
                            >= count);
        } catch (ConditionTimeoutException e) {
            throw new AssertionError(
                    "'" + text + "' not logged " + count + " times; build log:\n" + JenkinsRule.getLog(run), e);
        }
    }

    /**
     * While the agent's reconnection is held, the stand-ins from before the restart must still be alive: otherwise the
     * test could not tell whether the plugin cleans them up. Then lets the agent reconnect and the build resume.
     */
    private void assertStillAliveAfterRestart() throws InterruptedException {
        HeldReconnect.awaitHeld();
        assertAlive(beforeRestart);
        HeldReconnect.release();
    }

    /** Aborts {@code run} and waits until it has ended as aborted. */
    private static void abort(JenkinsRule j, WorkflowRun run) throws Exception {
        run.doStop();
        try {
            Awaitility.await().atMost(Duration.ofSeconds(90)).until(() -> !run.isBuilding());
        } catch (ConditionTimeoutException e) {
            throw new AssertionError("Build still running 90s after doStop; build log:\n" + JenkinsRule.getLog(run), e);
        }
        j.assertBuildStatus(Result.ABORTED, run);
    }

    /** Waits until no recorded stand-in has been alive for 10 seconds, so that a late start would be caught. */
    private void awaitNothingAlive() {
        try {
            Awaitility.await()
                    .during(Duration.ofSeconds(10))
                    .atMost(Duration.ofSeconds(45))
                    .until(() -> StandIns.markers(markerDir).stream().noneMatch(m -> alive(m.pid())));
        } catch (ConditionTimeoutException e) {
            throw new AssertionError("stand-ins still running: " + StandIns.markers(markerDir).stream()
                    .filter(m -> alive(m.pid()))
                    .toList(), e);
        }
    }

    /**
     * Holds the agent's reconnection after the restart while armed. The {@code node} step waits for its agent to
     * reconnect before {@code onMonit} resumes, so this keeps the plugin from touching the processes until the test has
     * looked at them. The static state survives the restart because the sessions run in the same JVM.
     */
    @TestExtension
    public static final class HeldReconnect extends ComputerListener {

        private static volatile CountDownLatch held;
        private static volatile CountDownLatch release;
        private static volatile Channel channel;

        static void reset() {
            CountDownLatch r = release;
            if (r != null) {
                r.countDown();
            }
            held = null;
            release = null;
            channel = null;
        }

        /** Arms the hold for the next time the agent connects. */
        static void hold() {
            held = new CountDownLatch(1);
            release = new CountDownLatch(1);
        }

        /** Waits until the agent is connecting and held. */
        static void awaitHeld() throws InterruptedException {
            assertThat(held.await(2, TimeUnit.MINUTES))
                    .as("agent reconnected")
                    .isTrue();
        }

        /** The channel of the held connection, which becomes the agent's channel once released. */
        static Channel channel() {
            return channel;
        }

        static void release() {
            release.countDown();
        }

        @Override
        public void preOnline(Computer c, Channel ch, FilePath root, TaskListener listener)
                throws InterruptedException {
            CountDownLatch h = held;
            CountDownLatch r = release;
            if (h == null || r == null || !AGENT.equals(c.getName())) {
                return;
            }
            channel = ch;
            h.countDown();
            if (!r.await(2, TimeUnit.MINUTES)) {
                listener.getLogger().println("test did not release the held reconnection");
            }
        }
    }
}
