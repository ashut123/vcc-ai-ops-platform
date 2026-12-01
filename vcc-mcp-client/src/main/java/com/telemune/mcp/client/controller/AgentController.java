package com.telemune.mcp.client.controller;

import com.telemune.mcp.client.service.AgentService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/agent")
public class AgentController {

    private static final Logger logger = LoggerFactory.getLogger(AgentController.class);

    private final AgentService agentService;

    public AgentController(AgentService agentService) {
        this.agentService = agentService;
    }

    // 2026-08-27: multi-site Stage 1 — "site" is optional on both endpoints, defaulting
    // inside AgentService when absent, so existing callers that don't yet know about sites
    // keep working unchanged.
    @GetMapping("/ask")
    public ResponseEntity<Map<String, String>> ask(@RequestParam String q,
                                                     @RequestParam(required = false) String site) {
        logger.info("GET /agent/ask - {} (site={})", q, site);
        return ResponseEntity.ok(Map.of("question", q, "answer", agentService.ask(q, site)));
    }

    @PostMapping("/ask")
    public ResponseEntity<Map<String, String>> askPost(@RequestBody Map<String, String> body) {
        String question = body.getOrDefault("question", "");
        if (question.isBlank()) return ResponseEntity.badRequest().body(Map.of("error", "question is empty"));
        String site = body.get("site");
        return ResponseEntity.ok(Map.of("question", question, "answer", agentService.ask(question, site)));
    }

    @GetMapping("/health")
    public ResponseEntity<Map<String, String>> health() {
        return ResponseEntity.ok(Map.of("status", "UP", "service", "VCC MCP Client"));
    }
}
