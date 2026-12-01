package com.telemune.mcp.client.controller;

import com.telemune.mcp.client.repository.PortalMetricsRepository;
import com.telemune.mcp.client.service.MetricSamplerService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Phase 1 generic metrics endpoint — the pattern every future tile reads from.
 *
 * <pre>
 *   GET /api/metrics                              catalog + latest value per metric
 *   GET /api/metrics/{metric}/latest              single latest sample
 *   GET /api/metrics/{metric}/history?minutes=60  time series, oldest first
 * </pre>
 *
 * <p>{@code {metric}} is validated against {@link MetricSamplerService#KNOWN_METRICS} — a
 * fixed registry, not free text — and is additionally passed as a bind parameter. An unknown
 * name gets 404 rather than reaching a query.
 *
 * <p>Responses always carry {@code metricsTableAvailable}. Until the DBA runs
 * {@code 001_vcc_portal_metrics.sql} that is false and series are empty; a tile should say
 * "not collecting yet" rather than draw a flat zero line, which would be a fabricated metric.
 */
@RestController
@RequestMapping("/api/metrics")
public class MetricsController {

    private static final Logger logger = LoggerFactory.getLogger(MetricsController.class);

    /** Widest window a caller may request: 7 days. */
    private static final int MAX_MINUTES = 7 * 24 * 60;
    private static final int DEFAULT_MINUTES = 60;
    private static final int MAX_POINTS = 2000;

    private final PortalMetricsRepository repo;

    public MetricsController(PortalMetricsRepository repo) {
        this.repo = repo;
    }

    /** Catalog of every metric the sampler knows, with its latest value and tier. */
    @GetMapping
    public ResponseEntity<Map<String, Object>> list() {
        boolean available = repo.isAvailable();
        Map<String, Map<String, Object>> stored = repo.summary();

        List<Map<String, Object>> out = new ArrayList<>();
        for (String metric : MetricSamplerService.KNOWN_METRICS) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("metric", metric);
            row.put("tier", MetricSamplerService.METRIC_TIER.getOrDefault(metric, "unknown"));
            Map<String, Object> s = stored.get(metric);
            row.put("latestValue", s != null ? s.get("latestValue") : null);
            row.put("latestTs",    s != null ? s.get("latestTs") : null);
            row.put("samples24h",  s != null ? s.get("samples24h") : 0);
            out.add(row);
        }

        // Anything present in the table but no longer written by the sampler — e.g. a metric
        // we retired. Listed separately so it is visible rather than silently dropped.
        List<String> orphaned = new ArrayList<>();
        for (String m : stored.keySet()) {
            if (!MetricSamplerService.KNOWN_METRICS.contains(m)) orphaned.add(m);
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("metricsTableAvailable", available);
        body.put("table", PortalMetricsRepository.TABLE);
        body.put("metrics", out);
        if (!orphaned.isEmpty()) body.put("orphanedMetrics", orphaned);
        if (!available) {
            body.put("note", "Metrics table not present — run db/migrations/"
                    + "001_vcc_portal_metrics.sql as the 'vcc' account. Re-checked "
                    + "automatically; no restart needed.");
        }
        logger.debug("[API] GET /api/metrics -> {} known, tableAvailable={}", out.size(), available);
        return ResponseEntity.ok(body);
    }

    @GetMapping("/{metric}/latest")
    public ResponseEntity<Map<String, Object>> latest(@PathVariable String metric) {
        if (!MetricSamplerService.KNOWN_METRICS.contains(metric)) {
            return unknownMetric(metric);
        }
        Map<String, Object> row = repo.latest(metric);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("metric", metric);
        body.put("tier", MetricSamplerService.METRIC_TIER.getOrDefault(metric, "unknown"));
        body.put("metricsTableAvailable", repo.isAvailable());
        body.put("value", row != null ? row.get("value") : null);
        body.put("ts",    row != null ? row.get("ts") : null);
        logger.debug("[API] GET /api/metrics/{}/latest -> {}", metric,
                row != null ? row.get("value") : "no data");
        return ResponseEntity.ok(body);
    }

    @GetMapping("/{metric}/history")
    public ResponseEntity<Map<String, Object>> history(
            @PathVariable String metric,
            @RequestParam(defaultValue = "" + DEFAULT_MINUTES) int minutes) {

        if (!MetricSamplerService.KNOWN_METRICS.contains(metric)) {
            return unknownMetric(metric);
        }
        // Clamp rather than reject: a tile asking for a year of data should get 7 days and be
        // told, not get an error.
        int requested = minutes;
        int window = Math.max(1, Math.min(minutes, MAX_MINUTES));

        List<Map<String, Object>> points = repo.history(metric, window, MAX_POINTS);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("metric", metric);
        body.put("tier", MetricSamplerService.METRIC_TIER.getOrDefault(metric, "unknown"));
        body.put("metricsTableAvailable", repo.isAvailable());
        body.put("minutes", window);
        if (requested != window) body.put("minutesClampedFrom", requested);
        body.put("points", points);
        // Explicit, so a caller never mistakes a capped series for the whole window.
        body.put("truncated", points.size() >= MAX_POINTS);
        logger.debug("[API] GET /api/metrics/{}/history?minutes={} -> {} point(s)",
                metric, window, points.size());
        return ResponseEntity.ok(body);
    }

    private ResponseEntity<Map<String, Object>> unknownMetric(String metric) {
        logger.debug("[API] unknown metric requested: {}", metric);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", "unknown metric");
        body.put("metric", metric);
        body.put("known", MetricSamplerService.KNOWN_METRICS);
        return ResponseEntity.status(404).body(body);
    }
}
