package io.jenkins.plugins.onmonit.exec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import hudson.FilePath;
import hudson.Launcher;
import hudson.model.TaskListener;
import hudson.util.StreamTaskListener;
import io.jenkins.plugins.onmonit.util.BinaryCache;
import io.jenkins.plugins.onmonit.util.RemoteComputerInfoRetriever;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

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

    /** An abort while {@code --version} is launching on an agent, see {@link ExecRemoteProcessFactoryTest.Interrupt}. */
    @ParameterizedTest
    @EnumSource(
            value = ExecRemoteProcessFactoryTest.Interrupt.class,
            names = {"LAUNCH", "STREAMS"})
    void passesOnAnInterruptWhileLaunching(ExecRemoteProcessFactoryTest.Interrupt interrupt) {
        Launcher launcher = interrupt.launcher(TaskListener.NULL);
        VersionCheck check = new VersionCheck(() -> launcher, TaskListener.NULL, TOOL, "version 1.2.3");
        FilePath tool = new FilePath(tmp.resolve("tool").toFile());

        assertThatThrownBy(() -> check.verify(tool)).isInstanceOf(InterruptedException.class);
    }

    @ParameterizedTest
    @EnumSource(
            value = ExecRemoteProcessFactoryTest.Interrupt.class,
            names = {"LAUNCH", "STREAMS"})
    void cachedFileIsKeptOnAnInterruptWhileItsCheckLaunches(ExecRemoteProcessFactoryTest.Interrupt interrupt)
            throws Exception {
        Path cached = Files.writeString(tmp.resolve("tool"), "cached");
        ByteArrayOutputStream log = new ByteArrayOutputStream();
        TaskListener listener = new StreamTaskListener(log, StandardCharsets.UTF_8);
        Launcher launcher = interrupt.launcher(listener);
        VersionCheck check = new VersionCheck(() -> launcher, listener, TOOL, "version 1.2.3");
        AtomicBoolean transferred = new AtomicBoolean();

        assertThatThrownBy(() -> BinaryCache.populate(
                        new FilePath(tmp.toFile()), "tool", target -> transferred.set(true), check, listener))
                .isInstanceOf(InterruptedException.class);
        assertThat(transferred).as("transferred again").isFalse();
        assertThat(cached).hasContent("cached");
        assertThat(log.toString(StandardCharsets.UTF_8)).doesNotContain("Replacing");
    }

    @Test
    void quotesAtMostMaxQuotedCharactersOfTheOutput() {
        assertThat(VersionCheck.printed(" \n")).isEqualTo("printed nothing");
        assertThat(VersionCheck.printed("x".repeat(VersionCheck.MAX_QUOTED + 1) + "\n"))
                .isEqualTo("printed: " + "x".repeat(VersionCheck.MAX_QUOTED) + " [...]");
    }
}
