package io.jenkins.plugins.onmonit.util;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import hudson.FilePath;
import hudson.model.Computer;
import hudson.model.Node;
import hudson.model.TaskListener;
import hudson.remoting.VirtualChannel;
import jenkins.MasterToSlaveFileCallable;
import jenkins.util.SystemProperties;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.Serial;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Caches the executables provided to agents (uploaded from the controller or downloaded on the agent) under
 * {@code <agent root>/caches/opentelemetry-agent-metrics/<key>/<filename>}, so that they are transferred only once
 * per agent instead of once per build.
 * <p>
 * A cache fill is written to a uniquely named temporary file, checked with SHA-256 and the build's launcher,
 * and only then moved into place. Each cache hit is checked again, because it may have been written by an older
 * plugin or changed since it was cached. Old keys are retained so a plugin rollback can reuse its version.
 */
public final class BinaryCache {

	/** System property (on the controller) to disable the cache; {@code false} restores the per-build copy. */
	public static final String ENABLED_PROPERTY = "io.jenkins.plugins.onmonit.cacheBinaries";

	private static final Map<Path, UploadKey> UPLOAD_KEYS = new ConcurrentHashMap<>();

	private BinaryCache() {
	}

	/** Writes an executable to a given location. */
	@FunctionalInterface
	public interface Writer {
		void writeTo(FilePath target) throws IOException, InterruptedException;
	}

	/** Creates the per-build temporary file used when the cache is not used. */
	@FunctionalInterface
	public interface TempFileFactory {
		FilePath create() throws IOException, InterruptedException;
	}

	/** Checks an executable before it is used, see {@link #populate}. */
	@FunctionalInterface
	public interface Check {
		/**
		 * Checks {@code file}. The file may be moved immediately afterwards.
		 *
		 * @throws IOException if {@code file} fails the check, with a message saying why
		 */
		void verify(FilePath file) throws IOException, InterruptedException;

		default Check then(Check next) {
			return file -> {
				verify(file);
				next.verify(file);
			};
		}
	}

	/**
	 * The outcome of {@link #populate}.
	 *
	 * @param file the cached executable
	 * @param hit  {@code true} if the file was already cached, {@code false} if this call stored it
	 */
	public record Result(FilePath file, boolean hit) {
	}

	public static boolean isEnabled() {
		return SystemProperties.getBoolean(ENABLED_PROPERTY, true);
	}

	/**
	 * Provides the executable {@code filename}, from the agent cache if possible.
	 *
	 * @param temp        a directory on the agent (the build's temporary directory) used to find the agent
	 * @param listener    the build listener, for logging cache hits and populates
	 * @param displayName the name of the executable in log messages, e.g. {@code otelcol-contrib}
	 * @param key         the cache key, see {@link #uploadKey(Path)} and {@link #sha256Hex(String)}
	 * @param filename    the file name of the executable in the cache
	 * @param fallback    creates a per-build temporary file if the cache is disabled or unavailable; the caller
	 *                    is responsible for deleting that file
	 * @param writer      writes the executable
	 * @param checksum    verifies both per-build and cached copies before use
	 * @param launcher    verifies that a cache candidate is usable through the build's launcher, after its checksum
	 * @return the executable, marked executable
	 */
	public static FilePath obtain(FilePath temp, TaskListener listener, String displayName, String key, String filename,
			TempFileFactory fallback, Writer writer, Check checksum, Check launcher) throws IOException, InterruptedException {
		FilePath root = isEnabled() ? cacheRoot(temp) : null;
		if (root == null) {
			FilePath file = fallback.create();
			try {
				writer.writeTo(file);
				file.chmod(0755);
				checksum.verify(file);
				return file;
			} catch (IOException | InterruptedException | RuntimeException | Error e) {
				deleteTmp(file, e, listener);
				throw e;
			}
		}
		Result result = populate(root.child(key), filename, writer, checksum.then(launcher), listener);
		if (result.hit()) {
			listener.getLogger().println("[on-monit] Using cached " + displayName + " from " + result.file().getRemote());
		} else {
			listener.getLogger().println("[on-monit] Caching " + displayName + " in " + result.file().getRemote());
		}
		return result.file();
	}

	/**
	 * The cache directory {@code <agent root>/caches/opentelemetry-agent-metrics} of the agent {@code temp} is on,
	 * or {@code null} if the agent root is not known.
	 */
	@CheckForNull
	public static FilePath cacheRoot(FilePath temp) {
		Computer computer = temp.toComputer();
		if (computer == null) {
			return null;
		}
		Node node = computer.getNode();
		if (node == null) {
			return null;
		}
		FilePath root = node.getRootPath();
		if (root == null) {
			return null;
		}
		return root.child("caches").child("opentelemetry-agent-metrics");
	}

	/** Prefix of {@link #populate}'s temporary files; {@link File#createTempFile} adds a random number to it. */
	static final String TMP_PREFIX = "new";

	/** Suffix of {@link #populate}'s temporary files, before the {@code .exe} extension if there is one. */
	static final String TMP_SUFFIX = ".tmp";

	/**
	 * Returns the cache entry after it passes the check. A fresh file is checked before it is
	 * moved into place atomically. If the move retains an existing file, that file must pass
	 * the check before it is returned.
	 */
	public static Result populate(FilePath keyDir, String filename, Writer writer, Check check, TaskListener listener)
			throws IOException, InterruptedException {
		FilePath target = keyDir.child(filename);
		if (target.exists()) {
			try {
				check.verify(target);
				return new Result(target, true);
			} catch (IOException e) {
				listener.getLogger().println("[on-monit] Replacing " + target.getRemote() + ": " + e.getMessage());
			}
		}
		keyDir.mkdirs();
		boolean exe = filename.toLowerCase(Locale.ROOT).endsWith(".exe");
		// The launcher needs .exe on Windows. Keep the temporary name short to limit path length.
		FilePath tmp = keyDir.createTempFile(TMP_PREFIX, exe ? TMP_SUFFIX + ".exe" : TMP_SUFFIX);
		Throwable failure = null;
		try {
			writer.writeTo(tmp);
			tmp.chmod(0755);
			check.verify(tmp);
			if (!keyDir.act(new MoveIntoPlace(tmp.getName(), filename))) {
				check.verify(target);
				return new Result(target, true);
			}
		} catch (IOException | InterruptedException | RuntimeException | Error e) {
			failure = e;
			throw e;
		} finally {
			deleteTmp(tmp, failure, listener);
		}
		return new Result(target, false);
	}

	/**
	 * Deletes the temporary file of {@link #populate}, unless it was moved into place. A failure to do so is added to
	 * {@code failure}, the exception populate is throwing, rather than replacing it. Without one it is only logged: the
	 * file is in place.
	 */
	private static void deleteTmp(FilePath tmp, @CheckForNull Throwable failure, TaskListener listener) {
		try {
			tmp.delete();
		} catch (IOException | InterruptedException | RuntimeException e) {
			if (e instanceof InterruptedException) {
				Thread.currentThread().interrupt();
			}
			if (failure != null) {
				failure.addSuppressed(e);
			} else {
				listener.getLogger().println("[on-monit] WARNING: Could not delete " + tmp.getRemote() + ": " + e);
			}
		}
	}

	/** A {@link Writer} that downloads {@code url} on the agent at the other end of {@code channel}. */
	public static Writer download(VirtualChannel channel, String url) {
		return target -> {
			try {
				channel.call(new DownloadOnSlaveCallable(url, target.getRemote()));
			} catch (IOException | InterruptedException | RuntimeException | Error e) {
				throw e;
			} catch (Throwable t) {
				throw new IOException("Could not download " + url, t);
			}
		};
	}

	/** The lowercase hex SHA-256 of the UTF-8 bytes of {@code s}, e.g. the cache key of a download URL. */
	public static String sha256Hex(String s) {
		return HexFormat.of().formatHex(sha256().digest(s.getBytes(StandardCharsets.UTF_8)));
	}

	/**
	 * The cache key of a controller-side file: the lowercase hex SHA-256 of its content. It is memoized per path,
	 * size and modification time, so the file is hashed again only when it is replaced.
	 */
	public static String uploadKey(Path file) throws IOException {
		Path path = file.toAbsolutePath();
		long size = Files.size(path);
		FileTime modified = Files.getLastModifiedTime(path);
		UploadKey known = UPLOAD_KEYS.get(path);
		if (known != null && known.size() == size && known.modified().equals(modified)) {
			return known.sha256();
		}
		String sha = fileSha256(path);
		UPLOAD_KEYS.put(path, new UploadKey(size, modified, sha));
		return sha;
	}

	/** Validates bytes on the agent, returning only the digest over remoting. */
	static Check matchingSha256(String expected, String name) {
		return file -> {
			String actual = file.act(new FileSha256());
			if (!expected.equals(actual)) {
				throw new IOException("SHA-256 mismatch for " + name + ": expected " + expected + ", got " + actual);
			}
		};
	}

	private static final class FileSha256 extends MasterToSlaveFileCallable<String> {
		@Serial
		private static final long serialVersionUID = 1L;

		@Override
		public String invoke(File file, VirtualChannel channel) throws IOException {
			return fileSha256(file.toPath());
		}
	}

	private static String fileSha256(Path path) throws IOException {
		MessageDigest digest = sha256();
		try (InputStream in = Files.newInputStream(path)) {
			byte[] buffer = new byte[65536];
			int read;
			while ((read = in.read(buffer)) != -1) {
				digest.update(buffer, 0, read);
			}
		}
		return HexFormat.of().formatHex(digest.digest());
	}

	private static MessageDigest sha256() {
		try {
			return MessageDigest.getInstance("SHA-256");
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256 not available", e);
		}
	}

	private record UploadKey(long size, FileTime modified, String sha256) {
	}

	/**
	 * Atomically moves a completely written and checked temporary file to its final name, replacing a file already
	 * there (a concurrent populate's, or one that failed the check). If that fails but the final file exists (Windows
	 * refuses to replace a running executable), the existing file must be checked again, and the temporary file is left for
	 * {@link #populate} to delete.
	 */
	private static final class MoveIntoPlace extends MasterToSlaveFileCallable<Boolean> {

		@Serial
		private static final long serialVersionUID = 1L;

		private final String tmpName;

		private final String targetName;

		MoveIntoPlace(String tmpName, String targetName) {
			this.tmpName = tmpName;
			this.targetName = targetName;
		}

		@Override
		public Boolean invoke(File dir, VirtualChannel channel) throws IOException {
			Path tmp = dir.toPath().resolve(tmpName);
			Path target = dir.toPath().resolve(targetName);
			try {
				Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE);
				return true;
			} catch (IOException e) {
				if (!Files.exists(target)) {
					throw e;
				}
				return false;
			}
		}
	}
}
