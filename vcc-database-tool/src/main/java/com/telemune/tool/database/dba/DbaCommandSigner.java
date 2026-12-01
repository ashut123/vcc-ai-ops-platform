package com.telemune.tool.database.dba;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.NoSuchAlgorithmException;
import java.security.InvalidKeyException;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Phase 1 of docs/dba-port-spec.md (§4) — HMAC command signing, ported from
 * {@code central_brain.py}'s {@code sign_and_build_command}/{@code _canonical} to match
 * {@code DbaLocalAgent.canonicalize()}/{@code hmacHex()} byte-for-byte.
 *
 * <p>Pure, no Spring, no I/O (beyond reading the secret from the environment) — this class
 * never executes, approves or dispatches anything; it only produces a signed envelope that a
 * later phase's dispatcher will POST to an agent.
 *
 * <p>Canonical form mirrors Python's
 * {@code json.dumps(obj, sort_keys=True, separators=(",", ":"), ensure_ascii=False)}:
 * keys sorted (top-level AND inside {@code params}), compact separators, raw UTF-8 (no
 * {@code \\uXXXX} escaping of non-ASCII), no HTML escaping, integers as bare integers. Hand-rolled
 * rather than configured through a general-purpose JSON mapper (Jackson/Gson) specifically so
 * this behaviour can never silently drift from the golden vector when some library's default
 * changes across a version bump — see the spec's warning not to trust default Jackson settings.
 */
public final class DbaCommandSigner {

    private DbaCommandSigner() {
    }

    /** The envelope the agent verifies against — {@code params} values must stay plain ASCII
     *  per the spec (U+2028/U+2029 are the known serializer edge case on the agent side). */
    public record Envelope(String commandId, String nonce, long issuedAt, long expiresAt,
                            String commandType, Map<String, String> params) {
    }

    /** Builds a fresh envelope for right now, with a {@code ttlSeconds}-second expiry — this is
     *  the random/time-dependent part; {@link #canonical} and {@link #sign} below are pure and
     *  take an already-built envelope, which is what makes them testable against a fixed
     *  golden vector. */
    public static Envelope buildEnvelope(String commandType, Map<String, String> params, long ttlSeconds) {
        long issuedAt = System.currentTimeMillis() / 1000L;
        return new Envelope(
                UUID.randomUUID().toString(),
                UUID.randomUUID().toString().replace("-", ""), // 32 hex chars, anti-replay
                issuedAt,
                issuedAt + ttlSeconds,
                commandType,
                params
        );
    }

    /**
     * Deterministic canonical JSON for {@code envelope}. Top-level key order is fixed
     * (command_id, command_type, expires_at, issued_at, nonce, params) — alphabetical, matching
     * the spec's own worked example exactly — and {@code params} keys are sorted the same way.
     */
    public static String canonical(Envelope envelope) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"command_id\":\"").append(escape(envelope.commandId())).append('"');
        sb.append(",\"command_type\":\"").append(escape(envelope.commandType())).append('"');
        sb.append(",\"expires_at\":").append(envelope.expiresAt());
        sb.append(",\"issued_at\":").append(envelope.issuedAt());
        sb.append(",\"nonce\":\"").append(escape(envelope.nonce())).append('"');
        sb.append(",\"params\":{");
        Map<String, String> sortedParams = new TreeMap<>(envelope.params());
        boolean first = true;
        for (Map.Entry<String, String> e : sortedParams.entrySet()) {
            if (!first) sb.append(',');
            first = false;
            sb.append('"').append(escape(e.getKey())).append("\":\"")
                    .append(escape(e.getValue())).append('"');
        }
        sb.append("}}");
        return sb.toString();
    }

    /**
     * Minimal JSON string escaping — matches Python's {@code json.dumps(..., ensure_ascii=False)}:
     * escapes the quote/backslash/control characters JSON requires, leaves everything else
     * (including non-ASCII) as raw UTF-8. Deliberately does NOT escape {@code /} and does NOT
     * HTML-escape {@code < > &} — both of those are exactly the kind of "helpful" default a
     * general-purpose JSON library adds that would silently break byte-for-byte agreement with
     * the Python side.
     */
    static String escape(String s) {
        StringBuilder out = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c); // raw UTF-8, including non-ASCII — never \\uXXXX-escaped
                    }
                }
            }
        }
        return out.toString();
    }

    /** HMAC-SHA256 of {@link #canonical}'s UTF-8 bytes, lowercase hex. */
    public static String sign(Envelope envelope, String secret) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] raw = mac.doFinal(canonical(envelope).getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(raw.length * 2);
            for (byte b : raw) hex.append(String.format("%02x", b));
            return hex.toString();
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            // HmacSHA256 is a JDK-guaranteed algorithm and the key is never empty by contract
            // (secretForSite always returns a non-null fallback) — this can't happen in practice.
            throw new IllegalStateException("HMAC-SHA256 signing failed", e);
        }
    }

    /**
     * Per-site secret lookup — {@code AGENT_HMAC_SECRET_<SITE>} (site id upper-cased) first,
     * else the shared {@code AGENT_HMAC_SECRET}, else the same literal fallback
     * {@code central_brain.py}'s {@code Settings.hmac_secret} uses. Mirrors
     * {@code _secret_for_site} exactly — replace with a real secrets manager (Vault/KMS) before
     * this is ever used against production, per the Python file's own comment.
     */
    public static String secretForSite(String siteId) {
        String perSite = System.getenv("AGENT_HMAC_SECRET_" + siteId.toUpperCase());
        if (perSite != null && !perSite.isEmpty()) {
            return perSite;
        }
        String shared = System.getenv("AGENT_HMAC_SECRET");
        return shared != null && !shared.isEmpty() ? shared : "change-me-in-vault";
    }
}
