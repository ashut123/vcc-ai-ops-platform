package com.telemune.mcp.client.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Fast path for the Live Calls dashboard tiles — polls vcc_fwd_call_logs directly on a timer,
 * bypassing the LLM/MCP entirely, so the dashboard can refresh every few seconds without an
 * LLM round-trip.
 *
 * <p>Per-site since 2026-09-11: one set of counters per site, each refreshed against that
 * site's own {@link JdbcTemplate} from {@link SiteDataSourceRegistry} — genuinely independent
 * polling per site, not one shared count relabelled. Every configured site's row in
 * site-databases.conf can point at the same local DB for now (Stage 1) without changing this
 * class at all; swapping a site's row to its own real database is the only change needed to
 * make its numbers genuinely diverge from the others.
 */
@Service
public class LiveCallService {

    private static final Logger logger = LoggerFactory.getLogger(LiveCallService.class);

    private static final String DEFAULT_SITE = "expresso";

    private static final class SiteCounts {
        final AtomicLong lastMinute = new AtomicLong(0);
        final AtomicLong today = new AtomicLong(0);
        final AtomicLong total = new AtomicLong(0);
    }

    private final SiteDataSourceRegistry siteDataSources;
    private final Map<String, SiteCounts> countsBySite = new LinkedHashMap<>();

    // Configurable so an operator can turn this feature off entirely (no DB load at all from
    // it) or retune its cadence without a rebuild — just edit application.properties and
    // restart. The frontend reads fastRefreshMs/enabled back via /api/live-calls so its own
    // poll interval and "disabled" state follow this config, not a separate hardcoded value.
    @Value("${vcc.live-calls.enabled:true}")
    private boolean enabled;

    @Value("${vcc.live-calls.fast-refresh-ms:5000}")
    private long fastRefreshMs;

    @Value("${vcc.live-calls.slow-refresh-ms:30000}")
    private long slowRefreshMs;

    public LiveCallService(SiteDataSourceRegistry siteDataSources) {
        this.siteDataSources = siteDataSources;
        for (String site : siteDataSources.configuredSites()) {
            countsBySite.put(site, new SiteCounts());
        }
        refresh();
        refreshTotals();
    }

    public boolean isEnabled() {
        return enabled;
    }

    public long getFastRefreshMs() {
        return fastRefreshMs;
    }

    public long getSlowRefreshMs() {
        return slowRefreshMs;
    }

    /** Fast query (uses the CALL_TIME index) — safe to run often, once per configured site.
     *  fixedRateString (not fixedRate) so vcc.live-calls.fast-refresh-ms is read from
     *  properties, not a compiled-in constant. The scheduler itself can't be told to skip a
     *  disabled feature at a fixed cadence, so the check happens inside instead — cheap when
     *  disabled (one boolean read, no query). */
    @Scheduled(fixedRateString = "${vcc.live-calls.fast-refresh-ms:5000}")
    public void refresh() {
        if (!enabled) return;
        for (Map.Entry<String, SiteCounts> e : countsBySite.entrySet()) {
            String site = e.getKey();
            JdbcTemplate jdbc = siteDataSources.jdbcTemplateFor(site);
            if (jdbc == null) continue; // configured-site list is built from the same registry, but guard anyway
            try {
                Long count = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM vcc_fwd_call_logs WHERE CALL_TIME >= NOW() - INTERVAL 1 MINUTE", Long.class);
                e.getValue().lastMinute.set(count != null ? count : 0);
            } catch (Exception ex) {
                logger.warn("[{}] could not refresh live call count: {}", site, ex.getMessage());
            }
        }
    }

    /**
     * Total (all-time) and today's counts, per site. COUNT(*) over the whole table can be
     * heavy on a large production table, so this runs on a slower cadence than the per-minute
     * query.
     */
    @Scheduled(fixedRateString = "${vcc.live-calls.slow-refresh-ms:30000}")
    public void refreshTotals() {
        if (!enabled) return;
        for (Map.Entry<String, SiteCounts> e : countsBySite.entrySet()) {
            String site = e.getKey();
            JdbcTemplate jdbc = siteDataSources.jdbcTemplateFor(site);
            if (jdbc == null) continue;
            try {
                Long total = jdbc.queryForObject("SELECT COUNT(*) FROM vcc_fwd_call_logs", Long.class);
                e.getValue().total.set(total != null ? total : 0);
            } catch (Exception ex) {
                logger.warn("[{}] could not refresh total call count: {}", site, ex.getMessage());
            }
            try {
                Long today = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM vcc_fwd_call_logs WHERE CALL_TIME >= CURDATE()", Long.class);
                e.getValue().today.set(today != null ? today : 0);
            } catch (Exception ex) {
                logger.warn("[{}] could not refresh today's call count: {}", site, ex.getMessage());
            }
        }
    }

    /** Falls back to DEFAULT_SITE for an unknown/blank site, same convention as
     *  AgentService.toolsForSite — an unrecognized site never silently returns zero. */
    private SiteCounts resolve(String site) {
        String key = (site == null || site.isBlank()) ? DEFAULT_SITE : site.trim();
        SiteCounts counts = countsBySite.get(key);
        if (counts != null) return counts;
        if (!DEFAULT_SITE.equals(key)) {
            logger.warn("[LIVE-CALLS] site '{}' not configured in site-databases.conf — falling back to '{}'",
                    site, DEFAULT_SITE);
            return countsBySite.get(DEFAULT_SITE);
        }
        return null;
    }

    public long getLastMinuteCallCount(String site) {
        SiteCounts c = resolve(site);
        return c != null ? c.lastMinute.get() : 0;
    }

    public long getTodayCallCount(String site) {
        SiteCounts c = resolve(site);
        return c != null ? c.today.get() : 0;
    }

    public long getTotalCallCount(String site) {
        SiteCounts c = resolve(site);
        return c != null ? c.total.get() : 0;
    }
}
