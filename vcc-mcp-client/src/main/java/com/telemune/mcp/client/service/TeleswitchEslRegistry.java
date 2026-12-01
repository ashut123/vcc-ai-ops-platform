package com.telemune.mcp.client.service;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.FileReader;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Multi-site registry of {@link TeleswitchEslConnection}s — one per site, read from a small
 * config file, same shape as vcc-mcp-server's sites.conf: "site|host|port|password" rows.
 *
 * <p>A site simply absent from the file is reported NOT_CONFIGURED, never a fabricated
 * "connected" or a made-up channel count — same rule CLAUDE.md already applies to the
 * FreeSWITCH TCP health check this extends.
 */
@Service
public class TeleswitchEslRegistry {

    private static final Logger logger = LoggerFactory.getLogger(TeleswitchEslRegistry.class);

    @Value("${vcc.teleswitch.esl.config-path:teleswitch-esl.conf}")
    private String configPath;

    private final Map<String, TeleswitchEslConnection> connections = new LinkedHashMap<>();

    @PostConstruct
    public void loadAndConnect() {
        java.io.File f = new java.io.File(configPath);
        if (!f.exists()) {
            logger.info("[ESL] {} not found — no Teleswitch connections configured. "
                    + "Every site will report NOT_CONFIGURED, not a fake value.", configPath);
            return;
        }
        try (BufferedReader r = new BufferedReader(new FileReader(f))) {
            String line;
            while ((line = r.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                String[] parts = line.split("\\|", 4);
                if (parts.length != 4) {
                    logger.warn("[ESL] skipping malformed sites row (expected site|host|port|password): {}",
                            line.replaceAll("\\|[^|]*$", "|<redacted>")); // never log the password
                    continue;
                }
                String site = parts[0].trim();
                String host = parts[1].trim();
                int port;
                try {
                    port = Integer.parseInt(parts[2].trim());
                } catch (NumberFormatException e) {
                    logger.warn("[ESL] skipping row for site '{}': invalid port '{}'", site, parts[2]);
                    continue;
                }
                String password = parts[3].trim();
                TeleswitchEslConnection conn = new TeleswitchEslConnection(site, host, port, password);
                connections.put(site, conn);
                conn.start();
                logger.info("[ESL] starting connection for site '{}' -> {}:{}", site, host, port);
            }
        } catch (IOException e) {
            logger.error("[ESL] failed to read {}: {}", configPath, e.getMessage());
        }
    }

    @PreDestroy
    public void shutdown() {
        connections.values().forEach(TeleswitchEslConnection::stop);
    }

    /** Same rolling-window reset shape as the existing DB-based calls-per-minute counters —
     *  a periodic reset, not a sliding window; matches what a dashboard tile actually needs. */
    @Scheduled(fixedRate = 60000)
    public void resetWindows() {
        connections.values().forEach(TeleswitchEslConnection::resetWindow);
    }

    /** Returns null (not a fabricated "not configured" entry) if this exact site name was
     *  never in the config file — callers distinguish "unknown site" from "known site, down". */
    public Map<String, Object> statusFor(String site) {
        TeleswitchEslConnection conn = connections.get(site);
        if (conn == null) return null;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("site", site);
        m.put("connected", conn.isConnected());
        m.put("liveChannelCount", conn.getLiveChannelCount());
        m.put("callsThisMinute", conn.getCallsThisWindow());
        if (!conn.isConnected()) m.put("error", conn.getLastError());
        return m;
    }

    public boolean hasSite(String site) {
        return connections.containsKey(site);
    }
}
