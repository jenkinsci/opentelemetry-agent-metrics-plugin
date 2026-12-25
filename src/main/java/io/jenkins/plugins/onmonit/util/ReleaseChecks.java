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
            Map.entry("node_exporter-1.13.1.darwin-amd64",
                    "ffedf6944f7e5925d09d91bd275f375e502575ad3241ad0998fc9a61de23bdcb"),
            Map.entry("node_exporter-1.13.1.darwin-arm64",
                    "e1d2583046747655c07ec4ca8f9e013b981fdcbc4f20cec6aa7e6f79e37b4462"),
            Map.entry("node_exporter-1.13.1.linux-amd64",
                    "5c7887543589ddea913d4fe0b29a2e32ca644646d9b0dcaf91e3d6cc767440e1"),
            Map.entry("node_exporter-1.13.1.linux-arm64",
                    "e0c07c6fab766057360cfc7501b2fb04116b597cf5e437e7fdba86b1cc02f7a0"),
            Map.entry("otelcol-contrib_0.167.0_darwin_amd64",
                    "92e070de35e512d4e6ed34c17218a92ea0626e2bc73a6689d020d1474ccbbd63"),
            Map.entry("otelcol-contrib_0.167.0_darwin_arm64",
                    "659ab6e089f23835c2ebe4f3ddeb9377256e651374c2fde1eddb838d9ddf1f29"),
            Map.entry("otelcol-contrib_0.167.0_linux_amd64",
                    "febca994f386b476fc8548931f7b0fc1947a6b4f112496af029de0db37d37cc5"),
            Map.entry("otelcol-contrib_0.167.0_linux_arm64",
                    "4534adbf7807137c562b7aae66ea453aae2a5b9149d9ba67bc2d860fbc3cca40"),
            Map.entry("otelcol-contrib_0.167.0_win_amd64.exe",
                    "fef1495514d972638687635813a3c0a624decb2ef8044c716363713271ad2826"),
            Map.entry("windows_exporter-0.32.2-amd64.exe",
                    "e2f758a1f5a320986aecc80acbe8ae29e7cfd6c177d41c431ba48bb2cc9fa04f"));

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
