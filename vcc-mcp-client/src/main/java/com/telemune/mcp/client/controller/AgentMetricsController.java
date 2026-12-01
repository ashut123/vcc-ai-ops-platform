package com.telemune.mcp.client.controller;

import com.telemune.mcp.client.repository.ToolInvocationRepository;
import com.telemune.mcp.client.service.AgentLatencyTracker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Phase 2 — agent observability. {@code GET /api/agent/latency}
 *
 * <p>Returns the three-leg breakdown (LLM-pick / MCP-DB / LLM-phrase) for recent
 * questions, plus p50/p95/max per leg. Served from a bounded in-memory ring in
 * {@link AgentLatencyTracker} — no DB read, so polling it is free.
 *
 * <p>Read-only and additive. The {@code /agent/ask} contract is unchanged.
 */
@RestController
@RequestMapping("/api/agent")
public class AgentMetricsController {

    private static final Logger logger = LoggerFactory.getLogger(AgentMetricsController.class);

    private static final int DEFAULT_LIMIT = 15;

    /** Window for the outcome-count summary shown alongside the invocation list. */
    private static final int TOOLS_WINDOW_MINUTES = 60;

    private final AgentLatencyTracker tracker;
    private final ToolInvocationRepository toolInvocations;

    public AgentMetricsController(AgentLatencyTracker tracker,
                                  ToolInvocationRepository toolInvocations) {
        this.tracker = tracker;
        this.toolInvocations = toolInvocations;
    }

    @GetMapping("/latency")
    public ResponseEntity<Map<String, Object>> latency(
            @RequestParam(defaultValue = "" + DEFAULT_LIMIT) int limit) {

        List<AgentLatencyTracker.Sample> all = tracker.recent();
        int n = Math.max(1, Math.min(limit, all.size() == 0 ? 1 : all.size()));
        List<AgentLatencyTracker.Sample> recent = all.subList(0, Math.min(n, all.size()));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("summary", tracker.summary());
        body.put("recent", recent);

        logger.debug("[API] GET /api/agent/latency -> {} sample(s)", recent.size());
        return ResponseEntity.ok(body);
    }

    /**
     * Phase 2 Batch 2 — {@code GET /api/agent/tools}. Per-@Tool-call invocation log plus an
     * outcome breakdown over the last hour. tableAvailable=false means the DBA migration
     * hasn't been applied yet (or the grant is missing) — the panel should say "not
     * recording", never draw an empty list as though zero tools had run.
     */
    @GetMapping("/tools")
    public ResponseEntity<Map<String, Object>> tools(
            @RequestParam(defaultValue = "" + DEFAULT_LIMIT) int limit) {

        boolean available = toolInvocations.isAvailable();
        List<Map<String, Object>> recent = toolInvocations.recent(limit);
        Map<String, Object> outcomes = toolInvocations.outcomeCounts(TOOLS_WINDOW_MINUTES);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("tableAvailable", available);
        body.put("table", ToolInvocationRepository.TABLE);
        body.put("outcomeCountsWindowMinutes", TOOLS_WINDOW_MINUTES);
        body.put("outcomeCounts", outcomes);
        body.put("recent", recent);
        if (!available) {
            body.put("note", "Tool invocation table not present, or the datasource user lacks "
                    + "INSERT on it — run db/migrations/003_tool_invocations.sql and grant "
                    + "vcc_portal accordingly. Re-checked automatically; no restart needed.");
        }

        logger.debug("[API] GET /api/agent/tools -> tableAvailable={} {} recent, {} outcome bucket(s)",
                available, recent.size(), outcomes.size());
        return ResponseEntity.ok(body);
    }

    /**
     * Phase 2 Batch 3 — {@code GET /api/agent/qa}: recent question/answer/latency, most
     * recent first. Both question and answer are MSISDN-redacted (see AgentLatencyTracker) —
     * this is a list view of everyone's questions, unlike a single ad hoc chat lookup, so
     * CLAUDE.md's masking rule applies here even though the live chat bubble itself does not
     * redact.
     */
    @GetMapping("/qa")
    public ResponseEntity<Map<String, Object>> qa(
            @RequestParam(defaultValue = "" + DEFAULT_LIMIT) int limit) {

        List<AgentLatencyTracker.Sample> all = tracker.recent();
        int n = Math.max(1, Math.min(limit, all.isEmpty() ? 1 : all.size()));
        List<Map<String, Object>> rows = new java.util.ArrayList<>();
        for (AgentLatencyTracker.Sample s : all.subList(0, Math.min(n, all.size()))) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("ts", s.at());
            row.put("question", s.question());
            row.put("answer", s.answer());
            row.put("totalMs", s.totalMs());
            row.put("safetyNet", s.safetyNet());
            row.put("ok", s.ok());
            rows.add(row);
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("recent", rows);
        logger.debug("[API] GET /api/agent/qa -> {} entr{}", rows.size(), rows.size() == 1 ? "y" : "ies");
        return ResponseEntity.ok(body);
    }
}
