package io.jenkins.plugins.onmonit;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** Which way {@link ONMonitoringStepExecution#onResume()} goes after a controller restart. */
class ONMonitoringStepExecutionResumeTest {

    /**
     * Saved before the body launched: still starting, whether or not the start-up's worker thread had got as far as
     * {@code blocksRestart()}. With {@code blocksRestart()} {@code false}, as when the controller went down right after
     * the start-up was queued, the restart path would wait for a body that never runs.
     */
    @Test
    void bodyNotStartedIsStillStarting() {
        assertThat(ONMonitoringStepExecution.stillStarting(true, false, true)).isTrue();
        assertThat(ONMonitoringStepExecution.stillStarting(true, false, false)).isTrue();
    }

    /** Saved with the body running: restart the processes, even while an earlier resume was restarting them. */
    @Test
    void bodyStartedIsNotStillStarting() {
        assertThat(ONMonitoringStepExecution.stillStarting(true, true, true)).isFalse();
        assertThat(ONMonitoringStepExecution.stillStarting(true, true, false)).isFalse();
    }

    /**
     * Saved by a version that did not record the body's start (both flags deserialize as {@code false}): as before,
     * only {@code blocksRestart()} decides.
     */
    @Test
    void olderExecutionFollowsBlocksRestart() {
        assertThat(ONMonitoringStepExecution.stillStarting(false, false, true)).isTrue();
        assertThat(ONMonitoringStepExecution.stillStarting(false, false, false)).isFalse();
    }
}
