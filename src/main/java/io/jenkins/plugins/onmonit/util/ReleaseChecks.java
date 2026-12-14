package io.jenkins.plugins.onmonit.util;

import jenkins.util.SystemProperties;

import java.io.IOException;
import java.net.URI;
import java.util.Map;

/** SHA-256 pins for the executables named by ResourceUtil. */
public final class ReleaseChecks {

    // For archives, verify the upstream release checksum first, then hash the extracted executable.
    // windows_exporter publishes the checksum for the executable itself.
    private static final Map<String, String> SHA256 = Map.ofEntries(
            Map.entry("node_exporter-1.9.1.darwin-amd64",
                    "6b041e3d796dc6f776458f98d4838873cb6a2113838f012a5db10d811d066df1"),
            Map.entry("node_exporter-1.9.1.darwin-arm64",
                    "2ab63c8c89a4904047ab93e5738c0b8d1caa4717a7f599fbfbabd62af6e08b4f"),
            Map.entry("node_exporter-1.9.1.linux-amd64",
                    "207944f321e69b3c933988f80cb8530c45c9469537868d0e94228977b27c24a0"),
            Map.entry("node_exporter-1.9.1.linux-arm64",
                    "342b2d9aba799a64c4848b31f9751ea81340de7a743ae690b9d6c55dfa2dda8e"),
            Map.entry("otelcol-contrib_0.135.0_darwin_amd64",
                    "4d819bde763303b07488f8c2f1fe80a5738356764ab2ba23074e139517256769"),
            Map.entry("otelcol-contrib_0.135.0_darwin_arm64",
                    "661cd72d7733eb8949e8b8d844ad7ae68332acf4410c25808115de4c3b4110b0"),
            Map.entry("otelcol-contrib_0.135.0_linux_amd64",
                    "c5591f72e377608670bd7815c5d66e1f640d95a5d7fd372b2a8d2957a1f8d818"),
            Map.entry("otelcol-contrib_0.135.0_linux_arm64",
                    "b6662e9c79deb5bf1beaf1460d519245e292dccd0558ad55e5e51252c0139b65"),
            Map.entry("otelcol-contrib_0.135.0_win_amd64.exe",
                    "1ee6f24d72e7304ee2b18c3ff2a4765171695aa1a8ff9ee95f3d4e5bcc791070"),
            Map.entry("windows_exporter-0.31.3-amd64.exe",
                    "a442b04096b16ee76300115604f739e9a3a2d482e2cbb308b0a141b5fd034631"));

    /** Controller-only switch for the pinned digest check; does not disable the cache or launcher check. */
    public static final String ENABLED_PROPERTY = "io.jenkins.plugins.onmonit.verifyChecksums";

    // Scoped stand-in hashes for the test harness, never populated from plugin or agent configuration.
    private static volatile Map<String, String> testPins = Map.of();

    static synchronized AutoCloseable useTestPins(Map<String, String> pins) {
        Map<String, String> previous = testPins;
        testPins = Map.copyOf(pins);
        return () -> {
            synchronized (ReleaseChecks.class) {
                testPins = previous;
            }
        };
    }

    private ReleaseChecks() {}

    /** Describes the configured download without leaking user info, query parameters, or fragments. */
    public static String downloadSource(String url) {
        try {
            URI uri = URI.create(url);
            if (uri.getHost() != null) {
                String port = uri.getPort() < 0 ? "" : ":" + uri.getPort();
                return "downloaded from " + uri.getScheme() + "://" + uri.getHost() + port + uri.getRawPath();
            }
        } catch (IllegalArgumentException ignored) {
            // Do not echo a URL that cannot be safely redacted.
        }
        return "downloaded from the configured URL";
    }

    /** Verifies executable bytes against the pinned release, independently of the configured source. */
    public static BinaryCache.Check forExecutable(String filename) throws IOException {
        return forExecutable(filename, null);
    }

    public static BinaryCache.Check forExecutable(String filename, String source) throws IOException {
        if (!SystemProperties.getBoolean(ENABLED_PROPERTY, true)) {
            return file -> {};
        }
        String description = source == null ? filename : filename + " " + source;
        String expected = testPins.getOrDefault(filename, SHA256.get(filename));
        if (expected == null) {
            throw new IOException("No pinned SHA-256 for " + description);
        }
        return BinaryCache.matchingSha256(expected, description);
    }
}
