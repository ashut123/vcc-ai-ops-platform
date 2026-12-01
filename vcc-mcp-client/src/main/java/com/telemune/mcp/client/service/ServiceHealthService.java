package com.telemune.mcp.client.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Phase 1 service-ping utility behind {@code GET /api/health/services}.
 *
 * <p>Checks run on a timer and the result is cached, so a hanging or blackholed target can
 * never block an HTTP request — the endpoint always answers from the last completed sweep.
 *
 * <p>Deliberate choices, and their limits:
 * <ul>
 *   <li><b>TCP connect, not HTTP GET, for 8090/8091.</b> Neither service has actuator, and
 *       {@code GET /} returns 404 while {@code GET /sse} opens a real Server-Sent-Events
 *       stream that would hang the check. A TCP connect is cheap and unambiguous.</li>
 *   <li><b>A bound port is not a healthy MCP federation.</b> This proves the process is
 *       listening, nothing more. Real federation health — a tool-list round trip and
 *       reconnect counts — is a Phase 2 item and is not claimed here.</li>
 *   <li><b>FreeSWITCH reports NOT_CONFIGURED until a host is set.</b> Phase 0 found ESL
 *       :8021 unreachable and never established the host, so reporting DOWN would imply we
 *       had checked the right box. Set {@code vcc.freeswitch.host} and it starts reporting
 *       UP/DOWN for real — properties only, no code change.</li>
 * </ul>
 */
@Service
public class ServiceHealthService {

    private static final Logger logger = LoggerFactory.getLogger(ServiceHealthService.class);

    public static final String STATUS_UP = "UP";
    public static final String STATUS_DOWN = "DOWN";
    public static final String STATUS_NOT_CONFIGURED = "NOT_CONFIGURED";

    /** Short on purpose: six checks must finish well inside the refresh interval. */
    private static final int TCP_TIMEOUT_MS = 2000;
    private static final Duration HTTP_TIMEOUT = Duration.ofSeconds(3);

    /** Every site the strip should show a row for, even if only some have a real per-site
     *  database wired up in SiteDataSourceRegistry yet — matches the site tabs the frontend
     *  always renders (Expresso / Qcell-SL / Qcell-Gambia). A site not yet in the registry
     *  reports NOT_CONFIGURED rather than silently borrowing another connection (see
     *  mysqlCheck's javadoc for why the earlier "shared fallback" approach was wrong). */
    private static final List<String> KNOWN_SITES = List.of("expresso", "qcellsl", "qcellgambia");

    private final SiteDataSourceRegistry siteDataSources;
    private final HttpClient http;

    private final int selfPort;
    private final String aggregatorHost;
    private final int aggregatorPort;
    private final String dbToolHost;
    private final int dbToolPort;
    private final String llmBaseUrl;
    private final String fsHost;
    private final int fsPort;

    /** Last completed sweep. Replaced atomically so readers never see a half-built list. */
    private final AtomicReference<Snapshot> snapshot =
            new AtomicReference<>(new Snapshot(null, List.of()));

    private record Snapshot(Instant checkedAt, List<Map<String, Object>> services) {}

    public ServiceHealthService(
            SiteDataSourceRegistry siteDataSources,
            @Value("${server.port:8083}") int selfPort,
            @Value("${vcc.health.aggregator.host:localhost}") String aggregatorHost,
            @Value("${vcc.health.aggregator.port:8090}") int aggregatorPort,
            @Value("${vcc.health.database-tool.host:localhost}") String dbToolHost,
            @Value("${vcc.health.database-tool.port:8091}") int dbToolPort,
            @Value("${spring.ai.openai.base-url:}") String llmBaseUrl,
            @Value("${vcc.freeswitch.host:}") String fsHost,
            @Value("${vcc.freeswitch.port:8021}") int fsPort) {
        this.siteDataSources = siteDataSources;
        this.selfPort = selfPort;
        this.aggregatorHost = aggregatorHost;
        this.aggregatorPort = aggregatorPort;
        this.dbToolHost = dbToolHost;
        this.dbToolPort = dbToolPort;
        this.llmBaseUrl = llmBaseUrl;
        this.fsHost = fsHost;
        this.fsPort = fsPort;
        this.http = HttpClient.newBuilder().connectTimeout(HTTP_TIMEOUT).build();
    }

    @Scheduled(fixedRateString = "${vcc.health.refresh-ms:30000}", initialDelay = 2000)
    public void refresh() {
        long t0 = System.currentTimeMillis();
        List<Map<String, Object>> results = new ArrayList<>();

        results.add(selfCheck());
        results.add(tcpCheck("vcc-mcp-server", aggregatorHost, aggregatorPort,
                "MCP aggregator (TCP connect; does not prove federation health)"));
        results.add(tcpCheck("vcc-database-tool", dbToolHost, dbToolPort,
                "MCP tool server (TCP connect)"));
        for (String site : KNOWN_SITES) {
            results.add(mysqlCheck(site));
        }
        results.add(llmChatCheck());
        results.add(freeswitchCheck());

        snapshot.set(new Snapshot(Instant.now(), List.copyOf(results)));

        long ms = System.currentTimeMillis() - t0;
        long down = results.stream().filter(r -> STATUS_DOWN.equals(r.get("status"))).count();
        if (down > 0) {
            // WARN so it lands in <service>-error.log, with the offenders named.
            String names = results.stream()
                    .filter(r -> STATUS_DOWN.equals(r.get("status")))
                    .map(r -> String.valueOf(r.get("name")))
                    .reduce((a, b) -> a + ", " + b).orElse("");
            logger.warn("[HEALTH] sweep in {} ms — {} service(s) DOWN: {}", ms, down, names);
        } else {
            logger.debug("[HEALTH] sweep in {} ms — all checked services UP", ms);
        }
    }

    private Map<String, Object> selfCheck() {
        // If this code is executing, the agent process is up. Recorded so the strip is
        // complete rather than implying the backend was never checked.
        return entry("vcc-mcp-client", "localhost:" + selfPort, STATUS_UP, 0L,
                "this process (implicitly up)");
    }

    private Map<String, Object> tcpCheck(String name, String host, int port, String detail) {
        long t0 = System.currentTimeMillis();
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(host, port), TCP_TIMEOUT_MS);
            return entry(name, host + ":" + port, STATUS_UP, System.currentTimeMillis() - t0, detail);
        } catch (Exception e) {
            return entry(name, host + ":" + port, STATUS_DOWN, System.currentTimeMillis() - t0,
                    e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    /** 2026-09-29: was a single shared check with a hardcoded target ("192.168.1.91:3306")
     *  shown identically for every site — confirmed live on the QCell-SL deployment that this
     *  was actively misleading: once QCell-SL got its own real database wired up (via
     *  SiteDataSourceRegistry/site-databases.conf), the strip showed "mysql UP" even while
     *  viewing Expresso or Qcell-Gambia, which have no real database connection on that box at
     *  all. First attempt fell back to the shared default bean for an unconfigured site — but
     *  that bean had ALSO since been repointed at QCell-SL's real DB (fixing the Live Calls
     *  tile earlier the same day), so the fallback silently reported the SAME database as
     *  healthy under a different site's name, which is worse than the original bug. Now a
     *  site with no registry entry reports NOT_CONFIGURED honestly instead of borrowing
     *  another site's connection. */
    private Map<String, Object> mysqlCheck(String site) {
        JdbcTemplate siteJdbc = siteDataSources.jdbcTemplateFor(site);
        if (siteJdbc == null) {
            Map<String, Object> e = entry("mysql", "(not configured)", STATUS_NOT_CONFIGURED, 0L,
                    "no per-site database configured for '" + site
                            + "' in site-databases.conf yet");
            e.put("site", site);
            return e;
        }
        String targetLabel = hostPortFromJdbcUrl(siteDataSources.jdbcUrlFor(site));
        long t0 = System.currentTimeMillis();
        try {
            siteJdbc.queryForObject("SELECT 1", Integer.class);
            Map<String, Object> e = entry("mysql", targetLabel, STATUS_UP,
                    System.currentTimeMillis() - t0, "SELECT 1 round trip");
            e.put("site", site);
            return e;
        } catch (Exception ex) {
            Map<String, Object> e = entry("mysql", targetLabel, STATUS_DOWN,
                    System.currentTimeMillis() - t0, ex.getMessage());
            e.put("site", site);
            return e;
        }
    }

    /** Pulls "host:port" out of a JDBC URL like "jdbc:mysql://host:port/db?..." for display —
     *  best-effort only, falls back to the raw URL if the expected shape isn't found. */
    private static String hostPortFromJdbcUrl(String jdbcUrl) {
        if (jdbcUrl == null) return "(unknown)";
        try {
            String afterScheme = jdbcUrl.substring(jdbcUrl.indexOf("://") + 3);
            String hostPortAndRest = afterScheme.split("/", 2)[0];
            return hostPortAndRest;
        } catch (Exception e) {
            return jdbcUrl;
        }
    }

    private Map<String, Object> llmChatCheck() {
        // 2026-08-26: sarvamCheck() -> ollamaChatCheck() -> llmChatCheck(). Provider-agnostic
        // name kept on purpose this time — Sarvam (402 insufficient_quota_error), then Ollama
        // (too slow, CPU-only), now OpenAI. Reads spring.ai.openai.base-url; if the provider
        // changes again, only the @Value key needs updating, not this method's name/entry key.
        if (llmBaseUrl == null || llmBaseUrl.isBlank()) {
            return entry("llm-chat", "(not set)", STATUS_NOT_CONFIGURED, 0L,
                    "spring.ai.openai.base-url is empty");
        }
        long t0 = System.currentTimeMillis();
        try {
            // Any HTTP status means the endpoint is reachable. This checks reachability, not
            // that the configured model/API key is actually valid — see vcc-rag-tool's
            // /rag/embedding-health for that deeper check on the embedding side.
            HttpRequest req = HttpRequest.newBuilder(URI.create(llmBaseUrl))
                    .timeout(HTTP_TIMEOUT).GET().build();
            HttpResponse<Void> resp = http.send(req, HttpResponse.BodyHandlers.discarding());
            return entry("llm-chat", llmBaseUrl, STATUS_UP, System.currentTimeMillis() - t0,
                    "HTTP " + resp.statusCode() + " (any response = reachable)");
        } catch (Exception e) {
            return entry("llm-chat", llmBaseUrl, STATUS_DOWN, System.currentTimeMillis() - t0,
                    e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    private Map<String, Object> freeswitchCheck() {
        if (fsHost == null || fsHost.isBlank()) {
            return entry("freeswitch-esl", "(not set)", STATUS_NOT_CONFIGURED, 0L,
                    "set vcc.freeswitch.host to the host that binds ESL :" + fsPort
                    + " — that is the FreeSWITCH box, not necessarily Teleswitch");
        }
        return tcpCheck("freeswitch-esl", fsHost, fsPort, "ESL port reachability only");
    }

    private static Map<String, Object> entry(String name, String target, String status,
                                             long latencyMs, String detail) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("target", target);
        m.put("status", status);
        m.put("latencyMs", latencyMs);
        m.put("detail", detail);
        return m;
    }

    // ------------------------------------------------------------------ readers

    public List<Map<String, Object>> getServices() {
        return snapshot.get().services();
    }

    /** Same list as {@link #getServices()}, except the per-site "mysql" entries are filtered
     *  down to just the requested site — every other entry (vcc-mcp-client, aggregator,
     *  db-tool, llm-chat, freeswitch) is unaffected, since only "mysql" has a per-site
     *  dimension. Falls back to KNOWN_SITES' first entry (expresso) if the requested site
     *  wasn't actually checked (e.g. a typo), same as LiveCallController's default. */
    public List<Map<String, Object>> getServices(String site) {
        String resolved = (site == null || site.isBlank()) ? KNOWN_SITES.get(0) : site.trim();
        List<Map<String, Object>> all = snapshot.get().services();
        List<Map<String, Object>> out = new ArrayList<>();
        boolean matchedAnyMysql = false;
        for (Map<String, Object> s : all) {
            if ("mysql".equals(s.get("name"))) {
                if (resolved.equals(s.get("site"))) {
                    out.add(s);
                    matchedAnyMysql = true;
                }
                continue;
            }
            out.add(s);
        }
        if (!matchedAnyMysql) {
            // Requested site was never checked (unknown site name) — include the default
            // site's entry rather than silently omitting "mysql" from the strip entirely.
            for (Map<String, Object> s : all) {
                if ("mysql".equals(s.get("name")) && KNOWN_SITES.get(0).equals(s.get("site"))) {
                    out.add(s);
                    break;
                }
            }
        }
        return out;
    }

    public Instant getCheckedAt() {
        return snapshot.get().checkedAt();
    }

    /** 1.0 if the named service was UP on the last sweep, 0.0 otherwise. Null if unchecked. */
    public Double upValue(String name) {
        for (Map<String, Object> s : snapshot.get().services()) {
            if (name.equals(s.get("name"))) {
                Object st = s.get("status");
                if (STATUS_NOT_CONFIGURED.equals(st)) return null;  // don't record a fake 0
                return STATUS_UP.equals(st) ? 1.0 : 0.0;
            }
        }
        return null;
    }
}
