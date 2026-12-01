package com.telemune.mcp.client.service;

import io.modelcontextprotocol.client.McpSyncClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Phase 2 Batch 3 — hop 1 of "client ↔ aggregator ↔ tool-server": THIS process's (the
 * agent's) own connection to the MCP aggregator (vcc-mcp-server). Same design and same
 * "reconnect count" caveat as the aggregator's mirror-image
 * {@code com.telemune.mcp.server.service.McpConnectionHealthService} — see that class's
 * javadoc for why the library exposes no real reconnect counter and what "observed" means.
 */
@Service
public class McpConnectionHealthService {

    private static final Logger logger = LoggerFactory.getLogger(McpConnectionHealthService.class);

    private static final long POLL_MS = 30_000L;
    private static final long PING_SLOW_WARN_MS = 5_000L;

    public static final String STATUS_CONNECTED = "CONNECTED";
    public static final String STATUS_DISCONNECTED = "DISCONNECTED";

    private final List<McpSyncClient> clients;
    private final Instant startedAt = Instant.now();

    private final Map<String, ClientState> state = new ConcurrentHashMap<>();

    private static final class ClientState {
        volatile String status = STATUS_DISCONNECTED;
        volatile long lastPingMs = -1;
        volatile String lastError = null;
        final AtomicLong reconnectsObserved = new AtomicLong();
        volatile boolean everHealthy = false;
    }

    public McpConnectionHealthService(List<McpSyncClient> clients) {
        this.clients = clients;
    }

    @Scheduled(fixedRate = POLL_MS, initialDelay = 3_000L)
    public void poll() {
        for (McpSyncClient c : clients) {
            String name = safeName(c);
            ClientState st = state.computeIfAbsent(name, k -> new ClientState());
            long t0 = System.currentTimeMillis();
            boolean healthyNow;
            String err = null;
            try {
                healthyNow = c.isInitialized();
                if (healthyNow) c.ping();
            } catch (Exception e) {
                healthyNow = false;
                err = e.getClass().getSimpleName() + ": " + e.getMessage();
            }
            long pingMs = System.currentTimeMillis() - t0;

            boolean wasHealthy = STATUS_CONNECTED.equals(st.status);
            if (healthyNow && !wasHealthy && st.everHealthy) {
                long n = st.reconnectsObserved.incrementAndGet();
                logger.info("[MCP-HEALTH] '{}' reconnected (observed transition #{})", name, n);
            }
            if (healthyNow) st.everHealthy = true;

            st.status = healthyNow ? STATUS_CONNECTED : STATUS_DISCONNECTED;
            st.lastPingMs = healthyNow ? pingMs : -1;
            st.lastError = err;

            if (!healthyNow) {
                logger.warn("[MCP-HEALTH] '{}' DISCONNECTED: {}", name, err);
            } else if (pingMs > PING_SLOW_WARN_MS) {
                logger.warn("[MCP-HEALTH] '{}' ping slow: {} ms", name, pingMs);
            } else {
                logger.debug("[MCP-HEALTH] '{}' connected, ping={}ms", name, pingMs);
            }
        }
    }

    private static String safeName(McpSyncClient c) {
        try {
            var info = c.getServerInfo();
            return (info != null && info.name() != null) ? info.name() : "unknown";
        } catch (Exception e) {
            return "unknown";
        }
    }

    /** This process's own hop only (client → aggregator). */
    public List<Map<String, Object>> snapshot() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map.Entry<String, ClientState> e : state.entrySet()) {
            ClientState st = e.getValue();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("target", e.getKey());
            m.put("status", st.status);
            m.put("pingMs", st.lastPingMs);
            m.put("reconnectsObserved", st.reconnectsObserved.get());
            m.put("observedSince", startedAt.toString());
            m.put("lastError", st.lastError);
            out.add(m);
        }
        return out;
    }
}
