package com.telemune.mcp.client.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Watches the database for trouble — queries that have been running too long
 * ("stuck"), which usually means a lock wait, a runaway scan, or a hung statement.
 * Polls information_schema.processlist on a timer and caches the findings so the
 * dashboard's Alerts panel can show them without hitting the DB on every page refresh.
 */
@Service
public class DbMonitorService {

    private static final Logger logger = LoggerFactory.getLogger(DbMonitorService.class);

    /** A query running at least this many seconds is treated as stuck/slow. Operator-
     *  configurable from the dashboard (see setThresholdSeconds) — not persisted across a
     *  restart, same as every other in-memory dial on this panel (dry-run, kill switch, etc). */
    private static final int DEFAULT_THRESHOLD_SECONDS = 20;
    private static final int QUERY_PREVIEW_LEN = 200;

    private final JdbcTemplate jdbcTemplate;
    private volatile List<Map<String, Object>> alerts = Collections.emptyList();
    private volatile String error = null;
    private volatile int thresholdSeconds = DEFAULT_THRESHOLD_SECONDS;

    public DbMonitorService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Scheduled(fixedRate = 10000)
    public void poll() {
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT ID, USER, DB, COMMAND, TIME, STATE, INFO " +
                "FROM information_schema.processlist " +
                "WHERE COMMAND NOT IN ('Sleep', 'Daemon') " +
                "  AND INFO IS NOT NULL " +
                "  AND INFO NOT LIKE '%processlist%' " +
                "  AND TIME >= ? " +
                "ORDER BY TIME DESC", thresholdSeconds);

            for (Map<String, Object> r : rows) {
                Object info = r.get("INFO");
                if (info != null) {
                    String q = info.toString().replaceAll("\\s+", " ").trim();
                    if (q.length() > QUERY_PREVIEW_LEN) q = q.substring(0, QUERY_PREVIEW_LEN) + "…";
                    r.put("INFO", q);
                }
            }
            this.alerts = rows;
            this.error = null;
            if (!rows.isEmpty()) {
                logger.warn("DB monitor: {} stuck/slow query(ies) detected", rows.size());
            }
        } catch (Exception e) {
            // e.g. the DB user lacks the PROCESS privilege to see other sessions
            this.error = e.getMessage();
            logger.warn("DB monitor poll failed: {}", e.getMessage());
        }
    }

    public List<Map<String, Object>> getAlerts() {
        return alerts;
    }

    public String getError() {
        return error;
    }

    public int getThresholdSeconds() {
        return thresholdSeconds;
    }

    /** @throws IllegalArgumentException if seconds isn't a sane positive value — a 0 or negative
     *          threshold would flag every single active query, including this very poll. */
    public void setThresholdSeconds(int seconds) {
        if (seconds < 1 || seconds > 3600) {
            throw new IllegalArgumentException("thresholdSeconds must be between 1 and 3600, got " + seconds);
        }
        logger.info("DB monitor: stuck-query threshold changed {}s -> {}s", thresholdSeconds, seconds);
        this.thresholdSeconds = seconds;
    }
}
