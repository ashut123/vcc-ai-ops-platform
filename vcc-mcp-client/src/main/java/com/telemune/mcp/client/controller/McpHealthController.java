package com.telemune.mcp.client.controller;

import com.telemune.mcp.client.service.McpConnectionHealthService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Phase 2 Batch 3 — {@code GET /api/mcp/connections}: full two-hop view of
 * "client ↔ aggregator ↔ tool-server".
 *
 * <p>Hop 1 (this process → aggregator) comes from the local
 * {@link McpConnectionHealthService}. Hop 2 (aggregator → tool-server) is fetched from the
 * aggregator's own {@code GET /api/mcp/health} — added in vcc-mcp-server for exactly this.
 * If that fetch fails, hop 2 is reported as {@code UNKNOWN} with the reason; it is never
 * fabricated as connected or disconnected without evidence.
 */
@RestController
@RequestMapping("/api/mcp")
public class McpHealthController {

    private static final Logger logger = LoggerFactory.getLogger(McpHealthController.class);
    private static final Duration FETCH_TIMEOUT = Duration.ofSeconds(3);

    private final McpConnectionHealthService hop1;
    private final HttpClient http;
    private final JsonMapper jsonMapper;
    private final String aggregatorUrl;

    public McpHealthController(McpConnectionHealthService hop1,
                               @Value("${vcc.health.aggregator.url:http://localhost:8090}") String aggregatorUrl) {
        this.hop1 = hop1;
        this.aggregatorUrl = aggregatorUrl;
        this.http = HttpClient.newBuilder().connectTimeout(FETCH_TIMEOUT).build();
        this.jsonMapper = JsonMapper.shared();
    }

    @GetMapping(value = "/connections", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> connections() {
        List<Map<String, Object>> hops = new ArrayList<>();

        for (Map<String, Object> t : hop1.snapshot()) {
            hops.add(hopEntry("client→aggregator", t));
        }

        List<Map<String, Object>> hop2Targets = fetchHop2();
        if (hop2Targets == null) {
            Map<String, Object> unknown = new LinkedHashMap<>();
            unknown.put("hop", "aggregator→tool-server");
            unknown.put("target", "vcc-database-tool");
            unknown.put("status", "UNKNOWN");
            unknown.put("pingMs", -1);
            unknown.put("reconnectsObserved", null);
            unknown.put("observedSince", null);
            unknown.put("lastError", "could not reach aggregator's /api/mcp/health at " + aggregatorUrl);
            hops.add(unknown);
        } else {
            for (Map<String, Object> t : hop2Targets) {
                hops.add(hopEntry("aggregator→tool-server", t));
            }
        }

        logger.debug("[API] GET /api/mcp/connections -> {} hop entr{}", hops.size(),
                hops.size() == 1 ? "y" : "ies");
        return ResponseEntity.ok(Map.of("hops", hops));
    }

    private static Map<String, Object> hopEntry(String hop, Map<String, Object> target) {
        Map<String, Object> m = new LinkedHashMap<>(target);
        m.put("hop", hop);
        return m;
    }

    /** Returns null (not an empty list) on any failure, so the caller can tell "no data
     *  fetched" apart from "aggregator has zero downstream targets". */
    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> fetchHop2() {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(aggregatorUrl + "/api/mcp/health"))
                    .timeout(FETCH_TIMEOUT).GET().build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                logger.warn("[MCP] hop2 fetch from {} returned HTTP {}", aggregatorUrl, resp.statusCode());
                return null;
            }
            Map<String, Object> body = jsonMapper.readValue(resp.body(), Map.class);
            Object targets = body.get("targets");
            return (targets instanceof List) ? (List<Map<String, Object>>) targets : List.of();
        } catch (Exception e) {
            logger.warn("[MCP] hop2 fetch from {} failed: {}", aggregatorUrl, e.getMessage());
            return null;
        }
    }
}
