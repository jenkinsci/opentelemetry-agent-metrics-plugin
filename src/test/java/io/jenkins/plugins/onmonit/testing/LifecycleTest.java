package io.jenkins.plugins.onmonit.testing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;

class LifecycleTest {

    /**
     * A process that has exited but was not reaped by its parent is dead, although {@link ProcessHandle#isAlive()}
     * still says it is alive. That happens to the stand-ins on an agent whose JVM re-execs itself.
     */
    @Test
    void zombieIsNotAlive() throws Exception {
        assumeTrue(Files.isDirectory(Path.of("/proc/self")), "needs /proc");
        // sh starts a child that exits at once, then becomes sleep, which never reaps it
        Process parent = new ProcessBuilder("sh", "-c", "true & echo $!; exec sleep 60").start();
        try {
            long pid;
            try (BufferedReader out = new BufferedReader(
                    new InputStreamReader(parent.getInputStream(), StandardCharsets.UTF_8))) {
                pid = Long.parseLong(out.readLine().trim());
                Awaitility.await()
                        .atMost(Duration.ofSeconds(10))
                        .until(() -> Files.readString(Path.of("/proc/" + pid + "/status")).contains("\nState:\tZ"));
                assertThat(ProcessHandle.of(pid).map(ProcessHandle::isAlive)).contains(true);
                assertThat(Lifecycle.alive(pid)).isFalse();
                assertThat(Lifecycle.alive(parent.pid())).isTrue();
            }
        } finally {
            parent.destroyForcibly();
        }
    }
}
