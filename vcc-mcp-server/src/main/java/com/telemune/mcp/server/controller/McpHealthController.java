package com.telemune.mcp.server.controller;

import com.telemune.mcp.server.service.McpConnectionHealthService;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * Phase 2 Batch 3 — {@code GET /api/mcp/health}: this aggregator's OWN connection health to
 * its downstream tool-servers (hop 2 of "client ↔ aggregator ↔ tool-server"). Read-only,
 * served from {@link McpConnectionHealthService}'s cached poll — never blocks on a hung
 * downstream. Consumed by vcc-mcp-client's /api/mcp/connections, which merges this with its
 * own hop 1 view; a human hitting this directly just sees the aggregator's own hop.
 */
@RestController
@RequestMapping("/api/mcp")
public class McpHealthController {

    private final McpConnectionHealthService health;

    public McpHealthController(McpConnectionHealthService health) {
        this.health = health;
    }

    // produces is EXPLICIT, not decorative: without it this endpoint 500s. The MCP SSE
    // transport's content negotiation in this app defaults to text/event-stream even for
    // plain REST controllers sharing the same DispatcherServlet, so a Map response has no
    // matching converter unless application/json is forced here.
    @GetMapping(value = "/health", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> health() {
        List<Map<String, Object>> targets = health.snapshot();
        return ResponseEntity.ok(Map.of("hop", "aggregator→tool-server", "targets", targets));
    }
}
