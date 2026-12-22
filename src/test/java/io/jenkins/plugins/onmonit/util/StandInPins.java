package io.jenkins.plugins.onmonit.util;

import io.jenkins.plugins.onmonit.ResourceUtil;
import io.jenkins.plugins.onmonit.testing.StandIn;
import io.jenkins.plugins.onmonit.testing.StandIns;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;

/** Supplies the hashes of the test agent's executable fixtures without changing production pins. */
public final class StandInPins {
    private StandInPins() {}

    public static AutoCloseable install() throws NoSuchAlgorithmException {
        String os = RemoteComputerInfoRetriever.getOs();
        boolean amd64 = RemoteComputerInfoRetriever.isAmd64();
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        return ReleaseChecks.useTestPins(Map.of(
                ResourceUtil.getNodeExporterFilename(os, amd64),
                HexFormat.of().formatHex(digest.digest(StandIns.bytesFor(StandIns.exporterRole()))),
                ResourceUtil.getOtelFilename(os, amd64),
                HexFormat.of().formatHex(digest.digest(StandIns.bytesFor(StandIn.Role.OTELCOL)))));
    }
}
