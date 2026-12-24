package io.jenkins.plugins.onmonit;

import static io.jenkins.plugins.onmonit.testing.JenkinsFixtures.globalEnv;
import static org.assertj.core.api.Assertions.assertThat;

import hudson.ExtensionList;
import hudson.FilePath;
import hudson.Launcher;
import hudson.model.Result;
import hudson.model.TaskListener;
import io.jenkins.plugins.onmonit.exec.DelegatedNodeExporterProcessFactory;
import io.jenkins.plugins.onmonit.exec.DelegatedOtelContribProcessFactory;
import io.jenkins.plugins.onmonit.util.ComputerInfo;

import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.awaitility.Awaitility;
import org.awaitility.core.ConditionTimeoutException;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.JenkinsSessionExtension;

/**
 * Stopping the processes once the body of {@code onMonit} has ended (#149). The processes are in-JVM fakes whose
 * node_exporter can be made to wait in {@code stop()}, as a kill does over a slow agent channel or for a process that
 * is slow to exit, so that the tests can tell where and when that cleanup runs.
 */
class ONMonitoringStepBodyEndTest {

    @RegisterExtension
    private final JenkinsSessionExtension sessions = new JenkinsSessionExtension();

    @BeforeEach
    void setUp() {
        HeldStop.reset();
    }

    @AfterEach
    void tearDown() {
        HeldStop.reset();
    }

    /**
     * While the cleanup at the end of one {@code parallel} branch's body waits, another branch carries on: like
     * starting the processes (#126), stopping them must not hold the CPS VM thread, which runs every branch.
     */
    @Test
    void parallelBranchRunsWhileBodyEndCleanupWaits() throws Throwable {
        sessions.then(j -> {
            WorkflowJob job = job(j, "node {\n"
                    + "parallel a: { onMonit { echo 'a-body' }; echo 'a-after' },\n"
                    + "b: { waitUntil(initialRecurrencePeriod: 200) { fileExists 'go' }; echo 'b-ran' }\n"
                    + "}");
            HeldStop.hold();
            WorkflowRun run = job.scheduleBuild2(0).waitForStart();
            try {
                HeldStop.awaitEntered();
                j.jenkins.getWorkspaceFor(job).child("go").write("x", "UTF-8");
                try {
                    Awaitility.await()
                            .atMost(Duration.ofSeconds(30))
                            .until(() -> JenkinsRule.getLog(run).contains("b-ran"));
                } catch (ConditionTimeoutException e) {
                    throw new AssertionError(
                            "Branch b did not carry on while branch a's cleanup waited; build log:\n"
                                    + JenkinsRule.getLog(run),
                            e);
                }
                assertThat(JenkinsRule.getLog(run)).doesNotContain("a-after");
            } finally {
                HeldStop.release();
            }
            j.assertBuildStatusSuccess(j.waitForCompletion(run));
            j.assertLogContains("a-after", run);
        });
    }

    /**
     * A safe restart waits while the processes are being stopped after the body has ended: if it went ahead, the step
     * would complete after the restart without the body's result, which is not saved, and without deleting the
     * processes' temporary files.
     */
    @Test
    void bodyEndCleanupBlocksRestart() throws Throwable {
        sessions.then(j -> {
            WorkflowJob job = job(j, "node {\nonMonit { echo 'inside' }\necho 'after-onMonit'\n}");
            HeldStop.hold();
            WorkflowRun run = job.scheduleBuild2(0).waitForStart();
            try {
                HeldStop.awaitEntered();
                assertThat(run.getExecution().blocksRestart())
                        .as("build blocks a safe restart during the body-end cleanup")
                        .isTrue();
                assertThat(run.getExecution().getCurrentExecutions(true).get())
                        .filteredOn(ONMonitoringStepExecution.class::isInstance)
                        .singleElement()
                        .extracting(e -> e.getStatus())
                        .asString()
                        .contains("stopping");
            } finally {
                HeldStop.release();
            }
            j.assertBuildStatusSuccess(j.waitForCompletion(run));
        });
    }

    /**
     * A process-kill failure while the agent is still connected must fail the step,
     * rather than being treated as an agent disconnection.
     */
    @Test
    void killFailureWhileAgentConnectedFailsBuild() throws Throwable {
        sessions.then(j -> {
            WorkflowJob job = job(j, "node {\n"
                    + "onMonit { echo 'inside' }\n"
                    + "echo 'after-onMonit'\n"
                    + "}");

            HeldStop.failOnStop();

            WorkflowRun run = job.scheduleBuild2(0).waitForStart();

            j.assertBuildStatus(Result.FAILURE, j.waitForCompletion(run));

            String log = JenkinsRule.getLog(run);
            assertThat(log)
                    .contains("kill failed")
                    .doesNotContain("after-onMonit")
                    .doesNotContain("[on-monit] WARNING: Agent");
        });
    }

    /**
     * The controller goes down while the processes are being stopped after the body has ended: once it is back, the
     * cleanup is finished and the step completes, rather than the processes being restarted for a body that has
     * already ended and the step waiting for it forever.
     */
    @Test
    void restartDuringBodyEndCleanupCompletesStep() throws Throwable {
        sessions.then(j -> {
            WorkflowJob job = job(j, "node {\nonMonit { echo 'inside' }\necho 'after-onMonit'\n}");
            HeldStop.hold();
            job.scheduleBuild2(0).waitForStart();
            HeldStop.awaitEntered();
        });
        sessions.then(j -> {
            try {
                WorkflowRun run = j.jenkins.getItemByFullName("p", WorkflowJob.class).getBuildByNumber(1);
                try {
                    Awaitility.await().atMost(Duration.ofSeconds(60)).until(() -> !run.isBuilding());
                } catch (ConditionTimeoutException e) {
                    throw new AssertionError("Build still running after the restart; build log:\n"
                            + JenkinsRule.getLog(run), e);
                }
                j.assertBuildStatusSuccess(run);
                j.assertLogContains("after-onMonit", run);
                String log = JenkinsRule.getLog(run);
                assertThat(log.split(Pattern.quote(Messages.ONMonitoringStep_Started()), -1))
                        .as("processes started once, not restarted after the body had ended")
                        .hasSize(2);
            } finally {
                HeldStop.release();
            }
        });
    }

    /**
     * The build is aborted while the processes are being stopped after the body has ended: the abort neither waits for
     * the cleanup, which would hold the CPS VM thread and so every branch, nor is dropped, so the step fails and what
     * follows it does not run. The cleanup carries on by itself.
     */
    @Test
    void abortDuringBodyEndCleanupDoesNotWaitForIt() throws Throwable {
        sessions.then(j -> {
            WorkflowJob job = job(j, "node {\nonMonit { echo 'inside' }\necho 'after-onMonit'\n}");
            HeldStop.hold();
            WorkflowRun run = job.scheduleBuild2(0).waitForStart();
            try {
                HeldStop.awaitEntered();
                run.doStop();
                try {
                    Awaitility.await().atMost(Duration.ofSeconds(30)).until(() -> !run.isBuilding());
                } catch (ConditionTimeoutException e) {
                    throw new AssertionError(
                            "The abort waited for the cleanup; build log:\n" + JenkinsRule.getLog(run), e);
                }
                j.assertBuildStatus(Result.ABORTED, run);
                j.assertLogNotContains("after-onMonit", run);
            } finally {
                HeldStop.release();
            }
        });
    }

    /**
     * A body's last value need not be serialisable: the step passes it on, but does not save it with the program while
     * the processes are stopped, as a {@link java.util.regex.Matcher} could not be saved.
     */
    @Test
    void bodyWithNonSerializableResult() throws Throwable {
        sessions.then(j -> {
            WorkflowJob job = job(j, "node {\nonMonit(launchCollector: false) { 'abc' =~ /b/ }\necho 'after'\n}", false);
            WorkflowRun run = j.buildAndAssertSuccess(job);
            j.assertLogContains("after", run);
        });
    }

    private static WorkflowJob job(JenkinsRule j, String script) throws Exception {
        return job(j, script, true);
    }

    private static WorkflowJob job(JenkinsRule j, String script, boolean sandbox) throws Exception {
        globalEnv(j, "OTEL_EXPORTER_OTLP_ENDPOINT", "http://localhost:4317");
        onlyFactory(
                RemoteNodeExporterProcessFactory.class,
                DelegatedNodeExporterProcessFactory.class,
                new FakeNodeExporterFactory());
        onlyFactory(
                RemoteOtelContribProcessFactory.class,
                DelegatedOtelContribProcessFactory.class,
                new FakeOtelContribFactory());
        WorkflowJob job = j.createProject(WorkflowJob.class, "p");
        job.setDefinition(new CpsFlowDefinition(script, sandbox));
        return job;
    }

    /**
     * Makes {@code fake} the only factory of its type. {@code ExtensionList.add(int, T)} ignores the index, so the real
     * factory is removed instead of relying on the order. JenkinsRule starts a fresh Jenkins for each test, so nothing
     * needs restoring.
     */
    private static <T> void onlyFactory(Class<T> type, Class<? extends T> real, T fake) {
        ExtensionList<T> factories = ExtensionList.lookup(type);
        factories.remove(factories.get(real));
        factories.add(fake);
        assertThat(factories).as("the fake must be the only " + type.getSimpleName()).containsExactly(fake);
    }

    /** Makes the fake node_exporter's {@code stop()} wait or fail when explicitly armed. */
    static final class HeldStop {

        private static volatile CountDownLatch entered;
        private static volatile CountDownLatch release;
        private static volatile boolean failOnStop;

        private HeldStop() {}

        static void reset() {
            CountDownLatch r = release;
            if (r != null) {
                r.countDown();
            }
            entered = null;
            release = null;
            failOnStop = false;
        }

        static void hold() {
            entered = new CountDownLatch(1);
            release = new CountDownLatch(1);
        }

        static void failOnStop() {
            failOnStop = true;
        }

        static void awaitEntered() throws InterruptedException {
            assertThat(entered.await(2, TimeUnit.MINUTES))
                    .as("node_exporter stop() entered")
                    .isTrue();
        }

        static void release() {
            release.countDown();
        }

        static void pass() throws InterruptedException, IOException {
            CountDownLatch e = entered;
            CountDownLatch r = release;
            if (e != null && r != null) {
                e.countDown();
                r.await(2, TimeUnit.MINUTES);
            }

            if (failOnStop) {
                throw new IOException("kill failed");
            }
        }
    }

    private static final class FakeNodeExporterFactory extends RemoteNodeExporterProcessFactory {

        @Override
        public String getDisplayName() {
            return "fake node_exporter";
        }

        @Override
        public boolean isSupported(Launcher launcher, TaskListener listener, ComputerInfo info) {
            return true;
        }

        @Override
        public RemoteNodeExporterProcess create(
                LauncherProvider launcherProvider,
                TaskListener listener,
                ComputerInfo info,
                FilePath temp,
                String envCookie,
                String additionalOptions,
                boolean debug) {
            return new RemoteNodeExporterProcess() {
                @Override
                public void start(TaskListener listener, int port) {}

                @Override
                public void stop(TaskListener listener) throws IOException, InterruptedException {
                    HeldStop.pass();
                }
            };
        }
    }

    private static final class FakeOtelContribFactory extends RemoteOtelContribProcessFactory {

        @Override
        public String getDisplayName() {
            return "fake otelcol-contrib";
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
                boolean debug) {
            return new RemoteOtelContribProcess() {
                @Override
                public void start(TaskListener listener, String config) {}

                @Override
                public void stop(TaskListener listener) {}
            };
        }
    }
}
