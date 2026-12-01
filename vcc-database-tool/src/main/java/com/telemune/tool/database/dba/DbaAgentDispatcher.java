package com.telemune.tool.database.dba;

import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Phase 5 of docs/dba-port-spec.md — {@code DbaAgentDispatcher}: HTTP POST of an
 * HMAC-signed command envelope (built by {@link DbaCommandSigner}, phase 1) to an agent's
 * {@code /command} endpoint, mirroring {@code central_brain.py}'s {@code dispatch_to_agent}.
 * The agent (DbaLocalAgent.java) is reached through an SSH tunnel per CLAUDE.md §2 invariant 6
 * — this class only knows the URL it's given, it does not know or care that a tunnel exists.
 */
@Component
public class DbaAgentDispatcher {

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    // A signed command expires COMMAND_TTL_SECONDS (60) after issuance, so the HTTP call itself
    // must complete well inside that window, or the agent legitimately rejects it as expired.
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build();
    private final ObjectMapper mapper = JsonMapper.builder().build();

    public static class DispatchException extends RuntimeException {
        public DispatchException(String message) {
            super(message);
        }
    }

    public record DispatchResult(int statusCode, String body) {
    }

    /**
     * POSTs {@code signed} (the {@code {"payload": envelope, "signature": hex}} body from
     * {@link DbaCommandSigner}) to {@code agentUrl + "/command"}.
     *
     * @throws DispatchException on anything other than HTTP 200 — message is the agent's own
     *                           JSON error body where available, mirroring
     *                           {@code _dispatch_error_detail} surfacing the agent's refusal
     *                           reason rather than a bare status code.
     */
    public DispatchResult dispatch(String agentUrl, DbaCommandSigner.Envelope envelope, String signature) {
        Map<String, Object> envelopeMap = new LinkedHashMap<>();
        envelopeMap.put("command_id", envelope.commandId());
        envelopeMap.put("nonce", envelope.nonce());
        envelopeMap.put("issued_at", envelope.issuedAt());
        envelopeMap.put("expires_at", envelope.expiresAt());
        envelopeMap.put("command_type", envelope.commandType());
        envelopeMap.put("params", envelope.params());

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("payload", envelopeMap);
        body.put("signature", signature);

        String json = mapper.writeValueAsString(body);
        String url = agentUrl.replaceAll("/+$", "") + "/command";

        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(REQUEST_TIMEOUT)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build();

        HttpResponse<String> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (Exception e) {
            throw new DispatchException("could not reach agent at " + agentUrl + ": " + e.getMessage());
        }

        if (response.statusCode() != 200) {
            throw new DispatchException("agent returned HTTP " + response.statusCode() + ": " + response.body());
        }
        return new DispatchResult(response.statusCode(), response.body());
    }
}
