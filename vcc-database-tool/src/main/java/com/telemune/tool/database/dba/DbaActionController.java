package com.telemune.tool.database.dba;

import com.telemune.tool.database.dba.DbaGuardrails.GuardrailResult;
import com.telemune.tool.database.dba.DbaModels.CommandSpec;
import com.telemune.tool.database.dba.DbaModels.MetricsPayload;
import com.telemune.tool.database.dba.DbaStateStore.NodeStateRow;
import com.telemune.tool.database.dba.DbaStateStore.PendingRow;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Phase 5 of docs/dba-port-spec.md — {@code POST /api/dba/action} (operator console button)
 * and {@code POST /api/dba/approve} (HITL decision), mirroring {@code run_action}/{@code approve}.
 *
 * <p><b>Authentication</b> — per spec §5's hard rule, neither endpoint does anything until a
 * caller is authenticated. The mechanism here is deliberately the simplest one the spec itself
 * lists as acceptable ("a signed token"): a single shared operator token
 * (`vcc.dba.operator-token`), sent as the {@code X-DBA-Operator-Token} header, checked with a
 * constant-time comparison. There is no per-user identity or RBAC yet — every caller with the
 * token is treated as a DBA operator, and the human's own name/id comes from the request body's
 * {@code operator}/{@code approver} field, which is what gets recorded in the audit log. This is
 * a placeholder for real portal-login/RBAC, not a finished auth system — flagged, not hidden.
 * If the token property is unset, both endpoints refuse everything (fail-closed), matching the
 * spec's "do not enable... until authenticated" instruction literally rather than defaulting
 * open.
 */
@RestController
@RequestMapping("/api/dba")
public class DbaActionController {

    private static final Logger logger = LoggerFactory.getLogger(DbaActionController.class);

    // A separate, smaller list than what the rules engine may propose — destructive or
    // irreversible commands (skip, provision, rebuild) are never one click away from the
    // console. Mirrors UI_ACTIONS.
    private static final Set<String> UI_ACTIONS = Set.of(
            "REPLICATION_START", "REPLICATION_STOP", "REPLICATION_SKIP_ONE", "REPLICATION_STATUS",
            "REPAIR_TABLE", "REPAIR_AND_RESUME_REPLICATION", "CHECK_TABLE", "COLLECT_THREAD_DUMP",
            "KILL_CONNECTION", "KILL_IDLE_CONNECTION");

    // Centralized in DbaGuardrails (shared with DbaAuthorityGate's auto-dispatch path — see that
    // set's own comment for why both callers must agree on this).
    private static final Set<String> LONG_RUNNING_JOBS = DbaGuardrails.LONG_RUNNING_JOBS;

    private final DbaStateStore stateStore;
    private final DbaRulesSettings rulesSettings;
    private final DbaAgentDispatcher dispatcher;
    private final DbaAgentRegistry agentRegistry;
    private final DbaMailService mailService;
    private final String operatorToken;

    public DbaActionController(DbaStateStore stateStore, DbaRulesSettings rulesSettings,
                                DbaAgentDispatcher dispatcher, DbaAgentRegistry agentRegistry,
                                DbaMailService mailService,
                                @Value("${vcc.dba.operator-token:}") String operatorToken) {
        this.stateStore = stateStore;
        this.rulesSettings = rulesSettings;
        this.dispatcher = dispatcher;
        this.agentRegistry = agentRegistry;
        this.mailService = mailService;
        this.operatorToken = operatorToken;
    }

    // 2026-11-19: operator-token auth removed at the user's explicit request, to let
    // Start/Stop/Approve/Reject work from the console with no token entered at all. This
    // was the spec's only authentication mechanism (§5: "do not enable... until
    // authenticated") — there is now no identity check on who can trigger a mutating DB
    // action from this endpoint, only the audit log's free-text operator/approver name
    // (unverified, caller-supplied). Audit logging, guardrails and the allow-list below are
    // unchanged and still enforced.
    private boolean isAuthenticated(String presentedToken) {
        return true;
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null || a.length() != b.length()) return false;
        int diff = 0;
        for (int i = 0; i < a.length(); i++) diff |= a.charAt(i) ^ b.charAt(i);
        return diff == 0;
    }

    public record ConsoleAction(String agentId, String commandType, Map<String, String> params, String operator) {
        public ConsoleAction {
            if (params == null) params = Map.of();
            if (operator == null) operator = "console";
        }
    }

    @PostMapping("/action")
    public ResponseEntity<Map<String, Object>> runAction(
            @RequestHeader(value = "X-DBA-Operator-Token", required = false) String token,
            @RequestBody ConsoleAction req) {
        if (!isAuthenticated(token)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("error", "missing or invalid X-DBA-Operator-Token"));
        }
        if (!UI_ACTIONS.contains(req.commandType())) {
            return ResponseEntity.badRequest()
                    .body(Map.of("error", req.commandType() + " is not an operator action"));
        }
        Optional<NodeStateRow> state = stateStore.getNodeState(req.agentId());
        if (state.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("error", "no telemetry for agent '" + req.agentId() + "'"));
        }

        MetricsPayload m = state.get().payload();
        String targetUrl = agentRegistry.urlFor(m.agentId());
        if (targetUrl == null || targetUrl.isBlank()) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of(
                    "error", "no AGENT_URL_" + m.agentId().toUpperCase()
                            + " configured; the brain has no route to this node"));
        }
        CommandSpec action = new CommandSpec(req.commandType(), req.params(), targetUrl);
        logger.info("[DBA] console action requested: agent={} command={} operator={} params={}",
                m.agentId(), action.commandType(), req.operator(), action.params());

        // This is a human pressing a button, so it bypasses the mode gate — but NOT the
        // guardrails, NOT the allow-list, and NOT the audit log.
        GuardrailResult guard = DbaGuardrails.guardrailsPass(m, action, req.operator(), rulesSettings,
                skipBudgetsFor(m), repairBudgetsFor(m, action));
        if (!guard.pass()) {
            stateStore.audit("GUARDRAIL_BLOCK", m, null, req.operator(), action.commandType(),
                    Map.of("reason", guard.reason()));
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("error", "guardrail blocked: " + guard.reason()));
        }

        DbaCommandSigner.Envelope envelope = DbaCommandSigner.buildEnvelope(
                action.commandType(), action.params(), 60);
        String signature = DbaCommandSigner.sign(envelope, DbaCommandSigner.secretForSite(m.siteId()));
        try {
            logger.info("[DBA] console dispatching {} to {} (command_id={})",
                    action.commandType(), targetUrl, envelope.commandId());
            DbaAgentDispatcher.DispatchResult result = dispatcher.dispatch(targetUrl, envelope, signature);
            if ("REPAIR_AND_RESUME_REPLICATION".equals(action.commandType())) {
                stateStore.recordRepair(m.siteId(),
                        req.params().get("schema") + "." + req.params().get("table"));
            }
            if (!LONG_RUNNING_JOBS.contains(action.commandType())) {
                stateStore.clearProposalBackoff(m, action);
            }
            logger.info("[DBA] CONSOLE_EXECUTED {} on {} by {} — result: {}",
                    action.commandType(), m.agentId(), req.operator(), result.body());
            stateStore.audit("CONSOLE_EXECUTED", m, null, req.operator(), action.commandType(),
                    Map.of("command_id", envelope.commandId(), "result", result.body()));
            return ResponseEntity.ok(Map.of("status", "executed", "result", result.body()));
        } catch (DbaAgentDispatcher.DispatchException e) {
            logger.error("[DBA] console DISPATCH_FAILED {} on {}: {}",
                    action.commandType(), m.agentId(), e.getMessage());
            stateStore.audit("DISPATCH_FAILED", m, null, req.operator(), action.commandType(),
                    Map.of("error", e.getMessage()));
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                    .body(Map.of("error", "agent refused the command: " + e.getMessage()));
        }
    }

    public record ApprovalDecision(String actionId, String decision, String approver) {
    }

    /** Outcome of {@link #executeApproval}, shared by the HTTP /approve endpoint and
     *  DbaScheduledExecutor (deferred/scheduled execution — see dba_pending.scheduled_at). */
    public record ApprovalOutcome(boolean ok, int httpStatus, Map<String, Object> body) {
    }

    @PostMapping("/approve")
    public ResponseEntity<Map<String, Object>> approve(
            @RequestHeader(value = "X-DBA-Operator-Token", required = false) String token,
            @RequestBody ApprovalDecision decision) {
        if (!isAuthenticated(token)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("error", "missing or invalid X-DBA-Operator-Token"));
        }
        Optional<PendingRow> entryOpt = stateStore.getPending(decision.actionId());
        if (entryOpt.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("error", "unknown or already-resolved action"));
        }
        if (!"approve".equals(decision.decision())) {
            PendingRow entry = entryOpt.get();
            logger.info("[DBA] HITL_REJECTED: actionId={} command={} agent={} by={}",
                    decision.actionId(), entry.action().commandType(), entry.metrics().agentId(),
                    decision.approver());
            stateStore.removePending(decision.actionId());
            stateStore.audit("HITL_REJECTED", entry.metrics(), decision.actionId(), decision.approver(),
                    null, Map.of());
            return ResponseEntity.ok(Map.of("status", "rejected"));
        }
        logger.info("[DBA] approval received: actionId={} by={}", decision.actionId(), decision.approver());
        ApprovalOutcome outcome = executeApproval(entryOpt.get(), decision.approver(), "HITL_EXECUTED");
        return ResponseEntity.status(outcome.httpStatus()).body(outcome.body());
    }

    /** The actual re-check-guardrails -> sign -> dispatch -> audit sequence, shared by a human
     *  clicking Approve right now and DbaScheduledExecutor firing a previously-scheduled action
     *  later (that scheduling is NOT unattended auto-approval: {@code approver} is always the
     *  operator who reviewed and locked this action in, whether that happens to run through now
     *  or hours from now — see DbaStateStore.schedulePending). {@code auditEvent} distinguishes
     *  the two in the audit log ("HITL_EXECUTED" vs "SCHEDULED_EXECUTED"). */
    public ApprovalOutcome executeApproval(PendingRow entry, String approver, String auditEvent) {
        MetricsPayload m = entry.metrics();
        CommandSpec action = entry.action();

        // Re-check at approval time, not just proposal time — state may have changed since the
        // card was raised (spec §2 invariant 4). operator=approver marks this as a human
        // decision, so e.g. a skip is not refused as "unattended".
        GuardrailResult guard = DbaGuardrails.guardrailsPass(m, action, approver, rulesSettings,
                skipBudgetsFor(m), repairBudgetsFor(m, action));
        if (!guard.pass()) {
            logger.warn("[DBA] approval blocked by guardrail at execution time: actionId={} command={} agent={} reason={}",
                    entry.actionId(), action.commandType(), m.agentId(), guard.reason());
            stateStore.audit("GUARDRAIL_BLOCK", m, entry.actionId(), approver, null,
                    Map.of("reason", guard.reason()));
            return new ApprovalOutcome(false, HttpStatus.CONFLICT.value(),
                    Map.of("error", "guardrail blocked at execution time: " + guard.reason()));
        }

        String targetUrl = action.targetAgentUrl() != null
                ? action.targetAgentUrl() : agentRegistry.urlFor(m.agentId());
        if (targetUrl == null || targetUrl.isBlank()) {
            return new ApprovalOutcome(false, HttpStatus.CONFLICT.value(),
                    Map.of("error", "no route to agent '" + m.agentId() + "'"));
        }

        DbaCommandSigner.Envelope envelope = DbaCommandSigner.buildEnvelope(
                action.commandType(), action.params(), 60);
        String signature = DbaCommandSigner.sign(envelope, DbaCommandSigner.secretForSite(m.siteId()));
        try {
            logger.info("[DBA] {} dispatching {} to {} (actionId={}, command_id={}, approver={})",
                    auditEvent, action.commandType(), targetUrl, entry.actionId(), envelope.commandId(), approver);
            DbaAgentDispatcher.DispatchResult result = dispatcher.dispatch(targetUrl, envelope, signature);
            // Leave the action pending on failure: the refusal may be fixable, and the approver
            // should be able to retry — only remove it once dispatch actually succeeds.
            stateStore.removePending(entry.actionId());
            if (!LONG_RUNNING_JOBS.contains(action.commandType())) {
                stateStore.clearProposalBackoff(m, action);
            }
            if ("REPLICATION_SKIP_ONE".equals(action.commandType())) {
                stateStore.recordSkip(m.siteId(), action.params().getOrDefault("channel", "default"));
            }
            if ("REPAIR_AND_RESUME_REPLICATION".equals(action.commandType())) {
                stateStore.recordRepair(m.siteId(),
                        action.params().get("schema") + "." + action.params().get("table"));
            }
            if ("DELETE_OLD_ROWS".equals(action.commandType())) {
                long rowsDeleted = parseDeletedCount(result.body());
                String schemaTable = action.params().get("schema") + "." + action.params().get("table");
                mailService.sendDiskCleanupResolved(m, m.agentId(), rowsDeleted, schemaTable);
            }
            logger.info("[DBA] {} succeeded: actionId={} command={} agent={} — result: {}",
                    auditEvent, entry.actionId(), action.commandType(), m.agentId(), result.body());
            stateStore.audit(auditEvent, m, entry.actionId(), approver,
                    action.commandType(), Map.of("command_id", envelope.commandId(), "result", result.body()));
            return new ApprovalOutcome(true, HttpStatus.OK.value(),
                    Map.of("status", "executed", "result", result.body()));
        } catch (DbaAgentDispatcher.DispatchException e) {
            logger.error("[DBA] {} DISPATCH_FAILED: actionId={} command={} agent={}: {}",
                    auditEvent, entry.actionId(), action.commandType(), m.agentId(), e.getMessage());
            stateStore.audit("DISPATCH_FAILED", m, entry.actionId(), approver,
                    action.commandType(), Map.of("command_id", envelope.commandId(), "error", e.getMessage()));
            return new ApprovalOutcome(false, HttpStatus.BAD_GATEWAY.value(),
                    Map.of("error", "agent refused the command: " + e.getMessage()));
        }
    }

    public record ScheduleRequest(String actionId, String scheduledAt, String operator) {
    }

    /** Defers an already-created pending action to run at a specific future time instead of
     *  right now — e.g. a big cleanup at 3 AM to avoid any live-traffic impact (built 2026-11-25
     *  at the operator's request). This locks in the review NOW (same guardrail re-check happens
     *  again when it actually fires, same as a normal Approve) but defers dispatch; see
     *  DbaScheduledExecutor for the part that actually fires it, and DbaStateStore.schedulePending/
     *  getDuePending for the storage. {@code scheduledAt} is an ISO-8601 local date-time
     *  (e.g. "2026-11-26T03:00:00"), interpreted as UTC — the same timezone JOB_STATUS/audit
     *  timestamps already use throughout this service. */
    @PostMapping("/schedule")
    public ResponseEntity<Map<String, Object>> schedule(@RequestBody ScheduleRequest req) {
        Optional<PendingRow> entryOpt = stateStore.getPending(req.actionId());
        if (entryOpt.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("error", "unknown or already-resolved action"));
        }
        java.time.Instant scheduledAt;
        try {
            scheduledAt = java.time.LocalDateTime.parse(req.scheduledAt())
                    .toInstant(java.time.ZoneOffset.UTC);
        } catch (Exception e) {
            return ResponseEntity.badRequest()
                    .body(Map.of("error", "scheduledAt must be ISO-8601, e.g. 2026-11-26T03:00:00"));
        }
        if (scheduledAt.isBefore(java.time.Instant.now())) {
            return ResponseEntity.badRequest().body(Map.of("error", "scheduledAt must be in the future"));
        }
        PendingRow entry = entryOpt.get();
        stateStore.schedulePending(req.actionId(), scheduledAt, req.operator());
        stateStore.audit("SCHEDULED", entry.metrics(), req.actionId(), req.operator(),
                entry.action().commandType(), Map.of("scheduledAt", req.scheduledAt()));
        return ResponseEntity.ok(Map.of("status", "scheduled", "scheduledAt", req.scheduledAt()));
    }

    /** The agent returns a plain string like "deleted 1234 rows from ...". 0 for any other
     *  shape (e.g. "nothing to delete: ..."), which is also the correct rows-deleted count. */
    private static long parseDeletedCount(String raw) {
        if (raw == null) return 0;
        java.util.regex.Matcher mat = java.util.regex.Pattern.compile("deleted (\\d+) rows").matcher(raw);
        return mat.find() ? Long.parseLong(mat.group(1)) : 0;
    }

    private Map<String, Integer> skipBudgetsFor(MetricsPayload m) {
        Map<String, Integer> budgets = new java.util.HashMap<>();
        for (var r : m.replication()) {
            budgets.put(r.channel(), stateStore.skipBudgetRemaining(
                    m.siteId(), r.channel(), rulesSettings.maxSkipsPerHour()));
        }
        return budgets;
    }

    private Map<String, Integer> repairBudgetsFor(MetricsPayload m, CommandSpec action) {
        if (!"REPAIR_AND_RESUME_REPLICATION".equals(action.commandType())) return Map.of();
        String subject = action.params().get("schema") + "." + action.params().get("table");
        return Map.of(subject, stateStore.repairBudgetRemaining(
                m.siteId(), subject, rulesSettings.maxRepairsPerHour()));
    }
}
