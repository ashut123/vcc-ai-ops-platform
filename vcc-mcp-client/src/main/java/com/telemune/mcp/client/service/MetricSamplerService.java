package com.telemune.mcp.client.service;

import com.telemune.mcp.client.repository.PortalMetricsRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Phase 1 sampling job — writes rows into {@code vcc_portal_metrics}. This is the
 * "replaces Prometheus" piece from CLAUDE.md §4.
 *
 * <h3>Three tiers, set by measured cost (Phase 0 / STATUS.md §7)</h3>
 * <table>
 *   <tr><td>fast (60s)</td><td>cache reads only — 0 extra DB queries</td></tr>
 *   <tr><td>medium (300s)</td><td>cache reads + health snapshot</td></tr>
 *   <tr><td>slow (3600s)</td><td>the expensive ones: 362 ms shard COUNTs,
 *       ~1.8 s unindexed GROUP BY, ~1.7 s unindexed mailbox_log scan</td></tr>
 * </table>
 *
 * <p>The call and slow-query metrics are read from {@link LiveCallService} and
 * {@link DbMonitorService}, which already poll on their own timers. Sampling their caches
 * costs nothing, so the fast tier adds <b>zero</b> load to MySQL — it is pure bookkeeping.
 *
 * <p>Every metric is recorded inside its own try/catch: one failing query must not abort the
 * rest of its tier.
 *
 * <p>Rows are timestamped by the database ({@code NOW()}), not by the JVM — see
 * {@link PortalMetricsRepository#record} for why a Java-side timestamp is shifted by the
 * IST/UTC mismatch in the JDBC URL and silently breaks every window query.
 */
@Service
public class MetricSamplerService {

    private static final Logger logger = LoggerFactory.getLogger(MetricSamplerService.class);

    // ---- metric names. This set is also the whitelist the controller validates against,
    // ---- so an unknown path segment can never reach a query.
    public static final String CALLS_LAST_MINUTE = "calls.last_minute";
    public static final String CALLS_TODAY       = "calls.today";
    public static final String CALLS_TOTAL       = "calls.total";
    public static final String DB_SLOW_QUERIES   = "db.slow_queries";

    public static final String HEALTH_PREFIX     = "health.";
    private static final String[] HEALTH_TARGETS = {
        "vcc-mcp-server", "vcc-database-tool", "mysql", "llm-chat", "freeswitch-esl"
    };

    public static final String SUBSCRIBERS_TOTAL         = "subscribers.total";
    public static final String SUBSCRIBERS_SERVICE_0010  = "subscribers.service.0010";
    public static final String SUBSCRIBERS_SERVICE_0001  = "subscribers.service.0001";
    public static final String SUBSCRIPTION_EVENTS_1H    = "subscriptions.events_last_hour";

    // Phase 2 Batch 2 — safety-net trigger counter. Both CUMULATIVE SINCE PROCESS START (read
    // from AgentLatencyTracker's AtomicLongs), so a restart shows as a drop to zero. A trend
    // chart reading that as "the problem went away" would be wrong.
    public static final String AGENT_REQUESTS_TOTAL      = "agent.requests.total";
    public static final String AGENT_SAFETY_NET_TOTAL    = "agent.safety_net.total";

    /** Immutable registry of everything this sampler can write. */
    public static final Set<String> KNOWN_METRICS;
    static {
        Set<String> s = new LinkedHashSet<>(List.of(
            CALLS_LAST_MINUTE, CALLS_TODAY, CALLS_TOTAL, DB_SLOW_QUERIES,
            SUBSCRIBERS_TOTAL, SUBSCRIBERS_SERVICE_0010, SUBSCRIBERS_SERVICE_0001,
            SUBSCRIPTION_EVENTS_1H, AGENT_REQUESTS_TOTAL, AGENT_SAFETY_NET_TOTAL));
        for (String t : HEALTH_TARGETS) s.add(HEALTH_PREFIX + t);
        KNOWN_METRICS = Set.copyOf(s);
    }

    /** Which tier writes each metric — surfaced by the API so a stale series is explicable. */
    public static final Map<String, String> METRIC_TIER;
    static {
        Map<String, String> m = new LinkedHashMap<>();
        m.put(CALLS_LAST_MINUTE, "fast/60s");
        m.put(CALLS_TODAY, "fast/60s");
        m.put(DB_SLOW_QUERIES, "fast/60s");
        m.put(CALLS_TOTAL, "medium/300s");
        for (String t : HEALTH_TARGETS) m.put(HEALTH_PREFIX + t, "medium/300s");
        m.put(AGENT_REQUESTS_TOTAL, "medium/300s");
        m.put(AGENT_SAFETY_NET_TOTAL, "medium/300s");
        m.put(SUBSCRIBERS_TOTAL, "slow/3600s");
        m.put(SUBSCRIBERS_SERVICE_0010, "slow/3600s");
        m.put(SUBSCRIBERS_SERVICE_0001, "slow/3600s");
        m.put(SUBSCRIPTION_EVENTS_1H, "slow/3600s");
        METRIC_TIER = Map.copyOf(m);
    }

    private static final int SHARDS = 10;
    private static final String SUBS_PREFIX    = "vcc_subscription_master_";
    private static final String MAILBOX_PREFIX = "vcc_mailbox_log_";

    private final PortalMetricsRepository repo;
    private final LiveCallService liveCalls;
    private final DbMonitorService dbMonitor;
    private final ServiceHealthService health;
    private final AgentLatencyTracker latencyTracker;
    private final JdbcTemplate jdbc;

    public MetricSamplerService(PortalMetricsRepository repo,
                               LiveCallService liveCalls,
                               DbMonitorService dbMonitor,
                               ServiceHealthService health,
                               AgentLatencyTracker latencyTracker,
                               JdbcTemplate jdbc) {
        this.repo = repo;
        this.liveCalls = liveCalls;
        this.dbMonitor = dbMonitor;
        this.health = health;
        this.latencyTracker = latencyTracker;
        this.jdbc = jdbc;
    }

    // ------------------------------------------------------------------ fast (60s)

    /**
     * Cache reads only — no query hits MySQL here. Safe to run every minute forever.
     */
    @Scheduled(fixedRateString = "${vcc.metrics.fast-ms:60000}", initialDelay = 15000)
    public void sampleFast() {
        if (!repo.isAvailable()) return;
        int written = 0;

        // 2026-09-11: LiveCallService is now per-site, but vcc_portal_metrics has no site
        // column (metric, value, ts only) — this history sampler intentionally still only
        // records the default site's numbers, separate from the live-tile fix (LiveCallController
        // now reads the real selected site). Adding a site dimension here is a schema change,
        // out of scope for now.
        written += put(CALLS_LAST_MINUTE, (double) liveCalls.getLastMinuteCallCount(null));
        written += put(CALLS_TODAY,       (double) liveCalls.getTodayCallCount(null));

        // Slow-query count from the DB monitor's own 10s poll. If the monitor is itself in an
        // error state its list is empty, which would look like "healthy" — so skip rather
        // than record a misleading zero.
        try {
            if (dbMonitor.getError() == null) {
                List<Map<String, Object>> alerts = dbMonitor.getAlerts();
                written += put(DB_SLOW_QUERIES, alerts == null ? 0.0 : alerts.size());
            } else {
                logger.debug("[METRICS] skipping {} — DB monitor in error state: {}",
                        DB_SLOW_QUERIES, dbMonitor.getError());
            }
        } catch (Exception e) {
            logger.warn("[METRICS] {} failed: {}", DB_SLOW_QUERIES, e.getMessage());
        }

        logger.debug("[METRICS] fast tier wrote {} sample(s)", written);
    }

    // ------------------------------------------------------------------ medium (300s)

    @Scheduled(fixedRateString = "${vcc.metrics.medium-ms:300000}", initialDelay = 30000)
    public void sampleMedium() {
        if (!repo.isAvailable()) return;
        int written = 0;

        // Cheap today (11-row table) but a full COUNT(*) that grows with real traffic —
        // hence 5 minutes rather than 60 seconds.
        written += put(CALLS_TOTAL, (double) liveCalls.getTotalCallCount(null)); // default site — see sampleFast's note

        // Service up/down. This is the series with no alternative source anywhere: nothing
        // else in the system records that a peer was unreachable at 03:00.
        for (String target : HEALTH_TARGETS) {
            Double up = health.upValue(target);
            if (up == null) continue;   // NOT_CONFIGURED / not yet swept — record nothing
            written += put(HEALTH_PREFIX + target, up);
        }

        // Phase 2 Batch 2 — safety-net trigger counter. Cumulative-since-start values read
        // straight from the tracker's AtomicLongs, no extra query.
        written += put(AGENT_REQUESTS_TOTAL, (double) latencyTracker.totalRequestsCumulative());
        written += put(AGENT_SAFETY_NET_TOTAL, (double) latencyTracker.safetyNetFiresCumulative());

        logger.debug("[METRICS] medium tier wrote {} sample(s)", written);
    }

    // ------------------------------------------------------------------ slow (3600s)

    /**
     * The expensive tier. Measured in Phase 0 on an idle DB with a warm cache:
     * total-subscriber COUNTs 362 ms, the per-service GROUP BY ~1.8 s across ten shards,
     * the mailbox_log window ~1.7 s. None of the relevant columns are indexed
     * ({@code SERVICE_TYPE}, {@code REQUEST_DATE}), so these are full scans and will be
     * materially slower under load. Hourly is deliberate.
     */
    @Scheduled(fixedRateString = "${vcc.metrics.slow-ms:3600000}", initialDelay = 60000)
    public void sampleSlow() {
        if (!repo.isAvailable()) return;
        int written = 0;

        written += sampleSubscriberTotal();
        written += sampleSubscribersByService();
        written += sampleSubscriptionEvents();

        logger.debug("[METRICS] slow tier wrote {} sample(s)", written);
    }

    /** Sum of COUNT(*) across the 10 authoritative shards. ~362 ms measured. */
    private int sampleSubscriberTotal() {
        long t0 = System.currentTimeMillis();
        try {
            // The shards are authoritative — NOT the unsharded vcc_subscription_master,
            // which carries ~10.35M generated dummy rows (Phase 0 §3.1).
            StringBuilder sql = new StringBuilder("SELECT ");
            for (int i = 0; i < SHARDS; i++) {
                if (i > 0) sql.append(" + ");
                sql.append("(SELECT COUNT(*) FROM ").append(SUBS_PREFIX).append(i).append(")");
            }
            Long total = jdbc.queryForObject(sql.toString(), Long.class);
            long ms = System.currentTimeMillis() - t0;
            if (total == null) return 0;
            logger.info("[METRICS] {} = {} ({} ms)", SUBSCRIBERS_TOTAL, total, ms);
            return put(SUBSCRIBERS_TOTAL, total.doubleValue());
        } catch (Exception e) {
            logger.warn("[METRICS] {} failed after {} ms: {}", SUBSCRIBERS_TOTAL,
                    System.currentTimeMillis() - t0, e.getMessage());
            return 0;
        }
    }

    /**
     * Active subscribers per service in ONE pass over the shards, not one query per service.
     * SERVICE_TYPE is unindexed, so a second pass would double a ~1.8 s cost for nothing.
     * 0100 (voicenote) is intentionally absent — Phase 0 found zero subscribers, so it would
     * be a permanently flat series. Add it here the moment real data exists.
     */
    private int sampleSubscribersByService() {
        long t0 = System.currentTimeMillis();
        try {
            StringBuilder sql = new StringBuilder(
                "SELECT SERVICE_TYPE, COUNT(*) AS n FROM (");
            for (int i = 0; i < SHARDS; i++) {
                if (i > 0) sql.append(" UNION ALL ");
                sql.append("SELECT SERVICE_TYPE FROM ").append(SUBS_PREFIX).append(i)
                   .append(" WHERE STATUS = 'A'");
            }
            sql.append(") u GROUP BY SERVICE_TYPE");

            List<Map<String, Object>> rows = jdbc.queryForList(sql.toString());
            long ms = System.currentTimeMillis() - t0;

            double v0010 = 0, v0001 = 0;
            for (Map<String, Object> r : rows) {
                String st = String.valueOf(r.get("SERVICE_TYPE"));
                double n = ((Number) r.get("n")).doubleValue();
                if ("0010".equals(st)) v0010 = n;
                else if ("0001".equals(st)) v0001 = n;
            }
            logger.info("[METRICS] active subscribers by service: 0010={} 0001={} ({} ms)",
                    (long) v0010, (long) v0001, ms);

            int w = 0;
            w += put(SUBSCRIBERS_SERVICE_0010, v0010);
            w += put(SUBSCRIBERS_SERVICE_0001, v0001);
            return w;
        } catch (Exception e) {
            logger.warn("[METRICS] subscribers-by-service failed after {} ms: {}",
                    System.currentTimeMillis() - t0, e.getMessage());
            return 0;
        }
    }

    /**
     * Subscribe/unsubscribe events in the last hour across the mailbox_log shards.
     * REQUEST_DATE has NO index (Phase 0 F5), so this is a full scan of ~350k rows per
     * shard — ~1.7 s total measured.
     */
    private int sampleSubscriptionEvents() {
        long t0 = System.currentTimeMillis();
        try {
            StringBuilder sql = new StringBuilder("SELECT ");
            for (int i = 0; i < SHARDS; i++) {
                if (i > 0) sql.append(" + ");
                sql.append("(SELECT COUNT(*) FROM ").append(MAILBOX_PREFIX).append(i)
                   .append(" WHERE REQUEST_DATE >= NOW() - INTERVAL 1 HOUR)");
            }
            Long n = jdbc.queryForObject(sql.toString(), Long.class);
            long ms = System.currentTimeMillis() - t0;
            if (n == null) return 0;
            logger.info("[METRICS] {} = {} ({} ms)", SUBSCRIPTION_EVENTS_1H, n, ms);
            return put(SUBSCRIPTION_EVENTS_1H, n.doubleValue());
        } catch (Exception e) {
            logger.warn("[METRICS] {} failed after {} ms: {}", SUBSCRIPTION_EVENTS_1H,
                    System.currentTimeMillis() - t0, e.getMessage());
            return 0;
        }
    }

    // ------------------------------------------------------------------ helpers

    /**
     * Records one sample, returning 1 on success so callers can count. Never throws.
     * The row is timestamped by the DB (NOW()) — see PortalMetricsRepository#record for why
     * a JVM-side timestamp would be shifted by the IST/UTC mismatch in the JDBC URL.
     */
    private int put(String metric, double value) {
        try {
            return repo.record(metric, value) ? 1 : 0;
        } catch (Exception e) {
            logger.warn("[METRICS] {} write failed: {}", metric, e.getMessage());
            return 0;
        }
    }
}
