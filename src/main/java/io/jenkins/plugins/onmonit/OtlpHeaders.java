package io.jenkins.plugins.onmonit;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Parses {@code OTEL_EXPORTER_OTLP_HEADERS} as defined by the
 * <a href="https://opentelemetry.io/docs/specs/otel/protocol/exporter/#specifying-headers-via-environment-variables">OTLP
 * exporter spec</a>: comma-separated {@code key=value} pairs, keys and values trimmed, values percent-decoded.
 *
 * <p>A literal {@code +} is kept as is (only {@code %XX} sequences are decoded), so base64 credentials survive.
 * Malformed members, including those whose key is not a valid header name, are skipped with a warning for the build
 * log. The warnings never include a header value, since those usually hold credentials.
 */
final class OtlpHeaders {

    private static final String INDENT = "      ";

    /** The characters other than ASCII letters and digits that a header name (an RFC 9110 token) may contain. */
    private static final String HEADER_NAME_SYMBOLS = "!#$%&'*+-.^_`|~";

    private static final YamlQuoting YAML = new YamlQuoting();

    private OtlpHeaders() {}

    /**
     * Returns the headers in input order; a later duplicate key replaces an earlier one. Never throws.
     *
     * @param variable the variable {@code raw} was read from, named in the warnings
     * @param warnings receives a message for the build log about each malformed member, naming the member by its
     *                 position and, if its key is a valid header name, by its key, but never by its value
     */
    static Map<String, String> parse(String variable, @CheckForNull String raw, List<String> warnings) {
        Map<String, String> headers = new LinkedHashMap<>();
        if (raw == null || raw.isBlank()) {
            return headers;
        }
        String[] members = raw.split(",", -1);
        for (int i = 0; i < members.length; i++) {
            String member = members[i].trim();
            if (member.isEmpty()) {
                continue;
            }
            int eq = member.indexOf('=');
            String key = eq < 0 ? "" : member.substring(0, eq).trim();
            String position = variable + " member #" + (i + 1);
            if (key.isEmpty()) {
                warnings.add(position + " has no key (expected key=value); ignoring it. onMonit 2.0.x sent such a value "
                        + "as the Authorization header; to keep sending it, write it as Authorization=<value>");
                continue;
            }
            if (!isHeaderName(key)) {
                // The collector cannot send such a header, and its error would quote the name, which may be the start of
                // a value without key cut at an '=' in it (base64 padding): neither keep nor name it.
                warnings.add(position + " has a key that is not a valid header name; ignoring it. If it is a value "
                        + "without key, write it as Authorization=<value>");
                continue;
            }
            String name = position + " (header " + key + ")";
            String encoded = member.substring(eq + 1).trim();
            String decoded = decode(encoded);
            String value = decoded == null ? encoded : decoded;
            if (hasControlCharacter(value)) {
                warnings.add(name + " contains control characters; ignoring it");
                continue;
            }
            if (decoded == null) {
                warnings.add(name + " has an invalid percent-encoding; using its value as is (write a literal % as %25)");
            }
            headers.put(key, value);
        }
        return headers;
    }

    /**
     * Renders the headers as a YAML {@code headers:} mapping for the OTLP exporter, or {@code ""} if there are none.
     * Entries are indented by six spaces; keys and values are quoted with {@link YamlQuoting#quote(Object)}.
     */
    static String toYamlBlock(Map<String, String> headers) {
        if (headers.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("headers:");
        headers.forEach((k, v) -> sb.append('\n').append(INDENT).append(quote(k)).append(": ").append(quote(v)));
        return sb.toString();
    }

    /** The percent-decoded {@code value}, or null if its percent-encoding is invalid. */
    @CheckForNull
    private static String decode(String value) {
        try {
            return URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** Whether {@code key} is a valid header name, an RFC 9110 token; control characters, for one, are not allowed. */
    private static boolean isHeaderName(String key) {
        return !key.isEmpty() && key.chars()
                .allMatch(c -> c < 0x80 && (Character.isLetterOrDigit(c) || HEADER_NAME_SYMBOLS.indexOf(c) >= 0));
    }

    private static boolean hasControlCharacter(String s) {
        return s.chars().anyMatch(c -> c < 0x20 || c == 0x7f);
    }

    private static String quote(String s) {
        return YAML.quote(s);
    }
}
