package io.jenkins.plugins.onmonit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.entry;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class OtlpHeadersTest {

    private static final String HEADERS = "OTEL_EXPORTER_OTLP_HEADERS";

    /** The warnings of the {@link #parse(String)} calls of the current test. */
    private final List<String> warnings = new ArrayList<>();

    private Map<String, String> parse(String raw) {
        return OtlpHeaders.parse(HEADERS, raw, warnings);
    }

    @Test
    void nullAndBlankGiveEmpty() {
        assertThat(parse(null)).isEmpty();
        assertThat(parse("  ")).isEmpty();
        assertThat(warnings).isEmpty();
    }

    @Test
    void singlePair() {
        assertThat(parse("Authorization=Bearer test-token"))
                .containsExactly(entry("Authorization", "Bearer test-token"));
    }

    @Test
    void customKey() {
        assertThat(parse("X-Api-Key=abc")).containsExactly(entry("X-Api-Key", "abc"));
    }

    @Test
    void multiplePairsKeepOrder() {
        assertThat(parse("a=b,Authorization=Bearer x"))
                .containsExactly(entry("a", "b"), entry("Authorization", "Bearer x"));
    }

    @Test
    void trimsKeysAndValues() {
        assertThat(parse(" a = b , c=d ")).containsExactly(entry("a", "b"), entry("c", "d"));
    }

    @Test
    void percentDecodesValue() {
        assertThat(parse("Authorization=Basic%20abc")).containsExactly(entry("Authorization", "Basic abc"));
        assertThat(parse("k=a%2Cb%3Dc")).containsExactly(entry("k", "a,b=c"));
    }

    @Test
    void nonAsciiValuesWarnWithoutPrintingTheValue() {
        assertThat(parse("a=Zürich,k=caf%C3%A9"))
                .containsExactly(entry("a", "Zürich"), entry("k", "café"));
        assertThat(warnings).containsExactly(
                HEADERS + " member #1 (header a) contains non-ASCII characters; use a UTF-8 locale on the agent "
                        + "to pass them to the collector unchanged",
                HEADERS + " member #2 (header k) contains non-ASCII characters; use a UTF-8 locale on the agent "
                        + "to pass them to the collector unchanged");
    }

    @Test
    void plusAndEqualsStayLiteral() {
        assertThat(parse("Authorization=Basic YWJj+ZA=="))
                .containsExactly(entry("Authorization", "Basic YWJj+ZA=="));
    }

    /** Spaces inside a value, empty members (a trailing comma) and percent-encodings need no warning. */
    @Test
    void wellFormedMembersDoNotWarn() {
        parse("Authorization=Bearer abc, a = b ,,k=caf%65,p=YWJj+ZA==,");
        assertThat(warnings).isEmpty();
    }

    @Test
    void skipsMalformedMembers() {
        assertThat(parse("novalue,=x,,a=b,")).containsExactly(entry("a", "b"));
        assertThat(warnings).hasSize(2);
    }

    /** onMonit 2.0.x sent a value without key as the Authorization header; the warning says how to keep that. */
    @Test
    void memberWithoutKeyWarnsHowToSendItAsAuthorization() {
        assertThat(parse("Bearer abc")).isEmpty();
        assertThat(warnings)
                .containsExactly(HEADERS + " member #1 has no key (expected key=value); ignoring it. onMonit 2.0.x sent "
                        + "such a value as the Authorization header; to keep sending it, write it as "
                        + "Authorization=<value>");
    }

    /** Empty members count, so that the number is the position in the variable. */
    @Test
    void warningsNumberMembersByPosition() {
        assertThat(parse("novalue,,=x,a=b")).containsExactly(entry("a", "b"));
        assertThat(warnings)
                .satisfiesExactly(
                        w -> assertThat(w).startsWith(HEADERS + " member #1 has no key"),
                        w -> assertThat(w).startsWith(HEADERS + " member #3 has no key"));
    }

    @Test
    void malformedPercentKeepsRawValue() {
        assertThat(parse("k=100%")).containsExactly(entry("k", "100%"));
        assertThat(warnings)
                .containsExactly(HEADERS + " member #1 (header k) has an invalid percent-encoding; using its value as is "
                        + "(write a literal % as %25)");
    }

    @Test
    void controlCharactersDropPair() {
        assertThat(parse("k=a%0Ab,c=d")).containsExactly(entry("c", "d"));
        assertThat(warnings).containsExactly(HEADERS + " member #1 (header k) contains control characters; ignoring it");
    }

    /** A dropped member is not also said to be used as is. */
    @Test
    void controlCharactersInAnUndecodableValueWarnOnce() {
        assertThat(parse("k=%zz\u0001x")).isEmpty();
        assertThat(warnings).containsExactly(HEADERS + " member #1 (header k) contains control characters; ignoring it");
    }

    /**
     * A value without key is cut at an {@code =} in it, here base64 padding, into a key that is not a header name. Such a
     * header cannot be sent, and its name is part of the credential: the member is dropped and named by position only.
     */
    @Test
    void keyThatIsNotAHeaderNameDropsMember() {
        assertThat(parse("Basic dXNlcjpwYXN6Zg==,c=d")).containsExactly(entry("c", "d"));
        assertThat(warnings)
                .containsExactly(HEADERS + " member #1 has a key that is not a valid header name; ignoring it. If it is "
                        + "a value without key, write it as Authorization=<value>");
        assertThat(String.join("\n", warnings)).doesNotContain("dXNlcjpwYXN6Zg");
    }

    /** A header name is an RFC 9110 token: ASCII letters, digits and {@code !#$%&'*+-.^_`|~}. */
    @Test
    void onlyTokensAreHeaderNames() {
        assertThat(parse("!#$%&'*+-.^_`|~Az09=v")).containsOnlyKeys("!#$%&'*+-.^_`|~Az09");
        assertThat(warnings).isEmpty();
        assertThat(parse("X Tenant=t,a\u0001b=c,x:y=z,a/b=c,ключ=v")).isEmpty();
        assertThat(warnings)
                .hasSize(5)
                .allSatisfy(w -> assertThat(w).contains(" has a key that is not a valid header name; ignoring it."));
    }

    @Test
    void duplicateKeyLastWins() {
        assertThat(parse("k=1,k=2")).containsExactly(entry("k", "2"));
    }

    @Test
    void emptyMapGivesEmptyBlock() {
        assertThat(OtlpHeaders.toYamlBlock(Map.of())).isEmpty();
    }

    @Test
    void yamlBlockAndLaunchEnvironmentAgreeInInputOrder() {
        var launch = new OtlpHeaders.LaunchHeaders(parse("a=b,X-Api-Key=it's \"x\" & y $z"));
        assertThat(OtlpHeaders.toYamlBlock(launch.references()))
                .isEqualTo("headers:\n      \"a\": \"${env:ONMONIT_OTLP_HEADER_1}\"\n"
                        + "      \"X-Api-Key\": \"${env:ONMONIT_OTLP_HEADER_2}\"");
        assertThat(launch.environment()).containsExactly(
                entry("ONMONIT_OTLP_HEADER_1", "b"), entry("ONMONIT_OTLP_HEADER_2", "it's \"x\" & y $z"));
    }

    @Test
    void emptyHeaderUsesTheCollectorDefaultBecauseJenkinsUnsetsEmptyOverrides() {
        var launch = new OtlpHeaders.LaunchHeaders(parse("a="));
        assertThat(OtlpHeaders.toYamlBlock(launch.references()))
                .isEqualTo("headers:\n      \"a\": \"${env:ONMONIT_OTLP_HEADER_1:-}\"");
        assertThat(launch.environment()).containsExactly(entry("ONMONIT_OTLP_HEADER_1", ""));
    }
}
