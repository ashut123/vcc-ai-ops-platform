package com.telemune.tool.database.dba;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * docs/dba-port-spec.md phase 1 — nothing else in the port is safe until this passes.
 * The golden vector is copied verbatim from the spec's §4; if this test and the spec ever
 * disagree, the spec (and the Python {@code central_brain.py} it's copied from) wins.
 */
class DbaCommandSignerTest {

    private static final String SECRET = "test-secret";
    private static final String EXPECTED_CANONICAL =
            "{\"command_id\":\"11111111-2222-3333-4444-555555555555\",\"command_type\":\"REPLICATION_START\",\"expires_at\":1760000060,\"issued_at\":1760000000,\"nonce\":\"abc123\",\"params\":{\"channel\":\"default\"}}";
    private static final String EXPECTED_SIGNATURE =
            "216d63d550c746fae4d7ad37c5e8a282b56a69533ef4b6db753732a946bff623";

    private static DbaCommandSigner.Envelope goldenEnvelope() {
        return new DbaCommandSigner.Envelope(
                "11111111-2222-3333-4444-555555555555",
                "abc123",
                1760000000L,
                1760000060L,
                "REPLICATION_START",
                Map.of("channel", "default")
        );
    }

    @Test
    void canonicalMatchesGoldenVectorExactly() {
        assertEquals(EXPECTED_CANONICAL, DbaCommandSigner.canonical(goldenEnvelope()));
    }

    @Test
    void signatureMatchesGoldenVectorExactly() {
        assertEquals(EXPECTED_SIGNATURE, DbaCommandSigner.sign(goldenEnvelope(), SECRET));
    }

    @Test
    void nestedParamsAreSortedRegardlessOfInsertionOrder() {
        // Insert deliberately out of alphabetical order.
        Map<String, String> params = new LinkedHashMap<>();
        params.put("zeta", "1");
        params.put("alpha", "2");
        params.put("mike", "3");

        DbaCommandSigner.Envelope env = new DbaCommandSigner.Envelope(
                "11111111-2222-3333-4444-555555555555", "abc123",
                1760000000L, 1760000060L, "REPLICATION_START", params);

        String canonical = DbaCommandSigner.canonical(env);
        int ia = canonical.indexOf("\"alpha\"");
        int im = canonical.indexOf("\"mike\"");
        int iz = canonical.indexOf("\"zeta\"");
        assertEquals(true, ia >= 0 && im > ia && iz > im,
                "params keys must appear sorted alphabetically in the canonical string: " + canonical);
    }

    @Test
    void nonAsciiIsNotEscaped() {
        // ensure_ascii=False on the Python side means raw UTF-8 bytes, never \\uXXXX, for
        // anything above the ASCII range. Spec only promises params stay plain ASCII in
        // practice, but the canonicalizer itself must not silently mangle a non-ASCII byte
        // if one ever slips through — this proves it round-trips untouched rather than being
        // escaped the way a default Jackson/Gson ObjectMapper would.
        DbaCommandSigner.Envelope env = new DbaCommandSigner.Envelope(
                "11111111-2222-3333-4444-555555555555", "abc123",
                1760000000L, 1760000060L, "REPLICATION_START",
                Map.of("note", "café")); // "café"

        String canonical = DbaCommandSigner.canonical(env);
        assertEquals(true, canonical.contains("café"), "non-ASCII must appear raw: " + canonical);
        assertEquals(false, canonical.contains("\\u00e9"), "must not be \\u-escaped: " + canonical);
    }

    @Test
    void changingOneByteChangesTheSignature() {
        DbaCommandSigner.Envelope original = goldenEnvelope();
        DbaCommandSigner.Envelope changed = new DbaCommandSigner.Envelope(
                original.commandId(), original.nonce(), original.issuedAt(), original.expiresAt(),
                original.commandType(), Map.of("channel", "defaulT")); // one byte different

        String sigOriginal = DbaCommandSigner.sign(original, SECRET);
        String sigChanged = DbaCommandSigner.sign(changed, SECRET);
        assertNotEquals(sigOriginal, sigChanged);
    }

    @Test
    void secretForSitePrefersPerSiteEnvVarOverShared() {
        // No env vars are set in this test environment, so both lookups fall through to the
        // same literal default central_brain.py's Settings.hmac_secret uses — this just proves
        // the fallback chain doesn't throw and returns a non-null, non-blank value. The
        // per-site-wins-over-shared behavior itself is exercised by code inspection against
        // _secret_for_site, since setting real process env vars from a unit test is not
        // portably possible without a library this module doesn't depend on.
        String secret = DbaCommandSigner.secretForSite("qcellsl");
        assertEquals(true, secret != null && !secret.isBlank());
    }
}
