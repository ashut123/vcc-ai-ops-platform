package com.telemune.mcp.client.service;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.FileReader;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Per-site database registry for the dashboard tiles' direct-DB-poll path
 * ({@link LiveCallService}) — same shape as {@link TeleswitchEslRegistry} and
 * vcc-mcp-server's sites.conf: "site|jdbcUrl|username|password" rows, one pooled
 * {@link JdbcTemplate} per site.
 *
 * <p>Deliberately separate from the MCP tool-routing used by the chatbot (that one lives in
 * vcc-mcp-server/sites.conf and only ever touches vcc-database-tool over MCP) — this registry
 * is for the tiles that poll the DB directly and must keep working even if the LLM/MCP path
 * is degraded (CLAUDE.md's "dashboard tiles poll the DB/backend directly" split).
 *
 * <p>Stage 1 (see site-databases.conf): every site's row can point at the same local DB while
 * only Expresso/SL/Gambia's own real databases aren't deployed yet — the routing/caching is
 * still genuinely per-site under the hood, just fed the same data for now. Swapping a row's
 * jdbcUrl/username/password to a real site's database is the only change needed later.
 */
@Service
public class SiteDataSourceRegistry {

    private static final Logger logger = LoggerFactory.getLogger(SiteDataSourceRegistry.class);

    @Value("${vcc.site-databases.config-path:site-databases.conf}")
    private String configPath;

    @Value("${vcc.site-databases.max-pool-size:3}")
    private int maxPoolSize;

    private final Map<String, HikariDataSource> dataSources = new LinkedHashMap<>();
    private final Map<String, JdbcTemplate> jdbcTemplates = new LinkedHashMap<>();
    private final Map<String, String> jdbcUrls = new LinkedHashMap<>();

    @PostConstruct
    public void load() {
        java.io.File f = new java.io.File(configPath);
        if (!f.exists()) {
            logger.warn("[SITE-DB] {} not found — no per-site dashboard databases configured. "
                    + "Live-call tiles will report unavailable per site rather than a shared/fake number.",
                    configPath);
            return;
        }
        try (BufferedReader r = new BufferedReader(new FileReader(f))) {
            String line;
            while ((line = r.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                String[] parts = line.split("\\|", 4);
                if (parts.length != 4) {
                    logger.warn("[SITE-DB] skipping malformed row (expected site|jdbcUrl|username|password): {}",
                            line.replaceAll("\\|[^|]*$", "|<redacted>")); // never log the password
                    continue;
                }
                String site = parts[0].trim();
                String jdbcUrl = parts[1].trim();
                String username = parts[2].trim();
                String password = parts[3].trim();

                HikariConfig hc = new HikariConfig();
                hc.setJdbcUrl(jdbcUrl);
                hc.setUsername(username);
                hc.setPassword(password);
                hc.setPoolName("site-db-" + site);
                // One small pool per site — tiles poll every 5-30s, not per-request traffic.
                // Configurable via vcc.site-databases.max-pool-size (default 3) so this can be
                // tuned without a rebuild, same as the standard spring.datasource.hikari.*
                // properties for the other two pools in this stack.
                hc.setMaximumPoolSize(maxPoolSize);
                HikariDataSource ds = new HikariDataSource(hc);

                dataSources.put(site, ds);
                jdbcTemplates.put(site, new JdbcTemplate(ds));
                jdbcUrls.put(site, jdbcUrl);
                logger.info("[SITE-DB] configured site '{}' -> {}", site, jdbcUrl);
            }
        } catch (IOException e) {
            logger.error("[SITE-DB] failed to read {}: {}", configPath, e.getMessage());
        }
    }

    @PreDestroy
    public void shutdown() {
        dataSources.values().forEach(HikariDataSource::close);
    }

    /** Null (not a fallback JdbcTemplate) if this exact site name was never in the config
     *  file — callers must treat "unknown site" as its own distinct state, never silently
     *  reuse another site's connection. */
    public JdbcTemplate jdbcTemplateFor(String site) {
        return jdbcTemplates.get(site);
    }

    public java.util.Set<String> configuredSites() {
        return jdbcTemplates.keySet();
    }

    /** The raw jdbcUrl configured for this site, or null if unconfigured — used by
     *  ServiceHealthService to report the REAL per-site DB target instead of a shared,
     *  hardcoded address that was misleading once a site got its own real database wired up. */
    public String jdbcUrlFor(String site) {
        return jdbcUrls.get(site);
    }
}
