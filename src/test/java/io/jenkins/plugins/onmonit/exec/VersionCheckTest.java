package io.jenkins.plugins.onmonit.exec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import hudson.FilePath;
import hudson.Launcher;
import hudson.model.TaskListener;
import io.jenkins.plugins.onmonit.util.RemoteComputerInfoRetriever;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Runs shell scripts in place of the executables, so not on Windows. */
class VersionCheckTest {

    private static final String TOOL = "tool downloaded from https://example.com/tool";

    @TempDir
    Path tmp;

    private static VersionCheck check() {
        Launcher launcher = new Launcher.LocalLauncher(TaskListener.NULL);
        return new VersionCheck(() -> launcher, TaskListener.NULL, TOOL, "version 1.2.3");
    }

    private FilePath script(String body) throws IOException {
        assumeFalse(RemoteComputerInfoRetriever.isWindows());
        Path file = Files.writeString(tmp.resolve("tool"), "#!/bin/sh\n" + body + "\n");
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwxr-xr-x"));
        return new FilePath(file.toFile());
    }

    @Test
    void acceptsTheRequiredVersion() throws Exception {
        FilePath tool = script("echo 'tool, version 1.2.3 (branch: HEAD)'");
        assertThatCode(() -> check().verify(tool)).doesNotThrowAnyException();
    }

    @Test
    void rejectsAFailingExecutableWithWhatItPrinted() throws Exception {
        FilePath tool = script("echo 'line 1: syntax error' >&2\nexit 2");
        assertThatThrownBy(() -> check().verify(tool))
                .isInstanceOf(IOException.class)
                .hasMessage(
                        TOOL + " does not work: `--version` exited with status 2 and printed: line 1: syntax error");
    }

    @Test
    void rejectsAnotherVersion() throws Exception {
        FilePath tool = script("echo 'tool, version 1.2.4'");
        assertThatThrownBy(() -> check().verify(tool))
                .isInstanceOf(IOException.class)
                .hasMessage(TOOL + " is not version 1.2.3: `--version` printed: tool, version 1.2.4");
    }

    @Test
    void rejectsAFileThatCannotBeRun() throws Exception {
        FilePath tool = script("echo 'tool, version 1.2.3'");
        Files.setPosixFilePermissions(Path.of(tool.getRemote()), PosixFilePermissions.fromString("rw-r--r--"));
        assertThatThrownBy(() -> check().verify(tool))
                .isInstanceOf(IOException.class)
                .hasMessageStartingWith(TOOL + " does not work: `--version` could not be run: ");
    }

    @Test
    void quotesAtMostMaxQuotedCharactersOfTheOutput() {
        assertThat(VersionCheck.printed(" \n")).isEqualTo("printed nothing");
        assertThat(VersionCheck.printed("x".repeat(VersionCheck.MAX_QUOTED + 1) + "\n"))
                .isEqualTo("printed: " + "x".repeat(VersionCheck.MAX_QUOTED) + " [...]");
    }
}
