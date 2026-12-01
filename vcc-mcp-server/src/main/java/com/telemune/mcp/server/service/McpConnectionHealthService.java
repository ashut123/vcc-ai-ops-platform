package com.telemune.mcp.server.service;

import io.modelcontextprotocol.client.McpSyncClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Phase 2 Batch 3 — hop 2 of "client ↔ aggregator ↔ tool-server" connection health: THIS
 * process's (the aggregator's) own connections to its downstream tool-servers
 * (vcc-database-tool today; vcc-rag-tool / vcc-action-tool when un-paused).
 *
 * <h3>What "reconnect count" means here — read before trusting the number</h3>
 * The MCP client library ({@code io.modelcontextprotocol.client.McpSyncClient}) exposes no
 * reconnect counter and no connection-state listener — checked: its public surface is
 * {@code getServerInfo()}, {@code isInitialized()}, {@code ping()}, {@code closeGracefully()}
 * only. So there is no "true" lifetime reconnect count to report. What this class provides
 * instead is a SELF-OBSERVED count: every {@value #POLL_MS}ms it calls {@code isInitialized()}
 * and times a {@code ping()}; whenever that check goes from failing to healthy, THIS PROCESS
 * increments a counter. A restart resets it to zero and {@code observedSince} says so — the
 * API and every UI label say "observed", never "reconnects" alone, so it is never read as a
 * library-reported fact.
 */
@Service
public class McpConnectionHealthService {

    private static final Logger logger = LoggerFactory.getLogger(McpConnectionHealthService.class);

    private static final long POLL_MS = 30_000L;
    private static final long PING_TIMEOUT_WARN_MS = 5_000L; // just a slow-ping log threshold

    public static final String STATUS_CONNECTED = "CONNECTED";
    public static final String STATUS_DISCONNECTED = "DISCONNECTED";

    private final List<McpSyncClient> clients;
    private final Instant startedAt = Instant.now();

    /** Per-client rolling state, keyed by server name from getServerInfo(). */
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
                if (healthyNow) {
                    c.ping(); // times the round trip; throws if the connection is actually dead
                }
            } catch (Exception e) {
                healthyNow = false;
                err = e.getClass().getSimpleName() + ": " + e.getMessage();
            }
            long pingMs = System.currentTimeMillis() - t0;

            boolean wasHealthy = STATUS_CONNECTED.equals(st.status);
            if (healthyNow && !wasHealthy && st.everHealthy) {
                // Was healthy before, went unhealthy, now healthy again — a real reconnect
                // this process observed. NOT counted on the very first successful check
                // (st.everHealthy guards that), since startup is not a "reconnect".
                long n = st.reconnectsObserved.incrementAndGet();
                logger.info("[MCP-HEALTH] '{}' reconnected (observed transition #{})", name, n);
            }
            if (healthyNow) st.everHealthy = true;

            st.status = healthyNow ? STATUS_CONNECTED : STATUS_DISCONNECTED;
            st.lastPingMs = healthyNow ? pingMs : -1;
            st.lastError = err;

            if (!healthyNow) {
                logger.warn("[MCP-HEALTH] '{}' DISCONNECTED: {}", name, err);
            } else if (pingMs > PING_TIMEOUT_WARN_MS) {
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

    /** Snapshot for the /api/mcp/health endpoint (this process's hop only). */
    public List<Map<String, Object>> snapshot() {
        List<Map<String, Object>> out = new java.util.ArrayList<>();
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
