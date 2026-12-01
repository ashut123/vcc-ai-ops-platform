package com.telemune.tool.database.dba;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.FileReader;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Maps {@code agent_id -> command URL}, read from a small config file — same "key|value" shape
 * as vcc-mcp-client's {@code site-databases.conf}/{@code teleswitch-esl.conf}, so master/slave
 * IPs are configured once in a properties-adjacent file instead of OS environment variables
 * (which don't persist across shells/restarts and are awkward to edit).
 *
 * <p>File format, one row per agent:
 * <pre>
 * # agent_id|command_url
 * master91|http://127.0.0.1:9099
 * Telemune|http://127.0.0.1:9100
 * </pre>
 * The URL is whatever's reachable FROM this process — for a remote agent reached through an
 * SSH tunnel (spec §2 invariant 6: the agent binds 127.0.0.1-only), that's the local end of the
 * tunnel, not the agent's real IP.
 *
 * <p>An agent absent from the file falls back to the {@code AGENT_URL_<AGENT_ID>} environment
 * variable (uppercased) for compatibility with the original Python's {@code _resolve_agent_url}
 * — but the file is the primary, recommended mechanism now.
 */
@Component
public class DbaAgentRegistry {

    private static final Logger logger = LoggerFactory.getLogger(DbaAgentRegistry.class);

    @Value("${vcc.dba.agents.config-path:dba-agents.conf}")
    private String configPath;

    private final Map<String, String> agentUrls = new LinkedHashMap<>();

    @PostConstruct
    public void load() {
        java.io.File f = new java.io.File(configPath);
        if (!f.exists()) {
            logger.warn("[DBA] {} not found — no agent URLs configured from file; falling back "
                    + "to AGENT_URL_<AGENT_ID> env vars only.", configPath);
            return;
        }
        try (BufferedReader r = new BufferedReader(new FileReader(f))) {
            String line;
            while ((line = r.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                String[] parts = line.split("\\|", 2);
                if (parts.length != 2) {
                    logger.warn("[DBA] skipping malformed row in {} (expected agent_id|url): {}", configPath, line);
                    continue;
                }
                agentUrls.put(parts[0].trim(), parts[1].trim());
                logger.info("[DBA] configured agent '{}' -> {}", parts[0].trim(), parts[1].trim());
            }
        } catch (IOException e) {
            logger.error("[DBA] failed to read {}: {}", configPath, e.getMessage());
        }
    }

    public String urlFor(String agentId) {
        String fromFile = agentUrls.get(agentId);
        if (fromFile != null) return fromFile;
        return System.getenv("AGENT_URL_" + agentId.toUpperCase());
    }
}
