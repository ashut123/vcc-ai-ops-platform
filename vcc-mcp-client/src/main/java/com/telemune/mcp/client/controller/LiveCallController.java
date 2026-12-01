package com.telemune.mcp.client.controller;

import com.telemune.mcp.client.service.DbMonitorService;
import com.telemune.mcp.client.service.LiveCallService;
import com.telemune.mcp.client.service.LogMonitorService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api")
public class LiveCallController {

    private static final Logger logger = LoggerFactory.getLogger(LiveCallController.class);

    private final LiveCallService liveCallService;
    private final DbMonitorService dbMonitorService;
    private final LogMonitorService logMonitorService;

    public LiveCallController(LiveCallService liveCallService, DbMonitorService dbMonitorService,
                              LogMonitorService logMonitorService) {
        this.liveCallService = liveCallService;
        this.dbMonitorService = dbMonitorService;
        this.logMonitorService = logMonitorService;
    }

    // These three are polled by the dashboard every few seconds, so the per-request line is
    // DEBUG on purpose — at INFO it would add ~17k lines/day per endpoint and drown the log.
    // Anything abnormal (a DB monitor error, a detected alert) is escalated to WARN below so
    // it lands in <service>-error.log regardless of the DEBUG setting.

    // 2026-09-11: multi-site Stage 2 for the direct-DB-poll tiles — "site" now genuinely
    // selects that site's own JdbcTemplate via SiteDataSourceRegistry (site-databases.conf),
    // not just an echoed label. Every site's row can point at the same local DB for now
    // (Stage 1 style) without any code change; swapping a row to a real per-site database is
    // the only change needed to make these numbers actually diverge per site.
    @GetMapping("/live-calls")
    public ResponseEntity<Map<String, Object>> liveCalls(@RequestParam(required = false) String site) {
        String resolvedSite = (site == null || site.isBlank()) ? "expresso" : site.trim();

        // vcc.live-calls.enabled=false in application.properties — report that plainly instead
        // of silently returning stale/zero numbers, same "honest disabled state" convention as
        // FreeSWITCH's NOT_CONFIGURED. The frontend hides/greys the tile rather than showing 0.
        if (!liveCallService.isEnabled()) {
            logger.debug("[API] GET /api/live-calls (site={}) -> disabled via vcc.live-calls.enabled", resolvedSite);
            return ResponseEntity.ok(Map.of(
                "enabled", false,
                "site", resolvedSite,
                "source", "vcc_fwd_call_logs"
            ));
        }

        long lastMinute = liveCallService.getLastMinuteCallCount(resolvedSite);
        long today = liveCallService.getTodayCallCount(resolvedSite);
        long total = liveCallService.getTotalCallCount(resolvedSite);
        logger.debug("[API] GET /api/live-calls (site={}) -> lastMinute={} today={} total={}",
                resolvedSite, lastMinute, today, total);
        return ResponseEntity.ok(Map.of(
            "enabled", true,
            "callsLastMinute", lastMinute,
            "callsToday", today,
            "totalCalls", total,
            "source", "vcc_fwd_call_logs",
            "site", resolvedSite,
            "refreshMs", liveCallService.getFastRefreshMs()
        ));
    }

    @GetMapping("/alerts")
    public ResponseEntity<Map<String, Object>> alerts() {
        Map<String, Object> body = new HashMap<>();
        List<Map<String, Object>> alerts = dbMonitorService.getAlerts();
        String error = dbMonitorService.getError();
        body.put("thresholdSeconds", dbMonitorService.getThresholdSeconds());
        body.put("alerts", alerts);
        body.put("error", error);

        if (error != null) {
            logger.warn("[API] GET /api/alerts -> DB monitor is in error state: {}", error);
        } else if (alerts != null && !alerts.isEmpty()) {
            logger.warn("[API] GET /api/alerts -> {} slow/stuck query(ies) over {}s threshold",
                    alerts.size(), dbMonitorService.getThresholdSeconds());
        } else {
            logger.debug("[API] GET /api/alerts -> no alerts (threshold {}s)",
                    dbMonitorService.getThresholdSeconds());
        }
        return ResponseEntity.ok(body);
    }

    public record ThresholdRequest(int thresholdSeconds) {
    }

    /** Lets the dashboard change the "stuck query" threshold on the fly — no restart needed.
     *  Not persisted across a restart (falls back to the 20s default), same as every other
     *  in-memory dial on this panel. */
    @PostMapping("/alerts/threshold")
    public ResponseEntity<Map<String, Object>> setAlertThreshold(@RequestBody ThresholdRequest req) {
        try {
            dbMonitorService.setThresholdSeconds(req.thresholdSeconds());
            logger.info("[API] POST /api/alerts/threshold -> {}s", req.thresholdSeconds());
            return ResponseEntity.ok(Map.of("thresholdSeconds", dbMonitorService.getThresholdSeconds()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @GetMapping("/log-errors")
    public ResponseEntity<Map<String, Object>> logErrors() {
        Map<String, Object> body = new HashMap<>();
        List<Map<String, Object>> events = logMonitorService.getEvents();
        body.put("logDir", logMonitorService.getLogDir());
        body.put("events", events);
        int n = (events != null) ? events.size() : 0;
        if (n > 0) {
            logger.warn("[API] GET /api/log-errors -> {} error/fatal event(s) found under {}",
                    n, logMonitorService.getLogDir());
        } else {
            logger.debug("[API] GET /api/log-errors -> 0 events under {}",
                    logMonitorService.getLogDir());
        }
        return ResponseEntity.ok(body);
    }
}
