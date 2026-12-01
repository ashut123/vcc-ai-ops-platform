package com.telemune.mcp.client.repository;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The only class that touches {@code vcc_portal_metrics}. Phase 1 foundation — this table is
 * the self-contained time-series store that replaces Prometheus (CLAUDE.md §4).
 *
 * <p>Availability handling matters here: the table is created by a DBA running
 * {@code db/migrations/001_vcc_portal_metrics.sql}, which may happen while this service is
 * already running. So this class never assumes the table exists — it probes, caches the
 * answer, logs the transition once at each edge, and re-probes periodically so it starts
 * working on its own once the DDL lands. No restart required, and no error spam every 60s
 * during the window before the migration is applied.
 */
@Repository
public class PortalMetricsRepository {

    private static final Logger logger = LoggerFactory.getLogger(PortalMetricsRepository.class);

    public static final String TABLE = "vcc_portal_metrics";

    /** How long a negative availability probe is trusted before re-checking. */
    private static final long RECHECK_MS = 60_000L;

    /** Hard ceiling on rows returned by a history query, whatever the caller asks for. */
    private static final int MAX_HISTORY_ROWS = 2000;

    private final JdbcTemplate jdbc;

    private volatile boolean available = false;
    private volatile long lastProbeAt = 0L;
    private volatile boolean everLoggedMissing = false;

    public PortalMetricsRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * True when the metrics table exists and is queryable. Cached; a false result is
     * re-probed at most once per {@link #RECHECK_MS} so the service self-heals after the
     * migration is applied.
     */
    public boolean isAvailable() {
        if (available) return true;
        long now = System.currentTimeMillis();
        if (now - lastProbeAt < RECHECK_MS) return false;
        lastProbeAt = now;
        try {
            Integer n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM information_schema.tables " +
                "WHERE table_schema = DATABASE() AND table_name = ?", Integer.class, TABLE);
            boolean nowAvailable = (n != null && n > 0);
            if (nowAvailable) {
                available = true;
                logger.info("[METRICS] table '{}' is present — metric sampling is active", TABLE);
            } else if (!everLoggedMissing) {
                everLoggedMissing = true;
                logger.warn("[METRICS] table '{}' does not exist yet — sampling is SKIPPED. "
                        + "Run db/migrations/001_vcc_portal_metrics.sql as the 'vcc' account. "
                        + "This is re-checked every {}s; no restart needed.", TABLE, RECHECK_MS / 1000);
            }
            return nowAvailable;
        } catch (Exception e) {
            if (!everLoggedMissing) {
                everLoggedMissing = true;
                logger.warn("[METRICS] cannot probe for table '{}': {}", TABLE, e.getMessage());
            }
            return false;
        }
    }

    /**
     * Records one sample, timestamped by the DATABASE via {@code NOW()}. Never throws — a
     * metrics write must not be able to break the job that produced it.
     *
     * <p><b>Why NOW() and not a Java timestamp.</b> The JDBC URL sets
     * {@code serverTimezone=UTC} while this MariaDB server actually runs in IST. A
     * {@code java.sql.Timestamp} written from the JVM is therefore shifted by the IST offset
     * (−330 min) on the way in, while {@code NOW()} in a WHERE clause evaluates in the
     * server's own IST wall clock. Mixing the two makes every
     * {@code ts >= NOW() - INTERVAL n MINUTE} window silently match nothing. Letting the DB
     * stamp the row keeps writes and reads on one clock, and matches how LiveCallService and
     * DbMonitorService already query.
     *
     * <p>Consequence: samples inside one tier run differ by milliseconds (seconds for the
     * slow tier, whose queries take a few seconds). That is immaterial at 60s/300s/3600s
     * resolution and is the right trade for not having a timezone bug.
     *
     * @return true if the row was written
     */
    public boolean record(String metric, double value) {
        if (!isAvailable()) return false;
        try {
            jdbc.update("INSERT INTO " + TABLE + " (metric, `value`, ts) VALUES (?, ?, NOW())",
                    metric, value);
            return true;
        } catch (Exception e) {
            // A write failure most likely means the grant is missing (vcc_ro instead of
            // vcc_portal). Surface it clearly, and force a re-probe rather than spinning.
            available = false;
            lastProbeAt = System.currentTimeMillis();
            logger.warn("[METRICS] failed to write metric={} value={}: {} "
                    + "(is the datasource user 'vcc_portal' with INSERT on {}?)",
                    metric, value, e.getMessage(), TABLE);
            return false;
        }
    }

    /** Latest sample for one metric, or null if none recorded yet. */
    public Map<String, Object> latest(String metric) {
        if (!isAvailable()) return null;
        try {
            List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT `value`, ts FROM " + TABLE + " WHERE metric = ? ORDER BY ts DESC LIMIT 1",
                metric);
            return rows.isEmpty() ? null : rows.get(0);
        } catch (Exception e) {
            logger.warn("[METRICS] latest({}) failed: {}", metric, e.getMessage());
            return null;
        }
    }

    /**
     * Time-ordered points for one metric over the last {@code minutes}. Row count is capped
     * at {@link #MAX_HISTORY_ROWS}; callers should surface {@code truncated} to the user
     * rather than silently showing a partial series.
     */
    public List<Map<String, Object>> history(String metric, int minutes, int limit) {
        if (!isAvailable()) return List.of();
        int cap = Math.min(limit <= 0 ? MAX_HISTORY_ROWS : limit, MAX_HISTORY_ROWS);
        try {
            // Oldest-first so a chart can plot straight through without reversing.
            return jdbc.queryForList(
                "SELECT ts, `value` FROM " + TABLE +
                " WHERE metric = ? AND ts >= NOW() - INTERVAL ? MINUTE" +
                " ORDER BY ts ASC LIMIT " + cap,
                metric, minutes);
        } catch (Exception e) {
            logger.warn("[METRICS] history({}, {}m) failed: {}", metric, minutes, e.getMessage());
            return List.of();
        }
    }

    /** Row count for one metric inside a window — used to detect a stalled sampler. */
    public int countSince(String metric, int minutes) {
        if (!isAvailable()) return 0;
        try {
            Integer n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM " + TABLE +
                " WHERE metric = ? AND ts >= NOW() - INTERVAL ? MINUTE",
                Integer.class, metric, minutes);
            return (n != null) ? n : 0;
        } catch (Exception e) {
            return 0;
        }
    }

    /**
     * Latest value plus 24h sample count for every metric present in the table, in two
     * queries rather than two-per-metric. Keyed by metric name.
     */
    public Map<String, Map<String, Object>> summary() {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        if (!isAvailable()) return out;

        try {
            // Latest row per metric. The join on MAX(ts) is served by idx_metric_ts.
            List<Map<String, Object>> latest = jdbc.queryForList(
                "SELECT m.metric, m.`value` AS value, m.ts " +
                "FROM " + TABLE + " m " +
                "JOIN (SELECT metric, MAX(ts) AS mx FROM " + TABLE + " GROUP BY metric) t " +
                "  ON m.metric = t.metric AND m.ts = t.mx " +
                "ORDER BY m.metric");
            for (Map<String, Object> r : latest) {
                String metric = String.valueOf(r.get("metric"));
                // Two samples can share a ts; first one wins, the values are identical.
                if (out.containsKey(metric)) continue;
                Map<String, Object> e = new HashMap<>();
                e.put("latestValue", r.get("value"));
                e.put("latestTs", r.get("ts"));
                e.put("samples24h", 0);
                out.put(metric, e);
            }

            List<Map<String, Object>> counts = jdbc.queryForList(
                "SELECT metric, COUNT(*) AS n FROM " + TABLE +
                " WHERE ts >= NOW() - INTERVAL 24 HOUR GROUP BY metric");
            for (Map<String, Object> r : counts) {
                Map<String, Object> e = out.get(String.valueOf(r.get("metric")));
                if (e != null) e.put("samples24h", r.get("n"));
            }
        } catch (Exception e) {
            logger.warn("[METRICS] summary() failed: {}", e.getMessage());
        }
        return out;
    }

    /** Distinct metric names actually stored — may include retired ones the sampler no longer writes. */
    public List<String> storedMetricNames() {
        if (!isAvailable()) return List.of();
        try {
            return jdbc.queryForList("SELECT DISTINCT metric FROM " + TABLE + " ORDER BY metric",
                    String.class);
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }
}
