package io.jenkins.plugins.onmonit.util;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import hudson.FilePath;
import hudson.model.TaskListener;
import hudson.util.StreamTaskListener;
import io.jenkins.plugins.onmonit.ResourceUtil;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BinaryCacheTest {

    private static final BinaryCache.Check ACCEPT = file -> {};

    private static final BinaryCache.Check REJECT_ALL =
            file -> doesNotWork(Files.readString(Path.of(file.getRemote())));

    /** Accepts only files that contain {@code binary}. */
    private static final BinaryCache.Check ACCEPT_BINARY = file -> {
        String content = Files.readString(Path.of(file.getRemote()));
        if (!content.equals("binary")) {
            doesNotWork(content);
        }
    };

    @TempDir
    Path tmp;

    private static void doesNotWork(String content) throws IOException {
        throw new IOException("does not work: " + content);
    }

    private static BinaryCache.Writer content(String content) {
        return target -> target.write(content, StandardCharsets.UTF_8.name());
    }

    private static List<String> names(Path dir) throws IOException {
        try (Stream<Path> files = Files.list(dir)) {
            return files.map(f -> f.getFileName().toString()).sorted().toList();
        }
    }

    @Test
    void concurrentPopulatesBothSucceedWithOneFinalFile() throws Exception {
        FilePath keyDir = new FilePath(tmp.resolve("key").toFile());
        byte[] content = "binary".getBytes(StandardCharsets.UTF_8);
        CyclicBarrier bothWriting = new CyclicBarrier(2);
        BinaryCache.Writer writer = target -> {
            try (OutputStream out = target.write()) {
                out.write(content);
            }
            try {
                // both temp files are complete before either is moved into place
                bothWriting.await(10, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new IOException(e);
            }
        };
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<BinaryCache.Result> a =
                    pool.submit(() -> BinaryCache.populate(keyDir, "tool", writer, ACCEPT, TaskListener.NULL));
            Future<BinaryCache.Result> b =
                    pool.submit(() -> BinaryCache.populate(keyDir, "tool", writer, ACCEPT, TaskListener.NULL));
            FilePath fa = a.get(30, TimeUnit.SECONDS).file();
            FilePath fb = b.get(30, TimeUnit.SECONDS).file();
            assertThat(fa.getRemote()).isEqualTo(fb.getRemote());
        } finally {
            pool.shutdownNow();
        }
        Path dir = tmp.resolve("key");
        assertThat(names(dir)).containsExactly("tool");
        assertThat(dir.resolve("tool")).hasBinaryContent(content);
    }

    @Test
    void existingFileIsAHit() throws Exception {
        Path dir = Files.createDirectories(tmp.resolve("key"));
        Path tool = Files.writeString(dir.resolve("tool"), "old");
        FileTime mtime = FileTime.from(Instant.parse("2020-01-01T00:00:00Z"));
        Files.setLastModifiedTime(tool, mtime);
        List<String> checked = new ArrayList<>();
        BinaryCache.Result result = BinaryCache.populate(
                new FilePath(dir.toFile()),
                "tool",
                target -> {
                    throw new AssertionError("must not write on a cache hit");
                },
                file -> checked.add(file.getRemote()),
                TaskListener.NULL);
        assertThat(result.hit()).isTrue();
        assertThat(checked).as("the cached file is checked").containsExactly(tool.toString());
        assertThat(tool).hasContent("old");
        assertThat(Files.getLastModifiedTime(tool)).isEqualTo(mtime);
    }

    @Test
    void failedWriteLeavesNothingBehind() throws Exception {
        FilePath keyDir = new FilePath(tmp.resolve("key").toFile());
        assertThatThrownBy(() -> BinaryCache.populate(
                        keyDir,
                        "tool",
                        target -> {
                            try (OutputStream out = target.write()) {
                                out.write(1);
                            }
                            throw new IOException("download failed");
                        },
                        ACCEPT,
                        TaskListener.NULL))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("download failed");
        assertThat(names(tmp.resolve("key"))).isEmpty();
    }

    @Test
    void fileThatFailsTheCheckIsNotCached() throws Exception {
        FilePath keyDir = new FilePath(tmp.resolve("key").toFile());
        assertThatThrownBy(() -> BinaryCache.populate(keyDir, "tool", content("<html>"), REJECT_ALL, TaskListener.NULL))
                .isInstanceOf(IOException.class)
                .hasMessage("does not work: <html>");
        assertThat(names(tmp.resolve("key"))).as("neither the file nor its temporary file").isEmpty();
    }

    /**
     * Windows only runs files named {@code .exe}, so the checked file keeps that extension. And it cannot run a file
     * whose path is 260 characters or longer, which a temporary directory under the key directory made the checked
     * path on ci.jenkins.io: so the checked file is directly in the key directory, with a name no longer than the
     * final one.
     */
    @Test
    void exeIsCheckedAsAnExeNextToItsFinalPlaceBeforeItIsInPlace() throws Exception {
        String filename = "windows_exporter-0.32.2-amd64.exe";
        Path dir = tmp.resolve("key");
        Path checked = populateRecordingChecked(dir, filename);
        assertThat(checked.getFileName().toString()).endsWith(".tmp.exe");
        assertThat(checked.getParent()).as("directly in the key directory").isEqualTo(dir);
        assertThat(checked.toString().length())
                .as("length of the checked path %s", checked)
                .isLessThanOrEqualTo(dir.resolve(filename).toString().length());
        assertThat(names(dir)).containsExactly(filename);
        assertThat(dir.resolve(filename)).hasContent("binary");
    }

    @Test
    void fileWithoutExeExtensionIsCheckedWithoutOne() throws Exception {
        Path dir = tmp.resolve("key");
        Path checked = populateRecordingChecked(dir, "node_exporter-1.13.1.linux-amd64");
        assertThat(checked.getFileName().toString()).startsWith("new").endsWith(".tmp");
        assertThat(checked.getParent()).as("directly in the key directory").isEqualTo(dir);
        assertThat(names(dir)).containsExactly("node_exporter-1.13.1.linux-amd64");
    }

    /** Populates {@code dir/filename} with a file that is checked before it is in place; returns the checked path. */
    private static Path populateRecordingChecked(Path dir, String filename) throws Exception {
        List<Path> checked = new ArrayList<>();
        BinaryCache.Result result = BinaryCache.populate(new FilePath(dir.toFile()), filename, content("binary"), file -> {
            Path path = Path.of(file.getRemote());
            checked.add(path);
            assertThat(path).hasContent("binary");
            assertThat(dir.resolve(filename)).as("not in place yet").doesNotExist();
        }, TaskListener.NULL);
        assertThat(result.hit()).isFalse();
        assertThat(checked).hasSize(1);
        return checked.get(0);
    }

    @Test
    void cachedFileThatFailsTheCheckIsReplaced() throws Exception {
        Path dir = Files.createDirectories(tmp.resolve("key"));
        Path tool = Files.writeString(dir.resolve("tool"), "<html>");
        ByteArrayOutputStream log = new ByteArrayOutputStream();
        BinaryCache.Result result = BinaryCache.populate(
                new FilePath(dir.toFile()),
                "tool",
                content("binary"),
                ACCEPT_BINARY,
                new StreamTaskListener(log, StandardCharsets.UTF_8));
        assertThat(result.hit()).isFalse();
        assertThat(tool).hasContent("binary");
        assertThat(names(dir)).containsExactly("tool");
        assertThat(log.toString(StandardCharsets.UTF_8))
                .isEqualTo("[on-monit] Replacing " + tool + ": does not work: <html>" + System.lineSeparator());
    }

    @Test
    void cachedFileIsKeptIfItsReplacementFailsTheCheckToo() throws Exception {
        Path dir = Files.createDirectories(tmp.resolve("key"));
        Path tool = Files.writeString(dir.resolve("tool"), "<html>");
        assertThatThrownBy(() -> BinaryCache.populate(
                        new FilePath(dir.toFile()),
                        "tool",
                        content("<html> again"),
                        ACCEPT_BINARY,
                        TaskListener.NULL))
                .isInstanceOf(IOException.class)
                .hasMessage("does not work: <html> again");
        assertThat(tool).hasContent("<html>");
        assertThat(names(dir)).containsExactly("tool");
    }

    @Test
    void checksumCheckRejectsDifferentBytesBeforeCaching() throws Exception {
        FilePath dir = new FilePath(tmp.resolve("key").toFile());
        var check = BinaryCache.matchingSha256(
                "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", "fixture");
        assertThatThrownBy(() -> BinaryCache.populate(dir, "fixture", content("abd"), check, TaskListener.NULL))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("SHA-256 mismatch for fixture");
        assertThat(names(tmp.resolve("key"))).isEmpty();

        assertThat(BinaryCache.populate(dir, "fixture", content("abc"), check, TaskListener.NULL).hit())
                .isFalse();
        assertThat(BinaryCache.populate(dir, "fixture", f -> {
                    throw new AssertionError("must not transfer on a valid hit");
                }, check, TaskListener.NULL).hit())
                .isTrue();
    }

    @Test
    void rejectedDestinationIsNotReturnedWhenTheMoveCannotReplaceIt() throws Exception {
        Path dir = Files.createDirectories(tmp.resolve("key"));
        Path destination = Files.createDirectory(dir.resolve("fixture"));
        Files.writeString(destination.resolve("keep"), "existing directory");
        var checksum = BinaryCache.matchingSha256(
                "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", "fixture");
        BinaryCache.Check check = file -> {
            if (file.isDirectory()) {
                throw new IOException("not a regular file");
            }
            checksum.verify(file);
        };

        assertThatThrownBy(() -> BinaryCache.populate(
                        new FilePath(dir.toFile()), "fixture", content("abc"), check, TaskListener.NULL))
                .isInstanceOf(IOException.class)
                .hasMessage("not a regular file");
        assertThat(names(dir)).containsExactly("fixture");
        assertThat(destination.resolve("keep")).hasContent("existing directory");
    }

    @Test
    void badDigestDoesNotReachLauncher() throws Exception {
        FilePath key = new FilePath(tmp.resolve("key").toFile());
        var checksum = BinaryCache.matchingSha256(BinaryCache.sha256Hex("trusted"), "fixture");
        var check = checksum.then(file -> {
            throw new AssertionError("bytes that did not pass the checksum must not reach the launcher");
        });
        assertThatThrownBy(() -> BinaryCache.populate(key, "fixture", content("different"), check, TaskListener.NULL))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("SHA-256 mismatch");
        assertThat(names(tmp.resolve("key"))).isEmpty();
    }

    @Test
    void perBuildCopyWithoutCacheRejectsAndDeletesBadBytes() throws Exception {
        String previous = System.setProperty(BinaryCache.ENABLED_PROPERTY, "false");
        try {
            FilePath fallback = new FilePath(tmp.resolve("per-build").toFile());
            var checksum = BinaryCache.matchingSha256(BinaryCache.sha256Hex("trusted"), "fixture");
            assertThatThrownBy(() -> BinaryCache.obtain(new FilePath(tmp.toFile()), TaskListener.NULL,
                    "fixture", "key", "fixture", () -> fallback, content("short"), checksum, ACCEPT))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("SHA-256 mismatch");
            assertThat(tmp.resolve("per-build")).doesNotExist();
        } finally {
            if (previous == null) {
                System.clearProperty(BinaryCache.ENABLED_PROPERTY);
            } else {
                System.setProperty(BinaryCache.ENABLED_PROPERTY, previous);
            }
        }
    }

    @Test
    void checksumOptOutIsSeparateFromLauncherCheck() throws Exception {
        String previous = System.setProperty(ReleaseChecks.ENABLED_PROPERTY, "false");
        try {
            FilePath key = new FilePath(tmp.resolve("key").toFile());
            var check = ReleaseChecks.forExecutable("custom", "test source").then(REJECT_ALL);
            assertThatThrownBy(() -> BinaryCache.populate(key, "custom", content("custom"), check, TaskListener.NULL))
                    .isInstanceOf(IOException.class)
                    .hasMessage("does not work: custom");
            assertThat(names(tmp.resolve("key"))).isEmpty();
        } finally {
            if (previous == null) {
                System.clearProperty(ReleaseChecks.ENABLED_PROPERTY);
            } else {
                System.setProperty(ReleaseChecks.ENABLED_PROPERTY, previous);
            }
        }
    }

    @Test
    void downloadMismatchSourceOmitsCredentialsAndQuery() {
        assertThat(ReleaseChecks.downloadSource("https://user:pass@example.test:8443/mirror/tool?token=secret#fragment"))
                .isEqualTo("downloaded from https://example.test:8443/mirror/tool");
    }

    @Test
    void allSupportedExecutableNamesHavePins() throws Exception {
        for (String os : List.of("linux", "darwin", "win")) {
            for (boolean amd64 : List.of(true, false)) {
                assertThat(ReleaseChecks.forExecutable(ResourceUtil.getNodeExporterFilename(os, amd64)))
                        .isNotNull();
                assertThat(ReleaseChecks.forExecutable(ResourceUtil.getOtelFilename(os, amd64)))
                        .isNotNull();
            }
        }
        assertThatThrownBy(() -> ReleaseChecks.forExecutable("unknown"))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("No pinned SHA-256");
    }

    @Test
    void uploadKeyIsContentHashAndChangesWhenFileReplaced() throws Exception {
        Path file = Files.writeString(tmp.resolve("tool"), "v1");
        String k1 = BinaryCache.uploadKey(file);
        assertThat(k1).isEqualTo(BinaryCache.sha256Hex("v1"));
        assertThat(BinaryCache.uploadKey(file)).isEqualTo(k1);
        Files.writeString(file, "v2-longer");
        assertThat(BinaryCache.uploadKey(file)).isEqualTo(BinaryCache.sha256Hex("v2-longer"));
    }

    @Test
    void sha256HexIsLowercaseHex() {
        assertThat(BinaryCache.sha256Hex("abc"))
                .isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
    }
}
