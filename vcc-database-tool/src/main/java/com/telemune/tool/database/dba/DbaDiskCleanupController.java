package com.telemune.tool.database.dba;

import com.telemune.tool.database.dba.DbaGuardrails.GuardrailResult;
import com.telemune.tool.database.dba.DbaModels.CommandSpec;
import com.telemune.tool.database.dba.DbaModels.MetricsPayload;
import com.telemune.tool.database.dba.DbaModels.TableSizeInfo;
import com.telemune.tool.database.dba.DbaStateStore.NodeStateRow;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Disk-usage table cleanup: preview and request flows for the DISK CLEANUP dashboard panel,
 * mirroring DbaActionController's console-action / approve pattern. Nothing here ever deletes
 * a row directly - {@code cleanup-preview} only ever dispatches the read-only COUNT_OLD_ROWS
 * agent action, and {@code cleanup-execute} only ever creates a pending approval that still has
 * to go through POST /api/dba/approve and DbaGuardrails, exactly like REPAIR_INNODB_TABLE /
 * REBUILD_REPLICA.
 */
@RestController
@RequestMapping("/api/dba")
public class DbaDiskCleanupController {

    private final DbaStateStore stateStore;
    private final DbaRulesSettings rulesSettings;
    private final DbaAgentDispatcher dispatcher;
    private final DbaAgentRegistry agentRegistry;
    private final ObjectMapper mapper = JsonMapper.builder().build();

    public DbaDiskCleanupController(DbaStateStore stateStore, DbaRulesSettings rulesSettings,
                                     DbaAgentDispatcher dispatcher, DbaAgentRegistry agentRegistry) {
        this.stateStore = stateStore;
        this.rulesSettings = rulesSettings;
        this.dispatcher = dispatcher;
        this.agentRegistry = agentRegistry;
    }

    @GetMapping("/{agentId}/top-tables")
    public ResponseEntity<Map<String, Object>> topTables(@PathVariable String agentId) {
        Optional<NodeStateRow> state = stateStore.getNodeState(agentId);
        if (state.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("error", "no telemetry for agent '" + agentId + "'"));
        }
        MetricsPayload m = state.get().payload();
        List<TableSizeInfo> topTables = m.disk().topTables();
        double usedPct = m.disk().usedPct();
        return ResponseEntity.ok(Map.of(
                "agentId", agentId,
                "usedPct", usedPct,
                "diskHighThresholdPct", rulesSettings.diskHighThresholdPct(),
                "topTables", topTables));
    }

    public record CleanupPreviewRequest(String schema, String table, String dateColumn, int olderThanDays) {
    }

    @PostMapping("/{agentId}/cleanup-preview")
    public ResponseEntity<Map<String, Object>> cleanupPreview(@PathVariable String agentId,
                                                                @RequestBody CleanupPreviewRequest req) {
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
        params.put("table", req.table());
        if (req.dateColumn() != null && !req.dateColumn().isBlank()) {
            params.put("dateColumn", req.dateColumn());
        }
        params.put("olderThanDays", String.valueOf(req.olderThanDays()));
        CommandSpec action = new CommandSpec("COUNT_OLD_ROWS", params, targetUrl);

        // Read-only, but still goes through the same guardrail call as every other dispatched
        // command (it will always pass - COUNT_OLD_ROWS is a READ_ONLY_COMMAND - this just keeps
        // one single code path for "is this command allowed to run").
        GuardrailResult guard = DbaGuardrails.guardrailsPass(m, action, "console", rulesSettings, Map.of());
        if (!guard.pass()) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", guard.reason()));
        }

        DbaCommandSigner.Envelope envelope = DbaCommandSigner.buildEnvelope(
                action.commandType(), action.params(), 60);
        String signature = DbaCommandSigner.sign(envelope, DbaCommandSigner.secretForSite(m.siteId()));
        try {
            DbaAgentDispatcher.DispatchResult result = dispatcher.dispatch(targetUrl, envelope, signature);
            stateStore.audit("CLEANUP_PREVIEW", m, null, "console", action.commandType(),
                    Map.of("command_id", envelope.commandId(), "result", result.body(), "params", params));
            Map<String, Object> parsed = parseCountResult(result.body());
            return ResponseEntity.ok(parsed);
        } catch (DbaAgentDispatcher.DispatchException e) {
            stateStore.audit("DISPATCH_FAILED", m, null, "console", action.commandType(),
                    Map.of("error", e.getMessage()));
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                    .body(Map.of("error", "agent refused the command: " + e.getMessage()));
        }
    }

    public record ConditionPreviewRequest(String schema, String table, String whereClause) {
    }

    /** Same shape as cleanup-preview, for tables with no usable date column (see
     *  countRowsWhere/left_msisdn in DbaLocalAgent) - lets the operator supply their own
     *  condition instead. Still strictly read-only: dispatches COUNT_ROWS_WHERE only. */
    @PostMapping("/{agentId}/cleanup-preview-where")
    public ResponseEntity<Map<String, Object>> cleanupPreviewWhere(@PathVariable String agentId,
                                                                      @RequestBody ConditionPreviewRequest req) {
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
        params.put("table", req.table());
        params.put("whereClause", req.whereClause());
        CommandSpec action = new CommandSpec("COUNT_ROWS_WHERE", params, targetUrl);

        GuardrailResult guard = DbaGuardrails.guardrailsPass(m, action, "console", rulesSettings, Map.of());
        if (!guard.pass()) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", guard.reason()));
        }

        DbaCommandSigner.Envelope envelope = DbaCommandSigner.buildEnvelope(
                action.commandType(), action.params(), 60);
        String signature = DbaCommandSigner.sign(envelope, DbaCommandSigner.secretForSite(m.siteId()));
        try {
            DbaAgentDispatcher.DispatchResult result = dispatcher.dispatch(targetUrl, envelope, signature);
            stateStore.audit("CLEANUP_PREVIEW", m, null, "console", action.commandType(),
                    Map.of("command_id", envelope.commandId(), "result", result.body(), "params", params));
            return ResponseEntity.ok(parseCountResult(result.body()));
        } catch (DbaAgentDispatcher.DispatchException e) {
            stateStore.audit("DISPATCH_FAILED", m, null, "console", action.commandType(),
                    Map.of("error", e.getMessage()));
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                    .body(Map.of("error", "agent refused the command: " + e.getMessage()));
        }
    }

    public record ConditionExecuteRequest(String schema, String table, String whereClause,
                                           long expectedRowCount, String operator) {
    }

    /** Same shape as cleanup-execute, dispatching DELETE_ROWS_WHERE instead of DELETE_OLD_ROWS.
     *  Only ever creates a pending approval - still goes through POST /api/dba/approve and
     *  DbaGuardrails (DELETE_ROWS_WHERE always requires an operator, no whitelist bypass). */
    @PostMapping("/{agentId}/cleanup-execute-where")
    public ResponseEntity<Map<String, Object>> cleanupExecuteWhere(@PathVariable String agentId,
                                                                     @RequestBody ConditionExecuteRequest req) {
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
        params.put("table", req.table());
        params.put("whereClause", req.whereClause());
        params.put("expectedRowCount", String.valueOf(req.expectedRowCount()));
        CommandSpec action = new CommandSpec("DELETE_ROWS_WHERE", params, targetUrl);

        String actionId = stateStore.createPending(m, action, "DISK_HIGH_WITH_CANDIDATES", null);
        stateStore.audit("CLEANUP_REQUESTED", m, actionId, req.operator(), action.commandType(),
                Map.of("params", params));
        return ResponseEntity.ok(Map.of("status", "pending", "actionId", actionId));
    }

    public record SwapPrepareRequest(String schema, String table, String dateColumn, int keepDays,
                                      String operator) {
    }

    /** Step 1/3 of the copy-swap retention rebuild (see DbaLocalAgent.swapRetentionPrepare for the
     *  full design) - built 2026-11-25 as the no-lock, no-data-loss alternative to DELETE_OLD_ROWS
     *  for a huge, unindexed table. Only ever creates a pending approval; the actual CREATE TABLE/
     *  CREATE TRIGGER/bulk-copy only runs after POST /api/dba/approve. */
    @PostMapping("/{agentId}/swap-retention-prepare")
    public ResponseEntity<Map<String, Object>> swapRetentionPrepare(@PathVariable String agentId,
                                                                      @RequestBody SwapPrepareRequest req) {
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
        params.put("table", req.table());
        if (req.dateColumn() != null && !req.dateColumn().isBlank()) {
            params.put("dateColumn", req.dateColumn());
        }
        params.put("keepDays", String.valueOf(req.keepDays()));
        CommandSpec action = new CommandSpec("SWAP_RETENTION_PREPARE", params, targetUrl);

        String actionId = stateStore.createPending(m, action, "SWAP_RETENTION", null);
        stateStore.audit("SWAP_PREPARE_REQUESTED", m, actionId, req.operator(), action.commandType(),
                Map.of("params", params));
        return ResponseEntity.ok(Map.of("status", "pending", "actionId", actionId));
    }

    public record SwapTableRequest(String schema, String table, String operator) {
    }

    /** Step 2/3: the atomic rename swap - only ever creates a pending approval. */
    @PostMapping("/{agentId}/swap-retention-finalize")
    public ResponseEntity<Map<String, Object>> swapRetentionFinalize(@PathVariable String agentId,
                                                                        @RequestBody SwapTableRequest req) {
        return swapTableStep(agentId, req, "SWAP_RETENTION_FINALIZE", "SWAP_FINALIZE_REQUESTED");
    }

    /** Step 3/3: drops the old table - the only irreversible part. Only ever creates a pending
     *  approval; this is deliberately never the same click as FINALIZE. */
    @PostMapping("/{agentId}/swap-retention-drop-old")
    public ResponseEntity<Map<String, Object>> swapRetentionDropOld(@PathVariable String agentId,
                                                                       @RequestBody SwapTableRequest req) {
        return swapTableStep(agentId, req, "SWAP_RETENTION_DROP_OLD", "SWAP_DROP_OLD_REQUESTED");
    }

    private ResponseEntity<Map<String, Object>> swapTableStep(String agentId, SwapTableRequest req,
                                                                 String commandType, String auditEvent) {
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
        params.put("table", req.table());
        CommandSpec action = new CommandSpec(commandType, params, targetUrl);

        String actionId = stateStore.createPending(m, action, "SWAP_RETENTION", null);
        stateStore.audit(auditEvent, m, actionId, req.operator(), action.commandType(),
                Map.of("params", params));
        return ResponseEntity.ok(Map.of("status", "pending", "actionId", actionId));
    }

    public record TruncateExecuteRequest(String schema, String table, String confirmTable, String operator) {
    }

    /** One-click whole-table wipe (TRUNCATE TABLE — no date/WHERE filter, no row-count preview,
     *  since truncate doesn't care how many rows there are). Same pattern as every other execute
     *  endpoint here: only ever creates a pending approval card; the actual TRUNCATE still
     *  requires POST /api/dba/approve, which re-runs DbaGuardrails.guardrailsPass (operator
     *  present AND confirmTable matching the target table, re-checked against this exact request
     *  again at approval time, not just here). */
    @PostMapping("/{agentId}/truncate-execute")
    public ResponseEntity<Map<String, Object>> truncateExecute(@PathVariable String agentId,
                                                                 @RequestBody TruncateExecuteRequest req) {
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
        if (req.table() == null || !req.table().equals(req.confirmTable())) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(Map.of("error", "confirmTable does not match table; retype the exact table name"));
        }
        Map<String, String> params = new java.util.LinkedHashMap<>();
        params.put("schema", req.schema());
        params.put("table", req.table());
        params.put("confirmTable", req.confirmTable());
        CommandSpec action = new CommandSpec("TRUNCATE_TABLE", params, targetUrl);

        GuardrailResult guard = DbaGuardrails.guardrailsPass(m, action, req.operator(), rulesSettings, Map.of());
        if (!guard.pass()) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", guard.reason()));
        }

        String actionId = stateStore.createPending(m, action, "DISK_HIGH_WITH_CANDIDATES", null);
        stateStore.audit("TRUNCATE_REQUESTED", m, actionId, req.operator(), action.commandType(),
                Map.of("params", params));
        return ResponseEntity.ok(Map.of("status", "pending", "actionId", actionId));
    }

    /** The agent's HTTP body is {"status":"ok","result":"dateColumnUsed=created_at; rowCount=1234"}
     *  (or an error shape) - unwrap "result" before parsing the "key=value; key=value" string inside it. */
    private Map<String, Object> parseCountResult(String raw) {
        String inner = raw;
        if (raw != null) {
            try {
                JsonNode node = mapper.readTree(raw);
                if (node.has("result") && !node.get("result").isNull()) {
                    inner = node.get("result").asString();
                }
            } catch (Exception ignore) {
                // not JSON (or no "result" field) - fall back to treating raw as the plain string
            }
        }
        String dateColumnUsed = null;
        long rowCount = 0;
        if (inner != null) {
            for (String part : inner.split(";")) {
                String p = part.trim();
                if (p.startsWith("dateColumnUsed=")) dateColumnUsed = p.substring("dateColumnUsed=".length());
                if (p.startsWith("rowCount=")) {
                    try { rowCount = Long.parseLong(p.substring("rowCount=".length()).trim()); }
                    catch (NumberFormatException ignore) { /* leave 0 */ }
                }
            }
        }
        return Map.of("dateColumnUsed", dateColumnUsed == null ? "" : dateColumnUsed,
                "rowCount", rowCount, "raw", raw == null ? "" : raw);
    }

    public record CleanupExecuteRequest(String schema, String table, String dateColumn,
                                         int olderThanDays, long expectedRowCount, String operator) {
    }

    @PostMapping("/{agentId}/cleanup-execute")
    public ResponseEntity<Map<String, Object>> cleanupExecute(@PathVariable String agentId,
                                                                @RequestBody CleanupExecuteRequest req) {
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
        params.put("table", req.table());
        if (req.dateColumn() != null && !req.dateColumn().isBlank()) {
            params.put("dateColumn", req.dateColumn());
        }
        params.put("olderThanDays", String.valueOf(req.olderThanDays()));
        params.put("expectedRowCount", String.valueOf(req.expectedRowCount()));
        CommandSpec action = new CommandSpec("DELETE_OLD_ROWS", params, targetUrl);

        // This does NOT bypass guardrails/approval - it only creates the pending card. Executing
        // it still requires POST /api/dba/approve, which re-runs DbaGuardrails.guardrailsPass
        // (operator-present-or-whitelisted check for DELETE_OLD_ROWS) at approval time.
        String actionId = stateStore.createPending(m, action, "DISK_HIGH_WITH_CANDIDATES", null);
        stateStore.audit("CLEANUP_REQUESTED", m, actionId, req.operator(), action.commandType(),
                Map.of("params", params));
        return ResponseEntity.ok(Map.of("status", "pending", "actionId", actionId));
    }

    public record ReclaimExecuteRequest(String schema, String table, String operator) {
    }

    /** Requests a disk-space reclaim rebuild (ONLINE_SCHEMA_NOOP - see DbaLocalAgent for why
     *  that name) on a bloated-but-healthy InnoDB table: ALTER TABLE ... ENGINE=InnoDB, which
     *  physically shrinks the file (unlike DELETE_OLD_ROWS, which only frees space WITHIN the
     *  file). Same pattern as cleanup-execute: only creates the pending card, still requires
     *  POST /api/dba/approve and DbaGuardrails (operator present, table still bloated). */
    @PostMapping("/{agentId}/reclaim-execute")
    public ResponseEntity<Map<String, Object>> reclaimExecute(@PathVariable String agentId,
                                                                @RequestBody ReclaimExecuteRequest req) {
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
        params.put("table", req.table());
        CommandSpec action = new CommandSpec("ONLINE_SCHEMA_NOOP", params, targetUrl);

        String actionId = stateStore.createPending(m, action, "TABLE_BLOAT", null);
        stateStore.audit("RECLAIM_REQUESTED", m, actionId, req.operator(), action.commandType(),
                Map.of("params", params));
        return ResponseEntity.ok(Map.of("status", "pending", "actionId", actionId));
    }
}
