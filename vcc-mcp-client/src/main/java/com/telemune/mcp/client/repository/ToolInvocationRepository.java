package com.telemune.mcp.client.repository;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The only class that touches {@code vcc_portal_tool_invocations} (Phase 2 Batch 2).
 *
 * <p>Same availability contract as {@link PortalMetricsRepository}: the table is created by a
 * DBA and the write grant may lag behind, so this never assumes it can write. It probes,
 * caches, logs each transition once, and re-probes so it starts working on its own. A write
 * failure most likely means the datasource moved to {@code vcc_ro}, or to {@code vcc_portal}
 * without the extra table grant — both are named in the warning.
 */
@Repository
public class ToolInvocationRepository {

    private static final Logger logger = LoggerFactory.getLogger(ToolInvocationRepository.class);

    public static final String TABLE = "vcc_portal_tool_invocations";
    private static final long RECHECK_MS = 60_000L;
    private static final int MAX_ROWS = 200;

    private final JdbcTemplate jdbc;

    private volatile boolean available = false;
    private volatile long lastProbeAt = 0L;
    private volatile boolean everLoggedMissing = false;

    public ToolInvocationRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public boolean isAvailable() {
        if (available) return true;
        long now = System.currentTimeMillis();
        if (now - lastProbeAt < RECHECK_MS) return false;
        lastProbeAt = now;
        try {
            Integer n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM information_schema.tables " +
                "WHERE table_schema = DATABASE() AND table_name = ?", Integer.class, TABLE);
            boolean ok = (n != null && n > 0);
            if (ok) {
                available = true;
                logger.info("[TOOL-LOG] table '{}' present — tool invocations are being recorded", TABLE);
            } else if (!everLoggedMissing) {
                everLoggedMissing = true;
                logger.warn("[TOOL-LOG] table '{}' does not exist — tool invocation logging is "
                        + "SKIPPED. Run db/migrations/003_tool_invocations.sql as 'vcc'. "
                        + "Re-checked every {}s; no restart needed.", TABLE, RECHECK_MS / 1000);
            }
            return ok;
        } catch (Exception e) {
            if (!everLoggedMissing) {
                everLoggedMissing = true;
                logger.warn("[TOOL-LOG] cannot probe '{}': {}", TABLE, e.getMessage());
            }
            return false;
        }
    }

    /** Batch-insert one request's invocations. Never throws. */
    public int recordAll(List<Object[]> rows) {
        if (rows.isEmpty() || !isAvailable()) return 0;
        int written = 0;
        for (Object[] r : rows) {
            try {
                jdbc.update("INSERT INTO " + TABLE + " (ts, tool, outcome, ms, detail) "
                          + "VALUES (NOW(), ?, ?, ?, ?)", r[0], r[1], r[2], r[3]);
                written++;
            } catch (Exception e) {
                available = false;
                lastProbeAt = System.currentTimeMillis();
                logger.warn("[TOOL-LOG] failed to write invocation tool={} outcome={}: {} "
                        + "(does the datasource user have INSERT on {}? vcc_ro cannot write.)",
                        r[0], r[1], e.getMessage(), TABLE);
                break;
            }
        }
        return written;
    }

    /** Most recent invocations, newest first. */
    public List<Map<String, Object>> recent(int limit) {
        if (!isAvailable()) return List.of();
        int cap = Math.min(Math.max(limit, 1), MAX_ROWS);
        try {
            return jdbc.queryForList(
                "SELECT ts, tool, outcome, ms, detail FROM " + TABLE +
                " ORDER BY id DESC LIMIT " + cap);
        } catch (Exception e) {
            logger.warn("[TOOL-LOG] recent({}) failed: {}", cap, e.getMessage());
            return List.of();
        }
    }

    /** Counts per outcome over a window, so the panel can show a failure/rejection split. */
    public Map<String, Object> outcomeCounts(int minutes) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (!isAvailable()) return out;
        try {
            for (Map<String, Object> r : jdbc.queryForList(
                    "SELECT outcome, COUNT(*) AS n FROM " + TABLE +
                    " WHERE ts >= NOW() - INTERVAL ? MINUTE GROUP BY outcome ORDER BY n DESC",
                    minutes)) {
                out.put(String.valueOf(r.get("outcome")), r.get("n"));
            }
        } catch (Exception e) {
            logger.warn("[TOOL-LOG] outcomeCounts failed: {}", e.getMessage());
        }
        return out;
    }
}
