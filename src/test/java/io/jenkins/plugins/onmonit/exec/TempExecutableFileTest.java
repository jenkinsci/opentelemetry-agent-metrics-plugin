package io.jenkins.plugins.onmonit.exec;

import static org.assertj.core.api.Assertions.assertThat;

import hudson.FilePath;
import hudson.Launcher;
import hudson.model.TaskListener;
import io.jenkins.plugins.onmonit.util.ComputerInfo;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The per-build copies of the binaries, used when the binary cache is off or unusable, end in {@code .exe} on Windows,
 * like the cached copies written by {@code BinaryCache}.
 */
class TempExecutableFileTest {

    private static final ComputerInfo WINDOWS = new ComputerInfo("win", "amd64");

    private static final ComputerInfo LINUX = new ComputerInfo("linux", "amd64");

    @TempDir
    private Path tmp;

    private ExecRemoteNodeExporterProcess nodeExporter(ComputerInfo info) throws Exception {
        return new ExecRemoteNodeExporterProcess(
                () -> new Launcher.LocalLauncher(TaskListener.NULL),
                TaskListener.NULL,
                info,
                new FilePath(tmp.toFile()),
                "cookie",
                "",
                false);
    }

    private ExecRemoteOtelContribProcess otelContrib(ComputerInfo info) throws Exception {
        return new ExecRemoteOtelContribProcess(
                () -> new Launcher.LocalLauncher(TaskListener.NULL),
                TaskListener.NULL,
                info,
                new FilePath(tmp.toFile()),
                "cookie",
                "",
                false);
    }

    @Test
    void windowsCopiesHaveTheExeExtension() throws Exception {
        assertThat(nodeExporter(WINDOWS).createTempExecutableFile().getName())
                .startsWith("windows_exporter")
                .endsWith(".exe");
        assertThat(otelContrib(WINDOWS).createTempExecutableFile().getName())
                .startsWith("otelcol-contrib")
                .endsWith(".exe");
    }

    @Test
    void linuxCopiesHaveNoExtension() throws Exception {
        assertThat(nodeExporter(LINUX).createTempExecutableFile().getName())
                .startsWith("node_exporter")
                .doesNotContain(".");
        assertThat(otelContrib(LINUX).createTempExecutableFile().getName())
                .startsWith("otelcol-contrib")
                .doesNotContain(".");
    }
}
