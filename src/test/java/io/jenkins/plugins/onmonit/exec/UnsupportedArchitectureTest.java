package io.jenkins.plugins.onmonit.exec;

import static org.assertj.core.api.Assertions.assertThat;

import hudson.model.TaskListener;
import hudson.util.StreamTaskListener;
import io.jenkins.plugins.onmonit.ONMonitConfig;
import io.jenkins.plugins.onmonit.util.ComputerInfo;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/** The upload and download sources refuse agents they have no binaries for, rather than sending arm64 ones. */
@WithJenkins
class UnsupportedArchitectureTest {

    private static final ComputerInfo PPC64LE = new ComputerInfo("linux", "ppc64le");

    private final ByteArrayOutputStream log = new ByteArrayOutputStream();

    private final TaskListener listener = new StreamTaskListener(log, StandardCharsets.UTF_8);

    private String log() {
        return log.toString(StandardCharsets.UTF_8);
    }

    @Test
    void uploadAndDownloadRefuseUnsupportedArchitecture(JenkinsRule j) {
        ONMonitConfig.get().setDownloadBaseUrl("https://example.com/base-url");

        assertThat(new ExecDownloadedNodeExporterProcessFactory().isSupported(null, listener, PPC64LE))
                .isFalse();
        assertThat(new ExecUploadedNodeExporterProcessFactory().isSupported(null, listener, PPC64LE))
                .isFalse();
        assertThat(new ExecDownloadedOtelContribProcessFactory().isSupported(null, listener, PPC64LE))
                .isFalse();
        assertThat(new ExecUploadedOtelContribProcessFactory().isSupported(null, listener, PPC64LE))
                .isFalse();

        assertThat(log())
                .contains("[on-monit] Not downloading node_exporter: ")
                .contains("[on-monit] Not uploading node_exporter: ")
                .contains("[on-monit] Not downloading otelcol-contrib: ")
                .contains("[on-monit] Not uploading otelcol-contrib: ")
                .contains("the agent's architecture is ppc64le")
                .contains("Put node_exporter on the agent's PATH instead, which works on any architecture.")
                .contains("Put otelcol-contrib on the agent's PATH instead, which works on any architecture.");
    }

    @Test
    void uploadAndDownloadAcceptArm64(JenkinsRule j) {
        ComputerInfo arm64 = new ComputerInfo("linux", "aarch64");
        ONMonitConfig.get().setDownloadBaseUrl("https://example.com/base-url");

        assertThat(new ExecDownloadedNodeExporterProcessFactory().isSupported(null, listener, arm64))
                .isTrue();
        assertThat(new ExecUploadedNodeExporterProcessFactory().isSupported(null, listener, arm64))
                .isTrue();
        assertThat(new ExecDownloadedOtelContribProcessFactory().isSupported(null, listener, arm64))
                .isTrue();
        assertThat(new ExecUploadedOtelContribProcessFactory().isSupported(null, listener, arm64))
                .isTrue();
        assertThat(log()).isEmpty();
    }

    /** Without a download base URL there is nothing to download, whatever the architecture. */
    @Test
    void downloadWithoutBaseUrlSaysNothingAboutTheArchitecture(JenkinsRule j) {
        assertThat(new ExecDownloadedNodeExporterProcessFactory().isSupported(null, listener, PPC64LE))
                .isFalse();
        assertThat(new ExecDownloadedOtelContribProcessFactory().isSupported(null, listener, PPC64LE))
                .isFalse();
        assertThat(log()).isEmpty();
    }
}
