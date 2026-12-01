package com.telemune.tool.database.dba;

import com.telemune.tool.database.dba.DbaModels.Anomaly;
import com.telemune.tool.database.dba.DbaModels.CommandSpec;
import com.telemune.tool.database.dba.DbaModels.Diagnosis;
import com.telemune.tool.database.dba.DbaModels.MetricsPayload;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Calls vcc-mcp-client's {@code POST /agent/dba-diagnose} (docs/dba-port-spec.md §6, option 2)
 * — Tier-2 lives there, not here, per the spec's own instruction that vcc-database-tool is a
 * tool server, not an LLM client. This class only does the HTTP round-trip and fails safe
 * (same {@link Diagnosis#unavailable} shape) on anything going wrong — a slow/unreachable
 * vcc-mcp-client must never block or corrupt an ingest cycle, since Tier-1 already carries a
 * safe fallback action for every anomaly.
 */
@Component
public class DbaDiagnosisClient {

    private static final Logger logger = LoggerFactory.getLogger(DbaDiagnosisClient.class);
    // Generous — the remote side itself budgets up to 40s for the LLM call; this must exceed
    // that plus network/queueing overhead, or we'd time out before the remote's own timeout fires.
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(50);

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final ObjectMapper mapper = JsonMapper.builder().build();

    public Diagnosis diagnose(String url, MetricsPayload m, List<Anomaly> anomalies) {
        try {
            Map<String, Object> context = new LinkedHashMap<>();
            context.put("node", Map.of("site_id", m.siteId(), "role", m.nodeRole(), "read_only", m.readOnly()));
            context.put("global_status", Map.of(
                    "threads_running", m.globalStatus().threadsRunning(),
                    "threads_connected", m.globalStatus().threadsConnected(),
                    "questions", m.globalStatus().questions()));
            context.put("replication", m.replication());
            context.put("anomalies", anomalies.stream().map(a -> Map.of(
                    "code", a.code(), "risk", a.risk().name(), "subject", String.valueOf(a.subject()),
                    "summary", a.summary())).toList());

            String body = mapper.writeValueAsString(context);
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(REQUEST_TIMEOUT)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                logger.warn("[DBA-DIAGNOSIS] vcc-mcp-client returned HTTP {}: {}",
                        response.statusCode(), response.body());
                return Diagnosis.unavailable("diagnose endpoint returned HTTP " + response.statusCode());
            }
            return parseDiagnosis(response.body());
        } catch (Exception e) {
            logger.warn("[DBA-DIAGNOSIS] could not reach vcc-mcp-client at {}: {}", url, e.getMessage());
            return Diagnosis.unavailable("vcc-mcp-client unreachable: " + e.getMessage());
        }
    }

    private Diagnosis parseDiagnosis(String json) {
        try {
            JsonNode node = mapper.readTree(json);
            String rootCause = node.path("rootCause").asString("unknown");
            double confidence = node.path("confidence").asDouble(0.0);
            String risk = node.path("risk").asString("HIGH");
            String reasoning = node.path("reasoning").asString("");
            CommandSpec action = null;
            JsonNode actionNode = node.get("recommendedAction");
            if (actionNode != null && !actionNode.isNull()) {
                String commandType = actionNode.path("command_type").asString(null);
                Map<String, String> params = new LinkedHashMap<>();
                JsonNode paramsNode = actionNode.get("params");
                if (paramsNode != null) {
                    paramsNode.properties().forEach(e -> params.put(e.getKey(), e.getValue().asString("")));
                }
                if (commandType != null) action = new CommandSpec(commandType, params);
            }
            return new Diagnosis(rootCause, confidence, risk, reasoning, action);
        } catch (Exception e) {
            logger.warn("[DBA-DIAGNOSIS] unparseable diagnosis response: {} — raw: {}", e.getMessage(), json);
            return Diagnosis.unavailable("unparseable diagnosis response");
        }
    }
}
