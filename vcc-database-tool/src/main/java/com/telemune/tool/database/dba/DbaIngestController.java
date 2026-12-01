package com.telemune.tool.database.dba;

import com.telemune.tool.database.dba.DbaModels.Anomaly;
import com.telemune.tool.database.dba.DbaModels.CommandSpec;
import com.telemune.tool.database.dba.DbaModels.Diagnosis;
import com.telemune.tool.database.dba.DbaModels.MetricsPayload;
import com.telemune.tool.database.dba.DbaModels.RiskLevel;
import com.telemune.tool.database.dba.DbaStateStore.NodeStateRow;
import com.telemune.tool.database.dba.DbaStateStore.PendingRow;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Phase 3 of docs/dba-port-spec.md — {@code POST /api/dba/metrics}, the primary ingestion
 * endpoint hit by every {@code DbaLocalAgent} roughly every 15-60s. Mirrors
 * {@code central_brain.py}'s {@code ingest_metrics}, including Tier-2 (LLM) diagnosis via
 * {@link DbaDiagnosisClient} — see that class and {@link DbaRulesEngine#effectiveRisk} for how
 * it stays strictly advisory (can raise risk, never lower it; never gains execution authority).
 *
 * <p><b>Known, deliberate gap — read before changing auth here:</b> the spec's §5 hard rule
 * says this endpoint must "accept only agents (shared per-site HMAC on the payload)" before
 * being enabled. The REAL, unmodified {@code DbaLocalAgent.java} (frozen per the spec's own
 * table — it "stays Java 8", does not move) does not currently sign its outbound metrics POST
 * at all — confirmed by reading its {@code MetricsPublisher.publish()}, which does a plain POST
 * with no signature header. Requiring a signature the real agent can never send would make
 * every real agent unable to report. This endpoint is therefore left UNAUTHENTICATED for now,
 * matching both the real Python reference and the real agent's actual capability — mitigated by
 * {@link DbaGateSettings#defaults()} defaulting {@code OPERATING_MODE} to SHADOW, so an
 * unauthenticated ingest can create proposals or log intent but can NEVER cause a real dispatch
 * until that default is deliberately changed. Closing this gap for real needs either an agent
 * update (out of this port's scope) or a network-layer control (mTLS/firewall on this port) —
 * flagged to the developer, not silently solved here.
 */
@RestController
@RequestMapping("/api/dba")
public class DbaIngestController {

    private static final Logger logger = LoggerFactory.getLogger(DbaIngestController.class);

    // Anomaly codes with their own hand-written DETECTED/RESOLVED mail wording (see
    // DbaMailService) — excluded from the generic catch-all below so they're never double-mailed.
    private static final Set<String> SPECIFIC_MAIL_CODES = Set.of(
            "REPL_STOPPED", "TABLE_CORRUPT", "DISK_HIGH_WITH_CANDIDATES", "TABLE_LOCKED", "CONN_LIMIT_HIGH");

    private static String anomalyKey(Anomaly a) {
        return a.subject() == null ? a.code() : a.code() + "::" + a.subject();
    }

    private final DbaStateStore stateStore;
    private final DbaRulesSettings rulesSettings;
    private final DbaGateSettings gateSettings;
    private final DbaAuthorityGate authorityGate;
    private final DbaDiagnosisClient diagnosisClient;
    private final DbaAgentRegistry agentRegistry;
    private final DbaMailService mailService;

    public DbaIngestController(DbaStateStore stateStore, DbaRulesSettings rulesSettings,
                                DbaGateSettings gateSettings, DbaAuthorityGate authorityGate,
                                DbaDiagnosisClient diagnosisClient, DbaAgentRegistry agentRegistry,
                                DbaMailService mailService) {
        this.stateStore = stateStore;
        this.rulesSettings = rulesSettings;
        this.gateSettings = gateSettings;
        this.authorityGate = authorityGate;
        this.diagnosisClient = diagnosisClient;
        this.agentRegistry = agentRegistry;
        this.mailService = mailService;
    }

    @PostMapping("/metrics")
    public Map<String, Object> ingestMetrics(@RequestBody MetricsPayload payload) {
        org.slf4j.MDC.put("agentId", payload.agentId());
        try {
            return ingestMetricsLogged(payload);
        } finally {
            org.slf4j.MDC.remove("agentId");
        }
    }

    private Map<String, Object> ingestMetricsLogged(MetricsPayload payload) {
        List<Anomaly> anomalies = evaluateWithRealBudgets(payload);
        logger.info("[DBA] ingest: agent={} anomalyCount={} codes={}", payload.agentId(), anomalies.size(),
                anomalies.stream().map(Anomaly::code).toList());
        for (Anomaly a : anomalies) {
            logger.info("[DBA] anomaly: agent={} code={} risk={} subject={} summary={} suggestedCommand={}",
                    payload.agentId(), a.code(), a.risk(), a.subject(), a.summary(),
                    a.suggestedCommand() == null ? null : a.suggestedCommand().commandType());
        }

        stateStore.audit("METRICS", payload, null, null, null, Map.of(
                "anomaly_count", anomalies.size(),
                "anomalies", anomalies.stream()
                        .map(a -> Map.of("code", a.code(), "risk", a.risk().name(), "summary", a.summary()))
                        .toList()));

        Optional<NodeStateRow> previous = stateStore.getNodeState(payload.agentId());

        // Deadlock reporting (CLAUDE.md §6: "1205/1213 ... report deadlock section") — report-
        // only, never auto-fixed: InnoDB has already rolled back the loser by the time this
        // cumulative counter increments, so there's nothing left to DO, only to tell a human.
        // Deliberately NOT routed through the Anomaly/CommandSpec pipeline (there is no command
        // to propose) - just a direct counter-diff and a mail, mirroring how DETECTED/CLEARED
        // mail already fires for specific anomaly codes a few lines below, but for a raw counter
        // instead of a rules-engine anomaly.
        long prevDeadlocks = previous.map(p -> p.payload().globalStatus().innodbDeadlocks()).orElse(0L);
        long nowDeadlocks = payload.globalStatus().innodbDeadlocks();
        if (nowDeadlocks > prevDeadlocks) {
            logger.warn("[DBA] deadlock(s) detected: agent={} innodb_deadlocks {} -> {}",
                    payload.agentId(), prevDeadlocks, nowDeadlocks);
            stateStore.audit("DEADLOCK_DETECTED", payload, null, null, null,
                    Map.of("previous", prevDeadlocks, "current", nowDeadlocks));
            mailService.sendDeadlockDetected(payload, nowDeadlocks - prevDeadlocks, nowDeadlocks);
        }

        Set<String> prevCodes = previous.map(p -> p.anomalies().stream().map(Anomaly::code)
                .collect(java.util.stream.Collectors.toCollection(HashSet::new))).orElseGet(HashSet::new);
        Set<String> nowCodes = anomalies.stream().map(Anomaly::code)
                .collect(java.util.stream.Collectors.toCollection(HashSet::new));

        // prevCodes/nowCodes track only the anomaly CODE, which is fine for REPL_STOPPED (one
        // channel, effectively singular here) but wrong for TABLE_CORRUPT — two tables can be
        // independently corrupt/healthy at once, and code-level dedup would miss a second
        // table crashing while one is already open, or send no RESOLVED mail while any other
        // table is still corrupt. Track TABLE_CORRUPT per-subject (subject = "schema.table")
        // alongside the generic code-level tracking above, used only for its own mail triggers.
        Set<String> prevTableSubjects = previous.map(p -> p.anomalies().stream()
                .filter(a -> "TABLE_CORRUPT".equals(a.code())).map(Anomaly::subject)
                .collect(java.util.stream.Collectors.toCollection(HashSet::new))).orElseGet(HashSet::new);
        Set<String> nowTableSubjects = anomalies.stream()
                .filter(a -> "TABLE_CORRUPT".equals(a.code())).map(Anomaly::subject)
                .collect(java.util.stream.Collectors.toCollection(HashSet::new));

        // Every anomaly code gets a mail, not just the ones with hand-written wording above
        // (REPL_STOPPED/TABLE_CORRUPT/DISK_HIGH_WITH_CANDIDATES/TABLE_LOCKED/CONN_LIMIT_HIGH,
        // tracked in SPECIFIC_MAIL_CODES) — this is the generic DETECTED/RESOLVED fallback for
        // everything else (TELEMETRY_BLIND, REPLICA_NOT_CONFIGURED, REPL_LAG, THREADS_HIGH,
        // TABLE_BLOAT, and any future anomaly code). Keyed by code+subject so two independent
        // instances of the same code (e.g. two bloated tables) are tracked and mailed separately.
        Set<String> prevMailKeys = previous.map(p -> p.anomalies().stream().map(DbaIngestController::anomalyKey)
                .collect(java.util.stream.Collectors.toCollection(HashSet::new))).orElseGet(HashSet::new);

        for (Anomaly a : anomalies) {
            if (!prevCodes.contains(a.code())) {
                Map<String, Object> actionDetail = a.suggestedCommand() == null ? null
                        : Map.of("command_type", a.suggestedCommand().commandType(),
                                 "params", a.suggestedCommand().params());
                logger.info("[DBA] DETECTED: agent={} code={} summary={} action={}",
                        payload.agentId(), a.code(), a.summary(),
                        a.suggestedCommand() == null ? null : a.suggestedCommand().commandType());
                stateStore.audit("DETECTED", payload, null, null, null,
                        actionDetail == null ? Map.of("reason", a.summary())
                                             : Map.of("reason", a.summary(), "action", actionDetail));
                if ("REPL_STOPPED".equals(a.code())) {
                    logger.info("[DBA] sending DETECTED mail for REPL_STOPPED on {}", payload.agentId());
                    mailService.sendReplicationStopped(payload, a);
                }
                if ("DISK_HIGH_WITH_CANDIDATES".equals(a.code())) {
                    mailService.sendDiskCleanupProposed(payload, a);
                }
                if ("TABLE_LOCKED".equals(a.code())) {
                    mailService.sendTableLockedDetected(payload, a);
                }
                if ("CONN_LIMIT_HIGH".equals(a.code())) {
                    mailService.sendConnLimitDetected(payload, a);
                }
            }
            if ("TABLE_CORRUPT".equals(a.code()) && !prevTableSubjects.contains(a.subject())) {
                mailService.sendTableCorruptDetected(payload, a);
            }
            if (!SPECIFIC_MAIL_CODES.contains(a.code()) && !prevMailKeys.contains(anomalyKey(a))) {
                mailService.sendAnomalyDetected(payload, a);
            }
        }
        Set<String> cleared = new HashSet<>(prevCodes);
        cleared.removeAll(nowCodes);
        for (String gone : cleared) {
            logger.info("[DBA] CLEARED: agent={} code={} (no longer present)", payload.agentId(), gone);
            stateStore.audit("CLEARED", payload, null, null, null,
                    Map.of("reason", gone + " no longer present"));
            if ("REPL_STOPPED".equals(gone)) {
                logger.info("[DBA] sending RESOLVED mail for REPL_STOPPED on {}", payload.agentId());
                mailService.sendReplicationRecovered(payload);
            }
            if ("TABLE_LOCKED".equals(gone)) {
                mailService.sendTableLockedResolved(payload);
            }
            if ("CONN_LIMIT_HIGH".equals(gone)) {
                mailService.sendConnLimitResolved(payload);
            }
        }
        Set<String> clearedTableSubjects = new HashSet<>(prevTableSubjects);
        clearedTableSubjects.removeAll(nowTableSubjects);
        for (String subject : clearedTableSubjects) {
            stateStore.audit("CLEARED", payload, null, null, null,
                    Map.of("reason", "TABLE_CORRUPT on " + subject + " no longer present"));
            mailService.sendTableCorruptResolved(payload, subject);
        }

        // Generic RESOLVED counterpart to the generic DETECTED mail above.
        Set<String> nowMailKeys = anomalies.stream().map(DbaIngestController::anomalyKey)
                .collect(java.util.stream.Collectors.toCollection(HashSet::new));
        Set<String> clearedMailKeys = new HashSet<>(prevMailKeys);
        clearedMailKeys.removeAll(nowMailKeys);
        for (String key : clearedMailKeys) {
            int sep = key.indexOf("::");
            String code = sep < 0 ? key : key.substring(0, sep);
            if (SPECIFIC_MAIL_CODES.contains(code)) continue;
            String subject = sep < 0 ? null : key.substring(sep + 2);
            mailService.sendAnomalyResolved(payload, code, subject);
        }

        // A pending card whose underlying fault has resolved must not linger — generic by
        // design: every pending entry records the anomaly CODE it was raised for, so this
        // applies to any anomaly type, not just replication (spec §10 pitfall).
        if (!cleared.isEmpty()) {
            for (PendingRow p : stateStore.getPendingForAgent(payload.agentId())) {
                if (p.sourceCode() != null && cleared.contains(p.sourceCode())) {
                    stateStore.removePending(p.actionId());
                    stateStore.audit("HITL_AUTO_CLEARED", payload, p.actionId(), null,
                            p.action().commandType(),
                            Map.of("reason", p.sourceCode() + " no longer present; underlying anomaly "
                                    + "resolved before approval"));
                }
            }
        }

        // A node with NO open anomaly has nothing to approve. LLM-originated cards (skipped
        // here — no Tier-2 — so this specifically covers any future non-rule-sourced card) carry
        // no source_code and would otherwise pile up forever.
        if (nowCodes.isEmpty()) {
            for (PendingRow p : stateStore.getPendingForAgent(payload.agentId())) {
                stateStore.removePending(p.actionId());
                stateStore.audit("HITL_AUTO_CLEARED", payload, p.actionId(), null,
                        p.action().commandType(),
                        Map.of("reason", "node has no open anomalies; proposal is stale"));
            }
        }

        // queries/sec: Questions is cumulative since server start, so the rate is the delta
        // against the PREVIOUS sample from this same agent. A counter reset (restart) makes the
        // delta negative — report null for that one cycle rather than a nonsense negative rate.
        Double qps = null;
        if (previous.isPresent()) {
            double dtSeconds = java.time.Duration.between(previous.get().receivedAt(), java.time.Instant.now())
                    .toMillis() / 1000.0;
            long dq = payload.globalStatus().questions() - previous.get().payload().globalStatus().questions();
            if (dtSeconds > 0 && dq >= 0) {
                qps = Math.round((dq / dtSeconds) * 10.0) / 10.0;
            }
        }

        stateStore.saveNodeState(payload, anomalies, qps);

        if (anomalies.isEmpty()) {
            return Map.of("status", "clean", "anomalies", 0);
        }

        // Tier-2 (spec §6 option 2, docs/dba-port-spec.md): advisory only. Its opinion can
        // PREFER an action (replacing the rule-based fallback below) and RAISE the risk
        // (effectiveRisk, never lower it) — it never gains execution authority, and certain
        // deterministic proposals always win over whatever it recommends: REBUILD_REPLICA (the
        // LLM tends to wrongly suggest a plain START for errno 1236), REPAIR_INNODB_TABLE (since
        // 2026-11-20: given a corrupt InnoDB table the LLM substituted COLLECT_THREAD_DUMP
        // instead, silently discarding the actual fix), and INSPECT_TABLE_FOR_CLEANUP (since
        // 2026-11-25: for DISK_HIGH_WITH_CANDIDATES the LLM kept inventing its own destructive
        // remediation - PT_ARCHIVER, OPTIMIZE_TABLE - never allow-listed for this anomaly and not
        // even installed on the agent host, and picked a DIFFERENT one each cycle, defeating
        // proposal-backoff dedup (keyed by command_type) and spamming a new pending card every
        // poll), and ONLINE_SCHEMA_NOOP (added pre-emptively alongside it 2026-11-25, same
        // anomaly family/same risk of the LLM inventing an alternative for TABLE_BLOAT before it
        // was ever observed doing so) - the deterministic rule is the authority for all four.
        // KILL_IDLE_CONNECTION added 2026-11-30: caught LIVE during the feature's own first
        // end-to-end test - the LLM substituted COLLECT_THREAD_DUMP for CONN_LIMIT_HIGH's
        // KILL_IDLE_CONNECTION, same failure mode as REPAIR_INNODB_TABLE above, discarding the
        // actual fix and leaving the connection pressure unrelieved every cycle.
        Diagnosis dx = diagnosisClient.diagnose(gateSettings.dbaDiagnoseUrl(), payload, anomalies);

        CommandSpec action = dx.recommendedAction();
        if (action == null) {
            action = anomalies.stream()
                    .filter(a -> a.suggestedCommand() != null)
                    .max(Comparator.comparingInt(a -> severityOrder(a.risk())))
                    .map(Anomaly::suggestedCommand).orElse(null);
        }
        Set<String> alwaysWinsOverLlm = Set.of("REBUILD_REPLICA", "REPAIR_INNODB_TABLE",
                "INSPECT_TABLE_FOR_CLEANUP", "ONLINE_SCHEMA_NOOP", "KILL_IDLE_CONNECTION");
        Optional<CommandSpec> authoritative = anomalies.stream()
                .filter(a -> a.suggestedCommand() != null
                        && alwaysWinsOverLlm.contains(a.suggestedCommand().commandType()))
                .map(Anomaly::suggestedCommand).findFirst();
        if (authoritative.isPresent()) {
            action = authoritative.get();
        }
        // INSPECT_TABLE_FOR_CLEANUP is informational only - it exists purely so
        // DISK_HIGH_WITH_CANDIDATES shows up in the Alerts panel and unlocks the dedicated Disk
        // Cleanup panel (GET top-tables / POST cleanup-preview / cleanup-execute). It has no
        // executor on the agent side and must never become a generic HITL pending card - doing
        // so just produces an approve button that always 403s ("not allow-listed").
        if (action != null && "INSPECT_TABLE_FOR_CLEANUP".equals(action.commandType())) {
            action = null;
        }

        // Replication recovery must never be starved out by a co-occurring, unrelated anomaly.
        // The single-action-per-cycle design below picks only ONE winning command per cycle
        // (Tier-2's pick, or the always-wins override, or the highest-severity fallback) - a
        // simultaneously-active TABLE_BLOAT/DISK_HIGH_WITH_CANDIDATES anomaly (both in
        // alwaysWinsOverLlm) can occupy that single slot every single cycle, silently blocking
        // REPL_STOPPED's fix indefinitely (observed live 2026-11-25 testing auto-start-
        // replication: REPLICATION_START never fired while vcc.unip_cdrs was concurrently
        // TABLE_BLOAT). Given this and REBUILD_REPLICA fire automatically now (no HITL click to
        // notice a starved proposal), REPL_STOPPED gets its own always-evaluated side-channel,
        // independent of whatever the rest of this method picks for everything else.
        Optional<Anomaly> replStopped = anomalies.stream()
                .filter(a -> "REPL_STOPPED".equals(a.code()) && a.suggestedCommand() != null)
                .findFirst();
        if (replStopped.isPresent()) {
            CommandSpec replAction = replStopped.get().suggestedCommand();
            CommandSpec routedReplAction = replAction.targetAgentUrl() != null ? replAction
                    : replAction.withTargetAgentUrl(agentRegistry.urlFor(payload.agentId()));
            logger.info("[DBA] REPL_STOPPED side-channel: agent={} command={} risk={} summary={}",
                    payload.agentId(), routedReplAction.commandType(), replStopped.get().risk(),
                    replStopped.get().summary());
            String outcomeRepl = authorityGate.handleAction(payload, routedReplAction, replStopped.get().risk(),
                    "REPL_STOPPED", dx);
            logger.info("[DBA] REPL_STOPPED side-channel outcome: {}", outcomeRepl);
        }

        String outcome = "no-action";
        if (action != null) {
            CommandSpec finalAction = action;
            List<Anomaly> matching = anomalies.stream()
                    .filter(a -> a.suggestedCommand() != null
                            && a.suggestedCommand().commandType().equals(finalAction.commandType()))
                    .toList();
            List<Anomaly> pool = matching.isEmpty() ? anomalies : matching;
            RiskLevel tier1Risk = pool.stream().map(Anomaly::risk)
                    .max(Comparator.comparingInt(DbaIngestController::severityOrder)).orElse(RiskLevel.HIGH);
            RiskLevel gateRisk = DbaRulesEngine.effectiveRisk(tier1Risk, dx, gateSettings.llmRiskVeto());
            String sourceCode = matching.isEmpty() ? null : matching.get(0).code();

            CommandSpec routedAction = action.targetAgentUrl() != null ? action
                    : action.withTargetAgentUrl(agentRegistry.urlFor(payload.agentId()));
            logger.info("[DBA] main winning action: agent={} command={} sourceCode={} tier1Risk={} gateRisk={}",
                    payload.agentId(), routedAction.commandType(), sourceCode, tier1Risk, gateRisk);
            outcome = authorityGate.handleAction(payload, routedAction, gateRisk, sourceCode, dx);
        }
        logger.info("[DBA] ingest cycle complete: agent={} outcome={}", payload.agentId(), outcome);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", "analyzed");
        result.put("anomalies", anomalies.stream()
                .map(a -> Map.of("code", a.code(), "risk", a.risk().name(), "summary", a.summary())).toList());
        result.put("diagnosis", Map.of("rootCause", dx.rootCause(), "confidence", dx.confidence(),
                "risk", dx.risk(), "reasoning", dx.reasoning()));
        result.put("outcome", outcome);
        return result;
    }

    /** Java-native read view — deliberately a DIFFERENT path from the existing
     *  {@code GET /api/dba/state} (which still proxies to the Python brain per phase 0, see
     *  {@link DbaController}). Cutover to one shared path is phase 7's job, not this one's. */
    @GetMapping("/java/nodes")
    public List<Map<String, Object>> nodes() {
        return stateStore.getAllNodeStates().stream().map(n -> {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("agentId", n.agentId());
            out.put("siteId", n.siteId());
            out.put("nodeRole", n.nodeRole());
            out.put("receivedAt", n.receivedAt().toString());
            // A node that stopped reporting is itself an incident — without this a dead agent
            // looks identical to a perfectly healthy one. Mirrors get_state()'s "stale": age>180.
            out.put("stale", n.isStale());
            out.put("queriesPerSec", n.queriesPerSec());
            out.put("anomalies", n.anomalies().stream()
                    .map(a -> Map.of("code", a.code(), "risk", a.risk().name(), "summary", a.summary()))
                    .toList());
            return out;
        }).toList();
    }

    @GetMapping("/java/pending")
    public List<Map<String, Object>> pending() {
        return stateStore.getAllPending().stream().map(p -> {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("actionId", p.actionId());
            out.put("agentId", p.agentId());
            out.put("siteId", p.siteId());
            out.put("action", Map.of("commandType", p.action().commandType(), "params", p.action().params()));
            out.put("sourceCode", p.sourceCode());
            out.put("createdAt", p.createdAt().toString());
            return out;
        }).toList();
    }

    /**
     * Phase 6 — the SAME JSON shape the portal's existing {@code /dba} page already expects
     * from {@code GET /api/dba/state} (the Python-relay path, see {@code DbaController}), just
     * sourced from this Java pipeline instead. Deliberately matches that shape field-for-field
     * (snake_case, same keys) so the frontend's read-only display components (FleetSummary,
     * ServersPanel, ReplicationPanel, AlertsPanel) needed ZERO changes — only the fetch URL and
     * the new action buttons are phase 6 additions.
     */
    @GetMapping("/java/state")
    public Map<String, Object> javaState() {
        List<Map<String, Object>> nodes = stateStore.getAllNodeStates().stream().map(n -> {
            MetricsPayload p = n.payload();
            Double diskPct = null;
            if (p.disk().totalBytes() != null && p.disk().freeBytes() != null && p.disk().totalBytes() > 0) {
                long used = p.disk().totalBytes() - p.disk().freeBytes();
                diskPct = Math.round((used / (double) p.disk().totalBytes()) * 1000.0) / 10.0;
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("agent_id", n.agentId());
            out.put("site_id", n.siteId());
            out.put("node_role", n.nodeRole());
            out.put("read_only", p.readOnly());
            out.put("threads_running", p.globalStatus().threadsRunning());
            out.put("threads_connected", p.globalStatus().threadsConnected());
            out.put("uptime", p.globalStatus().uptime());
            out.put("slow_queries", p.globalStatus().slowQueries());
            out.put("queries_per_sec", n.queriesPerSec());
            out.put("disk_used_pct", diskPct);
            out.put("replication", p.replication().stream().map(r -> {
                Map<String, Object> rr = new LinkedHashMap<>();
                rr.put("channel", r.channel());
                rr.put("slave_io_running", r.slaveIoRunning());
                rr.put("slave_sql_running", r.slaveSqlRunning());
                rr.put("seconds_behind_master", r.secondsBehindMaster());
                rr.put("last_io_errno", r.lastIoErrno());
                rr.put("last_sql_errno", r.lastSqlErrno());
                rr.put("last_error", r.lastError());
                return rr;
            }).toList());
            out.put("telemetry_errors", p.telemetryErrors());
            out.put("seconds_since_report",
                    java.time.Duration.between(n.receivedAt(), java.time.Instant.now()).toMillis() / 1000.0);
            out.put("stale", n.isStale());
            out.put("anomalies", n.anomalies().stream().map(a -> {
                Map<String, Object> aa = new LinkedHashMap<>();
                aa.put("code", a.code());
                aa.put("severity", a.severity().name());
                aa.put("risk", a.risk().name());
                aa.put("summary", a.summary());
                aa.put("subject", a.subject());
                return aa;
            }).toList());
            return out;
        }).toList();

        List<Map<String, Object>> pending = stateStore.getAllPending().stream().map(p -> {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("action_id", p.actionId());
            out.put("agent_id", p.agentId());
            out.put("node_role", p.metrics().nodeRole());
            out.put("source_code", p.sourceCode());
            out.put("age_seconds",
                    java.time.Duration.between(p.createdAt(), java.time.Instant.now()).toMillis() / 1000.0);
            out.put("action", Map.of("command_type", p.action().commandType(), "params", p.action().params()));
            Diagnosis dx = p.diagnosis();
            out.put("diagnosis", dx == null ? null : Map.of(
                    "root_cause", dx.rootCause(), "reasoning", dx.reasoning(),
                    "risk", dx.risk(), "confidence", dx.confidence()));
            return out;
        }).toList();

        List<Map<String, Object>> activity = stateStore.recentActivity(60).stream().map(row -> {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ts", row.get("ts") == null ? null : row.get("ts").toString());
            out.put("event", row.get("event"));
            out.put("agent_id", row.get("agent_id"));
            out.put("command_type", row.get("command_type"));
            out.put("operator", row.get("operator"));
            Object detailJson = row.get("detail_json");
            String reason = null;
            String result = null;
            if (detailJson != null) {
                try {
                    var node = tools.jackson.databind.json.JsonMapper.builder().build().readTree(detailJson.toString());
                    if (node.has("reason")) reason = node.get("reason").asString(null);
                    if (node.has("result")) result = node.get("result").asString(null);
                } catch (Exception ignored) {
                    // malformed/legacy detail_json — surface nothing rather than fail the whole list
                }
            }
            out.put("reason", reason);
            out.put("result", result);
            return out;
        }).toList();

        Map<String, Object> state = new LinkedHashMap<>();
        state.put("mode", gateSettings.operatingMode().name());
        state.put("generated_at", java.time.Instant.now().toString());
        state.put("nodes", nodes);
        state.put("pending", pending);
        state.put("activity", activity);
        return state;
    }

    private static int severityOrder(RiskLevel r) {
        return switch (r) { case LOW -> 0; case MEDIUM -> 1; case HIGH -> 2; };
    }

    private List<Anomaly> evaluateWithRealBudgets(MetricsPayload payload) {
        Map<String, Integer> skipBudgets = new HashMap<>();
        for (var r : payload.replication()) {
            skipBudgets.put(r.channel(), stateStore.skipBudgetRemaining(
                    payload.siteId(), r.channel(), rulesSettings.maxSkipsPerHour()));
        }
        Map<String, Integer> repairBudgets = new HashMap<>();
        for (var t : payload.tables()) {
            String subject = t.schemaName() + "." + t.tableName();
            repairBudgets.put(subject, stateStore.repairBudgetRemaining(
                    payload.siteId(), subject, rulesSettings.maxRepairsPerHour()));
        }
        // Repairable replication targets aren't necessarily in payload.tables(), so also seed
        // budgets for any schema.table parsed out of a replication error — mirrors the Python,
        // which calls repair_budget_remaining lazily per-channel inside evaluate_rules itself.
        for (var r : payload.replication()) {
            DbaRulesEngine.parseCrashedTable(r.lastError()).ifPresent(parts -> {
                String subject = parts[0] + "." + parts[1];
                repairBudgets.putIfAbsent(subject, stateStore.repairBudgetRemaining(
                        payload.siteId(), subject, rulesSettings.maxRepairsPerHour()));
            });
        }
        return DbaRulesEngine.evaluateRules(payload, rulesSettings, skipBudgets, repairBudgets);
    }
}
