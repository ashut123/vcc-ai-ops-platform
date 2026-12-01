package com.telemune.tool.database.dba;

import com.telemune.tool.database.dba.DbaGuardrails.GuardrailResult;
import com.telemune.tool.database.dba.DbaModels.CommandSpec;
import com.telemune.tool.database.dba.DbaModels.MetricsPayload;
import com.telemune.tool.database.dba.DbaStateStore.NodeStateRow;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.Optional;

/**
 * Database dump (DB_DUMP) and operator-authored stored-procedure install (INSTALL_PROCEDURE).
 *
 * <p>DB_DUMP is read-mostly (it only writes a .sql file to the agent host's own disk, never
 * touches the monitored database's data) so it is dispatched immediately, same as
 * COUNT_OLD_ROWS/COUNT_ROWS_WHERE in DbaDiskCleanupController — no pending-approval card. It is
 * still guardrail-checked (always requires an operator — see DbaGuardrails) and fully audited.
 *
 * <p>INSTALL_PROCEDURE is the opposite extreme: it is the one command in this whole system that
 * runs operator-authored SQL text rather than a fixed, parameterized statement, so it ALWAYS
 * creates a pending approval card — never direct-dispatched, never eligible for any
 * auto-execute carve-out in DbaAuthorityGate, same as TRUNCATE_TABLE/SWAP_RETENTION_*.
 */
@RestController
@RequestMapping("/api/dba")
public class DbaDumpController {

    private final DbaStateStore stateStore;
    private final DbaRulesSettings rulesSettings;
    private final DbaAgentDispatcher dispatcher;
    private final DbaAgentRegistry agentRegistry;

    public DbaDumpController(DbaStateStore stateStore, DbaRulesSettings rulesSettings,
                              DbaAgentDispatcher dispatcher, DbaAgentRegistry agentRegistry) {
        this.stateStore = stateStore;
        this.rulesSettings = rulesSettings;
        this.dispatcher = dispatcher;
        this.agentRegistry = agentRegistry;
    }

    public record DumpRequest(String schema, String mode, String table, String ignoreTables,
                               String procedureName, String operator) {
    }

    @PostMapping("/{agentId}/dump")
    public ResponseEntity<Map<String, Object>> dump(@PathVariable String agentId,
                                                       @RequestBody DumpRequest req) {
        Optional<NodeStateRow> state = stateStore.getNodeState(agentId);
        if (state.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("error", "no telemetry for agent '" + agentId + "'"));
        }
        MetricsPayload m = state.get().payload();
        String targetUrl = agentRegistry.urlFor(agentId);
        if (targetUrl == null || targetUrl.isBlank()) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("error", "no AGENT_URL_" + agentId.toUpperCase() + " configured"));
        }

        Map<String, String> params = new java.util.LinkedHashMap<>();
        params.put("schema", req.schema());
        params.put("mode", req.mode() == null ? "FULL" : req.mode());
        if (req.table() != null && !req.table().isBlank()) params.put("table", req.table());
        if (req.ignoreTables() != null && !req.ignoreTables().isBlank()) {
            params.put("ignoreTables", req.ignoreTables());
        }
        if (req.procedureName() != null && !req.procedureName().isBlank()) {
            params.put("procedureName", req.procedureName());
        }
        CommandSpec action = new CommandSpec("DB_DUMP", params, targetUrl);

        GuardrailResult guard = DbaGuardrails.guardrailsPass(m, action, req.operator(), rulesSettings, Map.of());
        if (!guard.pass()) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", guard.reason()));
        }

        DbaCommandSigner.Envelope envelope = DbaCommandSigner.buildEnvelope(
                action.commandType(), action.params(), 60);
        String signature = DbaCommandSigner.sign(envelope, DbaCommandSigner.secretForSite(m.siteId()));
        try {
            DbaAgentDispatcher.DispatchResult result = dispatcher.dispatch(targetUrl, envelope, signature);
            stateStore.audit("DUMP_REQUESTED", m, null, req.operator(), action.commandType(),
                    Map.of("command_id", envelope.commandId(), "result", result.body(), "params", params));
            return ResponseEntity.ok(parseJobId(result.body()));
        } catch (DbaAgentDispatcher.DispatchException e) {
            stateStore.audit("DISPATCH_FAILED", m, null, req.operator(), action.commandType(),
                    Map.of("error", e.getMessage()));
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                    .body(Map.of("error", "agent refused the command: " + e.getMessage()));
        }
    }

    /** Polls an async job (DB_DUMP, DELETE_OLD_ROWS, etc.) on the given agent — thin proxy for
     *  JOB_STATUS, read-only, no guardrail needed (it cannot change anything). */
    @GetMapping("/{agentId}/job-status")
    public ResponseEntity<Map<String, Object>> jobStatus(@PathVariable String agentId,
                                                            @RequestParam String jobId) {
        String targetUrl = agentRegistry.urlFor(agentId);
        if (targetUrl == null || targetUrl.isBlank()) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("error", "no AGENT_URL_" + agentId.toUpperCase() + " configured"));
        }
        DbaCommandSigner.Envelope envelope = DbaCommandSigner.buildEnvelope(
                "JOB_STATUS", Map.of("job_id", jobId), 60);
        Optional<NodeStateRow> state = stateStore.getNodeState(agentId);
        String siteId = state.map(s -> s.payload().siteId()).orElse(agentId);
        String signature = DbaCommandSigner.sign(envelope, DbaCommandSigner.secretForSite(siteId));
        try {
            DbaAgentDispatcher.DispatchResult result = dispatcher.dispatch(targetUrl, envelope, signature);
            return ResponseEntity.ok(parseJobStatus(result.body()));
        } catch (DbaAgentDispatcher.DispatchException e) {
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                    .body(Map.of("error", "agent refused the command: " + e.getMessage()));
        }
    }

    public record ProcedureInstallRequest(String schema, String procedureName, String sql, String operator) {
    }

    @PostMapping("/{agentId}/procedure-install")
    public ResponseEntity<Map<String, Object>> installProcedure(@PathVariable String agentId,
                                                                   @RequestBody ProcedureInstallRequest req) {
        Optional<NodeStateRow> state = stateStore.getNodeState(agentId);
        if (state.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("error", "no telemetry for agent '" + agentId + "'"));
        }
        MetricsPayload m = state.get().payload();
        String targetUrl = agentRegistry.urlFor(agentId);
        if (targetUrl == null || targetUrl.isBlank()) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("error", "no AGENT_URL_" + agentId.toUpperCase() + " configured"));
        }
        Map<String, String> params = new java.util.LinkedHashMap<>();
        params.put("schema", req.schema());
        params.put("procedureName", req.procedureName());
        params.put("sql", req.sql());
        CommandSpec action = new CommandSpec("INSTALL_PROCEDURE", params, targetUrl);

        String actionId = stateStore.createPending(m, action, "CONSOLE_PROCEDURE", null);
        stateStore.audit("PROCEDURE_INSTALL_REQUESTED", m, actionId, req.operator(), action.commandType(),
                Map.of("params", params));
        return ResponseEntity.ok(Map.of("status", "pending", "actionId", actionId));
    }

    /** DB_DUMP's agent response is {"status":"ok","result":"job_id=... state=RUNNING (poll with
     *  JOB_STATUS)"} — unwrap and extract the job_id for the frontend to poll. */
    private Map<String, Object> parseJobId(String raw) {
        String inner = unwrapResult(raw);
        String jobId = null;
        if (inner != null) {
            java.util.regex.Matcher mat = java.util.regex.Pattern.compile("job_id=([^\\s]+)").matcher(inner);
            if (mat.find()) jobId = mat.group(1);
        }
        return Map.of("jobId", jobId == null ? "" : jobId, "raw", inner == null ? "" : inner);
    }

    /** JOB_STATUS's agent response is {"status":"ok","result":"state=SUCCESS detail=..."}. */
    private Map<String, Object> parseJobStatus(String raw) {
        String inner = unwrapResult(raw);
        String jobState = "UNKNOWN";
        String detail = "";
        if (inner != null) {
            java.util.regex.Matcher mat = java.util.regex.Pattern.compile(
                    "state=(\\S+) detail=(.*)", java.util.regex.Pattern.DOTALL).matcher(inner);
            if (mat.find()) {
                jobState = mat.group(1);
                detail = mat.group(2);
            } else {
                detail = inner;
            }
        }
        return Map.of("state", jobState, "detail", detail, "raw", inner == null ? "" : inner);
    }

    private String unwrapResult(String raw) {
        if (raw == null) return null;
        try {
            var mapper = tools.jackson.databind.json.JsonMapper.builder().build();
            var node = mapper.readTree(raw);
            if (node.has("result") && !node.get("result").isNull()) {
                return node.get("result").asString();
            }
        } catch (Exception ignore) {
            // not JSON - fall back to treating raw as the plain string
        }
        return raw;
    }
}
