package com.telemune.tool.database.dba;

import com.telemune.tool.database.dba.DbaGateSettings.OperatingMode;
import com.telemune.tool.database.dba.DbaGuardrails.GuardrailResult;
import com.telemune.tool.database.dba.DbaModels.CommandSpec;
import com.telemune.tool.database.dba.DbaModels.Diagnosis;
import com.telemune.tool.database.dba.DbaModels.MetricsPayload;
import com.telemune.tool.database.dba.DbaModels.RiskLevel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Phases 4 + 5 of docs/dba-port-spec.md — port of {@code central_brain.py}'s
 * {@code handle_action}: routes a proposed action through the authority gate for the current
 * operating mode. Tier-2 (LLM) is skipped per spec §6 option 1 ("Tier-1 is deterministic and
 * carries a safe action for every anomaly — the authority gate does not need the LLM"), so the
 * gate risk here is always the deterministic Tier-1 risk (no {@code effective_risk}/
 * {@code llm_risk_veto} step — there is nothing for it to veto against).
 *
 * <p>Re-reading §2 invariants before this phase, as instructed:
 * <ol>
 *   <li>Execution authority lives only here, never in an {@code @Tool} method.</li>
 *   <li>HIGH-risk actions never auto-execute in any mode EXCEPT four narrow, explicitly
 *       config-gated carve-outs — {@code vcc.dba.auto-start-replication} (REPLICATION_START on a
 *       clean REPL_STOPPED, LOW risk already, so this one barely needed a carve-out, added
 *       2026-11-25), {@code vcc.dba.auto-rebuild-replica} (REBUILD_REPLICA, genuinely HIGH risk:
 *       re-seeds the WHOLE node from the master, added 2026-11-25), {@code
 *       vcc.dba.auto-skip-replication-errors} (REPLICATION_SKIP_ONE for skip-counter-fixable SQL
 *       errors like 1062/1032 - reuses the pre-existing flag that already gated this command's
 *       own DbaGuardrails check, added 2026-11-26), and {@code
 *       vcc.dba.auto-repair-and-resume-replication} (REPAIR_AND_RESUME_REPLICATION for crashed-
 *       table SQL errors like 1194/1195/1034/126/145, added 2026-11-26). All four default false.
 *       This matches DBAgent CLAUDE.md §1's own stated design ("fixes them automatically without
 *       asking for permission... safety comes from built-in guardrails... not from humans") — the
 *       guardrails these commands already carry (REBUILD_REPLICA re-proves "still failing with IO
 *       errno 1236" and REBUILDABLE_AGENTS membership, REPLICATION_SKIP_ONE re-proves the errno is
 *       still skippable and the per-hour skip budget isn't exhausted, REPAIR_AND_RESUME_REPLICATION
 *       re-proves the errno is still repairable and the per-hour repair budget isn't exhausted -
 *       see DbaGuardrails - EVERY time they fire, not just at proposal time) are what's relied on
 *       instead of a human click, not an absence of safety. Otherwise unchanged: {@code
 *       autoEligible} is true for SANDBOX, (AUTONOMOUS and LOW risk), or one of these four
 *       carve-outs.</li>
 *   <li>Guardrails run before every dispatch AND again at approval time — this class runs them
 *       at proposal/auto-dispatch time; {@link DbaActionController}'s {@code /approve} endpoint
 *       re-runs them against live state at approval time, satisfying the "again" half.</li>
 *   <li>SHADOW never dispatches — enforced as the very first branch below, unconditionally.</li>
 * </ol>
 */
@Component
public class DbaAuthorityGate {

    private static final Logger logger = LoggerFactory.getLogger(DbaAuthorityGate.class);

    private final DbaStateStore stateStore;
    private final DbaAgentDispatcher dispatcher;
    private final DbaAgentRegistry agentRegistry;
    private final DbaRulesSettings rulesSettings;
    private final DbaGateSettings gateSettings;

    public DbaAuthorityGate(DbaStateStore stateStore, DbaAgentDispatcher dispatcher,
                             DbaAgentRegistry agentRegistry, DbaRulesSettings rulesSettings,
                             DbaGateSettings gateSettings) {
        this.stateStore = stateStore;
        this.dispatcher = dispatcher;
        this.agentRegistry = agentRegistry;
        this.rulesSettings = rulesSettings;
        this.gateSettings = gateSettings;
    }

    /** Convenience overload for callers (and tests) with no Tier-2 opinion to attach. */
    public String handleAction(MetricsPayload m, CommandSpec action, RiskLevel tier1Risk, String sourceCode) {
        return handleAction(m, action, tier1Risk, sourceCode, null);
    }

    /** @param tier1Risk the deterministic (or Tier-2-raised, see {@code effectiveRisk}) risk the
     *                   anomaly that suggested {@code action} carried.
     *  @param diagnosis the Tier-2 opinion attached to this cycle, if any — stored with the
     *                   pending card (phase 6) purely for display; never influences this
     *                   method's own decision beyond what the caller already folded into
     *                   {@code tier1Risk} via {@code effectiveRisk}. */
    public String handleAction(MetricsPayload m, CommandSpec action, RiskLevel tier1Risk, String sourceCode,
                                Diagnosis diagnosis) {
        // CLAUDE.md §11: structured SLF4J logs with the incident id in MDC. No incident/action id
        // exists yet at entry (it's only minted below, by createPending, for the HITL case - the
        // auto-executed case never gets one at all), so agentId + commandType carry the thread
        // through every log line in this method; MDC.put("incidentId", ...) is added the moment
        // an actionId actually exists, so log lines from here on out in THIS call correlate by it.
        org.slf4j.MDC.put("agentId", m.agentId());
        org.slf4j.MDC.put("commandType", action.commandType());
        try {
            OperatingMode mode = gateSettings.operatingMode();
            logger.info("[DBA] handleAction: agent={} command={} sourceCode={} tier1Risk={} mode={} params={}",
                    m.agentId(), action.commandType(), sourceCode, tier1Risk, mode, action.params());

            // SHADOW: never execute, never notify humans; just record intent. Unconditional —
            // this check must come before anything else in this method, forever.
            if (mode == OperatingMode.SHADOW) {
                logger.info("[DBA] SHADOW mode: logging intent only, not dispatching");
                stateStore.audit("SHADOW_INTENT", m, null, null, action.commandType(),
                        Map.of("params", action.params()));
                return "shadow-logged";
            }

            // Decide autonomy eligibility from the DETERMINISTIC gate risk, never from any
            // model's own risk field — execution authority must never sit with anything but this
            // gate. The explicit carve-outs below bypass BOTH the mode check and the LOW-risk
            // check — see this class's javadoc for why that's still safe (the guardrails, not a
            // human, are what's actually relied on for these).
            boolean autoEligible = (mode == OperatingMode.SANDBOX)
                    || (mode == OperatingMode.AUTONOMOUS && tier1Risk == RiskLevel.LOW)
                    || (rulesSettings.autoStartReplication() && "REPLICATION_START".equals(action.commandType()))
                    || (rulesSettings.autoRebuildReplica() && "REBUILD_REPLICA".equals(action.commandType()))
                    || (rulesSettings.autoSkipReplicationErrors()
                            && "REPLICATION_SKIP_ONE".equals(action.commandType()))
                    || (rulesSettings.autoRepairAndResumeReplication()
                            && "REPAIR_AND_RESUME_REPLICATION".equals(action.commandType()))
                    // Reuses the pre-existing autoKillBlockingSessions flag - it already gated
                    // DbaGuardrails' operator-required check for KILL_CONNECTION (lock-wait /
                    // blocked-session kills, e.g. a stuck mysqldump's blocker), same situation as
                    // auto-skip-replication-errors: the flag existed but never mattered because
                    // this gate's own mode/risk check overrode it regardless. Added 2026-11-26.
                    || (rulesSettings.autoKillBlockingSessions() && "KILL_CONNECTION".equals(action.commandType()))
                    // Too-many-connections playbook (CLAUDE.md §6). Reuses the same carve-out
                    // shape as auto-kill-blocking-sessions, but gated by its own flag since it's
                    // a different command with its own guardrail re-check - see DbaGuardrails.
                    || (rulesSettings.autoKillIdleConnections()
                            && "KILL_IDLE_CONNECTION".equals(action.commandType()));
            logger.info("[DBA] autoEligible={} (mode={}, tier1Risk={})", autoEligible, mode, tier1Risk);

            // Repeated identical proposals for a still-open fault add noise in HITL and cause
            // retry storms in AUTONOMOUS. Suppress inside the backoff window.
            if (stateStore.proposalSuppressed(m, action, gateSettings.proposalBackoffSeconds())) {
                logger.info("[DBA] suppressed: identical proposal already pending/recent "
                        + "(backoff={}s)", gateSettings.proposalBackoffSeconds());
                return "suppressed-duplicate-proposal";
            }

            if (autoEligible) {
                MaintenanceCheck maintenance = maintenanceActive(m);
                if (maintenance.active()) {
                    // Do NOT execute, but do surface it — a human may still choose to act.
                    logger.warn("[DBA] held for maintenance: {}", maintenance.reason());
                    stateStore.audit("MAINTENANCE_HOLD", m, null, null, action.commandType(),
                            Map.of("reason", maintenance.reason()));
                    return "held-for-maintenance: " + maintenance.reason();
                }

                GuardrailResult guard = DbaGuardrails.guardrailsPass(m, action, null, rulesSettings,
                        skipBudgetsFor(m), repairBudgetsFor(m, action));
                if (!guard.pass()) {
                    logger.warn("[DBA] blocked by guardrail: {}", guard.reason());
                    stateStore.audit("GUARDRAIL_BLOCK", m, null, null, action.commandType(),
                            Map.of("reason", guard.reason()));
                    return "blocked-by-guardrail: " + guard.reason();
                }
                logger.info("[DBA] guardrails pass; proceeding to auto-dispatch");

                String targetUrl = action.targetAgentUrl() != null
                        ? action.targetAgentUrl() : agentRegistry.urlFor(m.agentId());
                if (targetUrl == null || targetUrl.isBlank()) {
                    logger.warn("[DBA] no target agent URL for {}; cannot dispatch", m.agentId());
                    return "no-target-agent-url";
                }

                DbaCommandSigner.Envelope envelope = DbaCommandSigner.buildEnvelope(
                        action.commandType(), action.params(), gateSettings.commandTtlSeconds());
                String signature = DbaCommandSigner.sign(envelope, DbaCommandSigner.secretForSite(m.siteId()));
                org.slf4j.MDC.put("incidentId", envelope.commandId());

                try {
                    logger.info("[DBA] dispatching {} to {} (command_id={})",
                            action.commandType(), targetUrl, envelope.commandId());
                    DbaAgentDispatcher.DispatchResult result = dispatcher.dispatch(targetUrl, envelope, signature);
                    recordBudgetConsumption(m, action);
                    // BUG, found and fixed 2026-11-26: clearing the backoff unconditionally here
                    // let the very next metrics cycle (~60-90s) auto-execute the SAME long-running
                    // command again before the first run even finished - a live REBUILD_REPLICA
                    // stacked 12 concurrent mysqldump jobs against the master in under 5 minutes
                    // before this was caught. See DbaGuardrails.LONG_RUNNING_JOBS's own comment.
                    if (!DbaGuardrails.LONG_RUNNING_JOBS.contains(action.commandType())) {
                        stateStore.clearProposalBackoff(m, action);
                    }
                    logger.info("[DBA] AUTO_EXECUTED {} on {} — result: {}",
                            action.commandType(), m.agentId(), result.body());
                    stateStore.audit("AUTO_EXECUTED", m, null, null, action.commandType(),
                            Map.of("command_id", envelope.commandId(), "result", result.body()));
                    return "auto-executed";
                } catch (DbaAgentDispatcher.DispatchException e) {
                    // An agent refusal (allow-list, privilege, live re-verification) must be
                    // recorded — otherwise a failed remediation leaves no audit trace at all.
                    logger.error("[DBA] DISPATCH_FAILED {} on {}: {}",
                            action.commandType(), m.agentId(), e.getMessage());
                    stateStore.audit("DISPATCH_FAILED", m, null, null, action.commandType(),
                            Map.of("command_id", envelope.commandId(), "error", e.getMessage()));
                    return "dispatch-failed: " + e.getMessage();
                }
            }

            // Otherwise: human-in-the-loop.
            String actionId = stateStore.createPending(m, action, sourceCode, diagnosis);
            org.slf4j.MDC.put("incidentId", actionId);
            logger.info("[DBA] HITL_PENDING: {} on {} awaiting approval as actionId={}",
                    action.commandType(), m.agentId(), actionId);
            stateStore.audit("HITL_PENDING", m, actionId, null, action.commandType(), Map.of());
            return "awaiting-approval:" + actionId;
        } finally {
            org.slf4j.MDC.remove("agentId");
            org.slf4j.MDC.remove("commandType");
            org.slf4j.MDC.remove("incidentId");
        }
    }

    private void recordBudgetConsumption(MetricsPayload m, CommandSpec action) {
        if ("REPLICATION_SKIP_ONE".equals(action.commandType())) {
            stateStore.recordSkip(m.siteId(), action.params().getOrDefault("channel", "default"));
        }
        if ("REPAIR_AND_RESUME_REPLICATION".equals(action.commandType())) {
            stateStore.recordRepair(m.siteId(),
                    action.params().get("schema") + "." + action.params().get("table"));
        }
    }

    private Map<String, Integer> skipBudgetsFor(MetricsPayload m) {
        Map<String, Integer> budgets = new java.util.HashMap<>();
        for (var r : m.replication()) {
            budgets.put(r.channel(), stateStore.skipBudgetRemaining(
                    m.siteId(), r.channel(), rulesSettings.maxSkipsPerHour()));
        }
        return budgets;
    }

    /** Only ever needs the one subject REPAIR_AND_RESUME_REPLICATION itself targets - unlike skip
     *  budgets (checked against every channel in the payload), there is exactly one "schema.table"
     *  this action's guardrail block cares about. */
    private Map<String, Integer> repairBudgetsFor(MetricsPayload m, CommandSpec action) {
        if (!"REPAIR_AND_RESUME_REPLICATION".equals(action.commandType())) return Map.of();
        String subject = action.params().get("schema") + "." + action.params().get("table");
        return Map.of(subject, stateStore.repairBudgetRemaining(
                m.siteId(), subject, rulesSettings.maxRepairsPerHour()));
    }

    public record MaintenanceCheck(boolean active, String reason) {
    }

    /** True while an operator has declared maintenance. An empty flag file means fleet-wide;
     *  otherwise it holds one agent_id/site_id/node_role per line. Mirrors maintenance_active(). */
    public MaintenanceCheck maintenanceActive(MetricsPayload m) {
        String path = gateSettings.maintenanceFlagFile();
        if (path == null || path.isBlank()) return new MaintenanceCheck(false, "");
        Path flag = Path.of(path);
        if (!Files.exists(flag)) return new MaintenanceCheck(false, "");
        try {
            Set<String> scopes = new HashSet<>();
            for (String line : Files.readAllLines(flag)) {
                String trimmed = line.strip();
                if (!trimmed.isEmpty() && !trimmed.startsWith("#")) scopes.add(trimmed);
            }
            if (scopes.isEmpty()) {
                return new MaintenanceCheck(true, "maintenance declared fleet-wide (" + path + ")");
            }
            if (scopes.contains(m.agentId()) || scopes.contains(m.siteId()) || scopes.contains(m.nodeRole())) {
                return new MaintenanceCheck(true, "maintenance declared for " + m.agentId() + " (" + path + ")");
            }
            return new MaintenanceCheck(false, "");
        } catch (IOException e) {
            // Unreadable flag = assume held — same fail-safe direction as the Python.
            logger.warn("[DBA] maintenance flag {} unreadable: {}", path, e.getMessage());
            return new MaintenanceCheck(true, "maintenance flag unreadable (" + e.getMessage() + "); holding");
        }
    }
}
