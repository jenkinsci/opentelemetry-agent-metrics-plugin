package io.jenkins.plugins.onmonit.exec;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class StartupOutputTest {

    private static void write(StartupOutput out, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        out.write(bytes, 0, bytes.length);
    }

    @Test
    void keepsTheOutputBeforeTheReadyLine() {
        StartupOutput out = new StartupOutput("ready");
        write(out, "starting\n");
        assertThat(out.isReady()).isFalse();
        write(out, "ready\n");
        assertThat(out.isReady()).isTrue();
        assertThat(out).hasToString("starting\nready\n");
    }

    @Test
    void keepsNothingAfterTheReadyLine() {
        StartupOutput out = new StartupOutput("ready");
        write(out, "ready\n");
        int size = out.size();
        for (int i = 0; i < 1000; i++) {
            write(out, "x".repeat(1000));
            out.write('y');
        }
        assertThat(out.size()).isEqualTo(size);
    }

    @Test
    void findsTheReadyLineSplitOverWrites() {
        StartupOutput out = new StartupOutput("Everything is ready.");
        write(out, "log Every");
        write(out, "thing is re");
        assertThat(out.isReady()).isFalse();
        write(out, "ady.\n");
        assertThat(out.isReady()).isTrue();
    }

    @Test
    void findsTheReadyLineWrittenByteByByte() {
        StartupOutput out = new StartupOutput("ready");
        for (byte b : "a ready".getBytes(StandardCharsets.UTF_8)) {
            out.write(b);
        }
        assertThat(out.isReady()).isTrue();
    }
}
