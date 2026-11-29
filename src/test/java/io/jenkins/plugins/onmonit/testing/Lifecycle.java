package io.jenkins.plugins.onmonit.testing;

import static org.assertj.core.api.Assertions.assertThat;

import hudson.model.Slave;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.stream.Collectors;
import org.awaitility.Awaitility;

/** Liveness checks for the processes the plugin starts. */
public final class Lifecycle {

    private Lifecycle() {}

    /**
     * Whether process {@code pid} is running. A zombie, which has exited but was not reaped by its parent, is not,
     * although {@link ProcessHandle#isAlive()} says it is. Stand-ins become zombies on an agent whose JVM re-execs
     * itself when it reconnects (as {@code UnixSlaveRestarter} does), as the new JVM does not reap the children of the
     * old one.
     */
    public static boolean alive(long pid) {
        return ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false) && !zombie(pid);
    }

    /** Whether {@code /proc/<pid>/status} says the process is a zombie; {@code false} without {@code /proc}. */
    private static boolean zombie(long pid) {
        try {
            return Files.readAllLines(Path.of("/proc", Long.toString(pid), "status")).stream()
                    .filter(line -> line.startsWith("State:"))
                    .anyMatch(line -> line.substring("State:".length()).trim().startsWith("Z"));
        } catch (IOException | UncheckedIOException e) {
            // no /proc, or the process is gone
            return false;
        }
    }

    /** Asserts that each stand-in and its launcher (if any) is alive. */
    public static void assertAlive(List<Marker> markers) {
        for (Marker m : markers) {
            assertThat(alive(m.pid()))
                    .as("pid %d of %s alive", m.pid(), m.role())
                    .isTrue();
            if (m.parentPid() > 0) {
                assertThat(alive(m.parentPid()))
                        .as("parent pid %d of %s alive", m.parentPid(), m.role())
                        .isTrue();
            }
        }
    }

    /** Waits up to {@code timeout} until each stand-in and its launcher (if any) has exited. */
    public static void awaitDead(List<Marker> markers, Duration timeout) {
        Awaitility.await().atMost(timeout).untilAsserted(() -> {
            for (Marker m : markers) {
                assertThat(alive(m.pid()))
                        .as("pid %d of %s alive", m.pid(), m.role())
                        .isFalse();
                if (m.parentPid() > 0) {
                    assertThat(alive(m.parentPid()))
                            .as("parent pid %d of %s alive", m.parentPid(), m.role())
                            .isFalse();
                }
            }
        });
    }

    /** Waits up to 15 seconds until no process started from {@code agent}'s file system is left running. */
    public static void assertNoProcessesUnder(Slave agent) {
        String root = Path.of(agent.getRemoteFS()).toAbsolutePath().toString();
        Awaitility.await()
                .atMost(Duration.ofSeconds(15))
                .untilAsserted(() -> assertThat(processesUnder(root))
                        .as("otelcol/exporter processes left running under " + root)
                        .isEmpty());
    }

    /** Commands of the live processes whose executable lies under {@code root}. */
    public static List<String> processesUnder(String root) {
        return ProcessHandle.allProcesses()
                .filter(ProcessHandle::isAlive)
                .map(p -> p.info().command().orElse(""))
                .filter(c -> c.startsWith(root))
                .collect(Collectors.toList());
    }
}
