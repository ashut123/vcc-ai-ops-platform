package com.telemune.mcp.client.controller;

import com.telemune.mcp.client.service.DbaDiagnosisService;
import com.telemune.mcp.client.service.DbaDiagnosisService.Diagnosis;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * docs/dba-port-spec.md §6 — internal-only endpoint. Called by vcc-database-tool's ingest path,
 * never by the browser/portal directly (there is no /dba route proxying to this). Takes the
 * already-computed Tier-1 context (metrics + anomalies, as raw JSON text) and returns an
 * advisory {@link Diagnosis} — this process never decides anything, it only reasons and hands
 * the opinion back; vcc-database-tool's authority gate is what actually acts on it.
 */
@RestController
@RequestMapping("/agent")
public class DbaDiagnosisController {

    private final DbaDiagnosisService diagnosisService;

    public DbaDiagnosisController(DbaDiagnosisService diagnosisService) {
        this.diagnosisService = diagnosisService;
    }

    @PostMapping("/dba-diagnose")
    public Diagnosis diagnose(@RequestBody Map<String, Object> context) {
        return diagnosisService.diagnose(context);
    }
}
