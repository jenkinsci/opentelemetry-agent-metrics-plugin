package io.jenkins.plugins.onmonit.util;

import static org.assertj.core.api.Assertions.assertThat;

import hudson.model.TaskListener;
import hudson.util.StreamTaskListener;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class ComputerInfoTest {

    private final ByteArrayOutputStream log = new ByteArrayOutputStream();

    private final TaskListener listener = new StreamTaskListener(log, StandardCharsets.UTF_8);

    /** On Windows the amd64 binaries are used on any architecture, as before. */
    @ParameterizedTest
    @CsvSource({
        "linux, amd64",
        "linux, aarch64",
        "darwin, x86_64",
        "darwin, aarch64",
        "win, amd64",
        "win, aarch64",
        "win, x86"
    })
    void hasBinariesForAmd64AndArm64(String os, String arch) {
        assertThat(new ComputerInfo(os, arch).hasBinaries(listener, "uploading", "node_exporter"))
                .isTrue();
        assertThat(log.toString(StandardCharsets.UTF_8)).isEmpty();
    }

    /** These used to get the arm64 binaries, which then failed to start. */
    @ParameterizedTest
    @CsvSource({"linux, ppc64le", "linux, s390x", "linux, i386", "linux, x86", "linux, riscv64"})
    void hasNoBinariesForOtherArchitectures(String os, String arch) {
        assertThat(new ComputerInfo(os, arch).hasBinaries(listener, "downloading", "otelcol-contrib"))
                .isFalse();
        assertThat(log.toString(StandardCharsets.UTF_8))
                .isEqualTo("[on-monit] Not downloading otelcol-contrib: only amd64 and arm64 binaries can be"
                        + " uploaded or downloaded, and the agent's architecture is " + arch
                        + ". Put otelcol-contrib on the agent's PATH instead, which works on any architecture."
                        + System.lineSeparator());
    }
}
