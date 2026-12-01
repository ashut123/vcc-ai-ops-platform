package com.telemune.mcp.client.controller;

import com.telemune.mcp.client.service.ServiceHealthService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Phase 1 service-status endpoint: {@code GET /api/health/services}.
 *
 * <p>Distinct from {@code GET /agent/health}, which is this process's own liveness probe.
 * This one reports on every dependency: the MCP aggregator, the tool server, MySQL, the LLM (OpenAI),
 * and FreeSWITCH ESL.
 *
 * <p>Served entirely from {@link ServiceHealthService}'s cached sweep, so an unreachable
 * target adds no latency here — the endpoint answers immediately with the last known state
 * and {@code checkedAt} tells the caller how fresh that is.
 */
@RestController
@RequestMapping("/api/health")
public class HealthController {

    private static final Logger logger = LoggerFactory.getLogger(HealthController.class);

    private final ServiceHealthService health;

    public HealthController(ServiceHealthService health) {
        this.health = health;
    }

    @GetMapping("/services")
    public ResponseEntity<Map<String, Object>> services(
            @RequestParam(required = false) String site) {
        // 2026-09-29: "mysql" is now checked per-site (see ServiceHealthService) since a
        // shared status was misleading once one site got a real database wired up — every
        // other entry in this list is unaffected by the site param, only "mysql" varies.
        List<Map<String, Object>> services = health.getServices(site);
        Instant checkedAt = health.getCheckedAt();

        long up = services.stream()
                .filter(s -> ServiceHealthService.STATUS_UP.equals(s.get("status"))).count();
        long down = services.stream()
                .filter(s -> ServiceHealthService.STATUS_DOWN.equals(s.get("status"))).count();
        long notConfigured = services.stream()
                .filter(s -> ServiceHealthService.STATUS_NOT_CONFIGURED.equals(s.get("status"))).count();

        Map<String, Object> body = new LinkedHashMap<>();
        // Null until the first sweep completes (~2s after startup). A tile should show
        // "checking…" for that window rather than reporting everything down.
        body.put("checkedAt", checkedAt != null ? checkedAt.toString() : null);
        body.put("upCount", up);
        body.put("downCount", down);
        body.put("notConfiguredCount", notConfigured);
        body.put("services", services);

        if (down > 0) {
            logger.warn("[API] GET /api/health/services -> {} UP, {} DOWN, {} not configured",
                    up, down, notConfigured);
        } else {
            logger.debug("[API] GET /api/health/services -> {} UP, {} not configured",
                    up, notConfigured);
        }
        return ResponseEntity.ok(body);
    }
}
