package com.telemune.mcp.client.controller;

import com.telemune.mcp.client.service.TeleswitchEslRegistry;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Live switch state, per site — distinct from /api/live-calls (which reads
 * vcc_fwd_call_logs, durable DB history). This reads Teleswitch's own ESL event stream:
 * channels being created/hung up RIGHT NOW, no dependency on any DB write ever succeeding.
 * Showing both tiles together is itself a health signal — see CLAUDE.md §2 Phase 2.
 */
@RestController
@RequestMapping("/api")
public class FreeswitchController {

    private final TeleswitchEslRegistry registry;

    public FreeswitchController(TeleswitchEslRegistry registry) {
        this.registry = registry;
    }

    @GetMapping("/freeswitch/live")
    public ResponseEntity<Map<String, Object>> live(@RequestParam(required = false) String site) {
        String resolved = (site == null || site.isBlank()) ? "expresso" : site.trim();
        Map<String, Object> status = registry.statusFor(resolved);
        if (status == null) {
            Map<String, Object> notConfigured = new LinkedHashMap<>();
            notConfigured.put("site", resolved);
            notConfigured.put("connected", false);
            notConfigured.put("configured", false);
            notConfigured.put("error", "no Teleswitch entry for site '" + resolved
                    + "' in teleswitch-esl.conf");
            return ResponseEntity.ok(notConfigured);
        }
        status.put("configured", true);
        return ResponseEntity.ok(status);
    }
}
