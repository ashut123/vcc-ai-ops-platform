package com.telemune.tool.database.dba;

import com.telemune.tool.database.dba.DbaModels.CommandSpec;
import com.telemune.tool.database.dba.DbaModels.MetricsPayload;
import com.telemune.tool.database.dba.DbaModels.ReplicationStatus;
import com.telemune.tool.database.dba.DbaRulesEngine.Disposition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Set;

/**
 * Phase 2 of docs/dba-port-spec.md — pure, no-I/O port of {@code central_brain.py}'s
 * {@code guardrails_pass}. Hard pre-execution checks that must pass before ANY dispatch, and
 * again at approval time (the "again at approval" part is phase 5's job — this is just the
 * check itself, which both call sites will share).
 *
 * <p>Same deliberate deviation as {@link DbaRulesEngine}: the Python version reads module-level
 * mutable skip-history state internally; here the caller supplies the already-computed
 * "remaining this hour" count (see {@link #guardrailsPass}'s map parameter) so this stays pure.
 */
public final class DbaGuardrails {

    private static final Logger logger = LoggerFactory.getLogger(DbaGuardrails.class);

    private DbaGuardrails() {
    }

    public record GuardrailResult(boolean pass, String reason) {
        // Logged centrally here, in the one factory every blocking "if" in guardrailsPass()
        // funnels through, so every guardrail decision ends up in the log file (CLAUDE.md §11)
        // without having to add a log statement at each of the dozen-plus block() call sites
        // individually - this one spot sees all of them.
        public static GuardrailResult block(String reason) {
            logger.warn("[DBA] guardrail BLOCK: {}", reason);
            return new GuardrailResult(false, reason);
        }

        public static final GuardrailResult OK = new GuardrailResult(true, "ok");
    }

    // Commands that write DATA. The split-brain read_only guard blocks only these — they only
    // belong on the intended writer.
    private static final Set<String> DATA_WRITE_COMMANDS =
            Set.of("OPTIMIZE_TABLE", "PT_ARCHIVER", "ONLINE_SCHEMA_NOOP", "SET_READ_ONLY",
                    "DELETE_OLD_ROWS", "DELETE_ROWS_WHERE", "SWAP_RETENTION_PREPARE",
                    "SWAP_RETENTION_FINALIZE", "SWAP_RETENTION_DROP_OLD", "TRUNCATE_TABLE",
                    "INSTALL_PROCEDURE");

    // Commands whose whole purpose is to act on a broken replication channel — exempt from the
    // lag/health guardrail below (otherwise a repair could never run on the fault it repairs).
    private static final Set<String> REPLICATION_COMMANDS = Set.of(
            "REPLICATION_STATUS", "REPLICATION_START", "REPLICATION_SKIP_ONE",
            "REPAIR_AND_RESUME_REPLICATION", "REBUILD_REPLICA");

    // Async job commands (job_id/JOB_STATUS pattern) whose underlying condition can legitimately
    // still be "detected" for the entire duration of the job (a replica being rebuilt still shows
    // REPL_STOPPED the whole time; a huge DELETE_OLD_ROWS batch still shows DISK_HIGH the whole
    // time). Clearing the proposal backoff the moment dispatch SUCCEEDS (not when the underlying
    // job actually finishes) would let the very next metrics cycle propose/auto-execute the SAME
    // command again before the first run is even done - observed live 2026-11-26: REBUILD_REPLICA
    // stacked 12 concurrent mysqldump processes against the master in under 5 minutes, because
    // DbaAuthorityGate's auto-execute path cleared the backoff unconditionally every single cycle.
    // Centralized here (not duplicated per-caller) specifically so this class of bug can't
    // reappear by one caller remembering the check and another forgetting it — both
    // DbaActionController (human-initiated dispatch) and DbaAuthorityGate (auto-dispatch) must
    // skip clearProposalBackoff for everything in this set and lean on
    // vcc.dba.proposal-backoff-seconds (30 minutes) to outlast the job instead.
    public static final Set<String> LONG_RUNNING_JOBS = Set.of(
            "REBUILD_REPLICA", "PROVISION_REPLICA", "DELETE_OLD_ROWS", "ONLINE_SCHEMA_NOOP",
            "DELETE_ROWS_WHERE", "SWAP_RETENTION_PREPARE");

    // Commands that only read state — never blocked by the lag/health guardrail, since they
    // cannot make an unstable replication link any worse.
    private static final Set<String> READ_ONLY_COMMANDS =
            Set.of("COLLECT_THREAD_DUMP", "CHECK_TABLE", "REPLICATION_STATUS", "JOB_STATUS",
                    "INSPECT_TABLE_FOR_CLEANUP", "COUNT_OLD_ROWS", "COUNT_ROWS_WHERE");

    /**
     * @param skipBudgetRemainingByChannel remaining skips this hour, keyed by replication channel;
     *                                     absent key = full budget ({@code settings.maxSkipsPerHour()}).
     */
    public static GuardrailResult guardrailsPass(MetricsPayload m, CommandSpec action, String operator,
                                                  DbaRulesSettings settings,
                                                  Map<String, Integer> skipBudgetRemainingByChannel) {
        return guardrailsPass(m, action, operator, settings, skipBudgetRemainingByChannel, Map.of());
    }

    /**
     * @param skipBudgetRemainingByChannel remaining skips this hour, keyed by replication channel;
     *                                     absent key = full budget ({@code settings.maxSkipsPerHour()}).
     * @param repairBudgetRemainingBySubject remaining repair-and-resumes this hour, keyed by
     *                                       "schema.table"; absent key = full budget
     *                                       ({@code settings.maxRepairsPerHour()}).
     */
    public static GuardrailResult guardrailsPass(MetricsPayload m, CommandSpec action, String operator,
                                                  DbaRulesSettings settings,
                                                  Map<String, Integer> skipBudgetRemainingByChannel,
                                                  Map<String, Integer> repairBudgetRemainingBySubject) {
        // Split-brain check: never write if this node is not the intended writer. Replication-
        // plane commands (START, skip) must still be allowed on a read_only node — a correctly
        // configured replica IS read_only, and the SQL thread bypasses it by design.
        if (DATA_WRITE_COMMANDS.contains(action.commandType()) && m.readOnly()) {
            return GuardrailResult.block("target node is read_only; refusing write (split-brain guard)");
        }

        boolean isReplRepair = REPLICATION_COMMANDS.contains(action.commandType());
        boolean isReadOnlyDiagnostic = READ_ONLY_COMMANDS.contains(action.commandType());

        for (ReplicationStatus r : m.replication()) {
            if (!isReplRepair && !isReadOnlyDiagnostic) {
                int lag = r.secondsBehindMaster() == null ? 0 : r.secondsBehindMaster();
                if (lag > settings.guardrailMaxLagSeconds()) {
                    return GuardrailResult.block("Seconds_Behind_Master " + lag + "s > "
                            + settings.guardrailMaxLagSeconds() + "s; aborting");
                }
                if ("No".equals(r.slaveIoRunning()) || "No".equals(r.slaveSqlRunning())) {
                    return GuardrailResult.block("replication not healthy; aborting background operation");
                }
            }

            // Skipping is gated separately and far more tightly than anything else.
            if ("REPLICATION_SKIP_ONE".equals(action.commandType())
                    && r.channel().equals(action.params().get("channel"))) {
                if (operator == null && !settings.autoSkipReplicationErrors()) {
                    return GuardrailResult.block(
                            "AUTO_SKIP_REPLICATION_ERRORS is disabled; refusing to skip without an operator");
                }
                Disposition d = DbaRulesEngine.classifyReplicationError(r.lastSqlErrno());
                if (!"skippable".equals(d.disposition())) {
                    return GuardrailResult.block("refusing to skip errno " + r.lastSqlErrno() + ": "
                            + d.reason() + ". Skipping would discard data without recovering the channel.");
                }
                String expected = action.params().get("expect_errno");
                if (expected != null && !expected.equals(String.valueOf(r.lastSqlErrno()))) {
                    return GuardrailResult.block("errno changed since proposal (" + expected + " -> "
                            + r.lastSqlErrno() + "); re-evaluating rather than skipping");
                }
                int remaining = skipBudgetRemainingByChannel.getOrDefault(r.channel(), settings.maxSkipsPerHour());
                if (remaining <= 0) {
                    return GuardrailResult.block("skip budget exhausted (" + settings.maxSkipsPerHour()
                            + "/hour) on '" + r.channel() + "'; this is structural, not transient");
                }
            }

            // REPAIR_AND_RESUME_REPLICATION (crashed-table SQL errors: 1194/1195/1034/126/145)
            // had NO dedicated re-verification block before 2026-11-26 - only REPLICATION_COMMANDS
            // membership (exempts it from the lag/health guardrail above). Added to close that gap
            // now that it can auto-execute (vcc.dba.auto-repair-and-resume-replication): re-proves
            // the errno is still "repairable" and unchanged from proposal, and that the repair
            // budget isn't exhausted, against LIVE state - same idea as REBUILD_REPLICA re-proving
            // "still failing with IO errno 1236" rather than trusting a possibly-stale proposal.
            if ("REPAIR_AND_RESUME_REPLICATION".equals(action.commandType())
                    && r.channel().equals(action.params().get("channel"))) {
                if (operator == null && !settings.autoRepairAndResumeReplication()) {
                    return GuardrailResult.block(
                            "AUTO_REPAIR_AND_RESUME_REPLICATION is disabled; refusing to repair without an operator");
                }
                Disposition d = DbaRulesEngine.classifyReplicationError(r.lastSqlErrno());
                if (!"repairable".equals(d.disposition())) {
                    return GuardrailResult.block("refusing to repair-and-resume errno " + r.lastSqlErrno()
                            + ": " + d.reason() + ". Repairing would not actually recover this channel.");
                }
                String expected = action.params().get("expect_errno");
                if (expected != null && !expected.equals(String.valueOf(r.lastSqlErrno()))) {
                    return GuardrailResult.block("errno changed since proposal (" + expected + " -> "
                            + r.lastSqlErrno() + "); re-evaluating rather than repairing");
                }
                int remaining = repairBudgetRemainingBySubject.getOrDefault(
                        action.params().get("schema") + "." + action.params().get("table"),
                        settings.maxRepairsPerHour());
                if (remaining <= 0) {
                    return GuardrailResult.block("repair budget exhausted (" + settings.maxRepairsPerHour()
                            + "/hour) on '" + action.params().get("schema") + "." + action.params().get("table")
                            + "'; this is structural, not transient");
                }
            }
        }

        if ("PROVISION_REPLICA".equals(action.commandType())) {
            if (!settings.isRebuildable(m.agentId())) {
                return GuardrailResult.block(m.agentId() + " is not in REBUILDABLE_AGENTS; refusing to "
                        + "provision a node that was not explicitly nominated");
            }
            if (!m.replication().isEmpty()) {
                return GuardrailResult.block("node already has a replication channel; refusing to "
                        + "provision over an existing replica");
            }
        }

        if ("REBUILD_REPLICA".equals(action.commandType())) {
            // Overwrites the node's data: needs either an operator, OR auto-rebuild-replica
            // explicitly enabled (2026-11-25 carve-out - see DbaAuthorityGate). BUG, found and
            // fixed 2026-11-26: this block required operator!=null unconditionally, with no
            // bypass check at all, even after the gate-level carve-out was added - the gate's
            // own auto path always calls guardrailsPass with operator=null, so REBUILD_REPLICA
            // could never actually auto-execute despite auto-rebuild-replica=true; it silently
            // GUARDRAIL_BLOCKed every single cycle instead, with the DETECTED mail already sent
            // and no RESOLVED mail ever following. Re-proved from LIVE state either way, same as
            // before - the bypass only removes the "a human must click" requirement, not the
            // re-verification.
            if (operator == null && !settings.autoRebuildReplica()) {
                return GuardrailResult.block("REBUILD_REPLICA overwrites data and always needs an operator "
                        + "unless vcc.dba.auto-rebuild-replica is enabled");
            }
            if (!settings.isRebuildable(m.agentId())) {
                return GuardrailResult.block(m.agentId() + " is not in REBUILDABLE_AGENTS; refusing to "
                        + "overwrite a node that was not explicitly nominated");
            }
            boolean stillBinlogPurged = m.replication().stream().anyMatch(r ->
                    r.lastIoErrno() != null && r.lastIoErrno() == DbaRulesEngine.BINLOG_PURGED_IO_ERRNO
                            && !"Yes".equals(r.slaveIoRunning()));
            if (!stillBinlogPurged) {
                return GuardrailResult.block(
                        "replica is no longer failing with IO errno 1236; refusing to overwrite its data");
            }
        }

        if ("REPAIR_INNODB_TABLE".equals(action.commandType())) {
            // Rebuilds the table in place (ALTER TABLE ... ENGINE=InnoDB) — can lock/take time
            // on a large table, so unlike the MyISAM/Aria REPAIR_TABLE case this always needs a
            // human, and is re-proved from LIVE state (the table may already be fixed).
            if (operator == null) {
                return GuardrailResult.block("REPAIR_INNODB_TABLE rebuilds the table in place "
                        + "and always needs an operator");
            }
            String schema = action.params().get("schema");
            String table = action.params().get("table");
            boolean stillCorrupt = m.tables().stream().anyMatch(t ->
                    t.schemaName().equals(schema) && t.tableName().equals(table) && t.corrupt());
            if (!stillCorrupt) {
                return GuardrailResult.block(schema + "." + table
                        + " no longer fails CHECK TABLE; refusing to rebuild a healthy table");
            }
        }

        if ("SWAP_RETENTION_PREPARE".equals(action.commandType())
                || "SWAP_RETENTION_FINALIZE".equals(action.commandType())
                || "SWAP_RETENTION_DROP_OLD".equals(action.commandType())) {
            // Three separately-approved steps of the copy-swap retention rebuild (built
            // 2026-11-25 as the safe alternative to a naive copy/truncate/copy-back, which would
            // silently lose any row written during the gap). Every step always needs a human -
            // no whitelist bypass exists for any of the three, same as DELETE_ROWS_WHERE,
            // because FINALIZE renames live tables and DROP_OLD permanently destroys data.
            if (operator == null) {
                return GuardrailResult.block(action.commandType() + " always needs an operator - "
                        + "no auto-approval exists for any step of the copy-swap retention rebuild");
            }
        }

        if ("ONLINE_SCHEMA_NOOP".equals(action.commandType())) {
            // Despite the name (kept to avoid re-touching the rules engine/guardrail wiring that
            // already proposes/gates it for TABLE_BLOAT on InnoDB - see DbaRulesEngine), this is a
            // REAL in-place rebuild (ALTER TABLE ... ENGINE=InnoDB) to reclaim disk space from a
            // bloated-but-healthy table - the same technique as REPAIR_INNODB_TABLE, opposite
            // precondition: it refuses a table that ISN'T bloated rather than one that IS corrupt.
            if (operator == null) {
                return GuardrailResult.block("ONLINE_SCHEMA_NOOP rebuilds the table in place "
                        + "and always needs an operator");
            }
            String schema = action.params().get("schema");
            String table = action.params().get("table");
            boolean stillBloated = m.tables().stream().anyMatch(t ->
                    t.schemaName().equals(schema) && t.tableName().equals(table)
                            && t.bloatRatio() > settings.bloatRatioWarn());
            if (!stillBloated) {
                return GuardrailResult.block(schema + "." + table
                        + " is no longer bloated; refusing to rebuild a table with nothing to reclaim");
            }
        }

        if ("INSTALL_PROCEDURE".equals(action.commandType())) {
            // Operator-authored CREATE PROCEDURE/FUNCTION text - the one command in this system
            // that runs human-written SQL rather than a fixed, parameterized statement. Always
            // needs an operator, no whitelist bypass of any kind, ever - never a candidate for
            // the auto-execute carve-outs DbaAuthorityGate grants a handful of other commands.
            // The agent independently re-validates the SQL shape itself (DbaLocalAgent.
            // validateProcedureSql) rather than trusting that this guardrail already checked it.
            if (operator == null) {
                return GuardrailResult.block(
                        "INSTALL_PROCEDURE always needs an operator — never auto-approved");
            }
        }

        if ("DB_DUMP".equals(action.commandType())) {
            // Not a data-write (doesn't touch DB_WRITE_COMMANDS / split-brain guard - a dump can
            // run on a read-only replica just fine), but still always needs an operator: it's
            // resource-intensive (mysqldump on a live shard) and writes a file to the host's
            // disk, so an unattended automatic trigger could pile up jobs with no one watching.
            if (operator == null) {
                return GuardrailResult.block("DB_DUMP always needs an operator");
            }
        }

        if ("DELETE_ROWS_WHERE".equals(action.commandType())) {
            // Unlike DELETE_OLD_ROWS there is no auto-cleanup-whitelist bypass here: a caller-
            // supplied WHERE condition (for tables with no date column to filter by - the
            // whole reason this command exists) is strictly riskier than a fixed age cutoff, so
            // this always needs a human, with no exceptions.
            if (operator == null) {
                return GuardrailResult.block(
                        "DELETE_ROWS_WHERE always needs an operator — no auto-cleanup-whitelist "
                                + "bypass exists for a caller-supplied condition");
            }
        }

        if ("TRUNCATE_TABLE".equals(action.commandType())) {
            // Whole-table, instant, irreversible data loss - strictly worse than anything else
            // in this file (even SWAP_RETENTION_DROP_OLD only drops a renamed-aside copy). Always
            // needs an operator, no whitelist bypass of any kind, and the operator must have
            // re-typed the exact table name as confirmTable - the same "prove you mean THIS one"
            // idea as DELETE_ROWS_WHERE/DELETE_OLD_ROWS re-proving expectedRowCount, except here
            // there is no row count to re-prove (truncate doesn't care how many rows there are),
            // so the thing re-proved is the table identity itself.
            if (operator == null) {
                return GuardrailResult.block(
                        "TRUNCATE_TABLE always needs an operator — no auto-approval exists for "
                                + "wiping an entire table");
            }
            String table = action.params().get("table");
            String confirmTable = action.params().get("confirmTable");
            if (table == null || !table.equals(confirmTable)) {
                return GuardrailResult.block(
                        "confirmTable does not match the target table; refusing to truncate");
            }
        }

        if ("DELETE_OLD_ROWS".equals(action.commandType())) {
            // Blocked unless an operator is present (same bar as REPAIR_INNODB_TABLE), OR the
            // schema.table is explicitly whitelisted via vcc.dba.auto-cleanup-whitelist. The
            // whitelist is EMPTY by default - nothing auto-approves until the user adds entries.
            String schema = action.params().get("schema");
            String table = action.params().get("table");
            boolean whitelisted = schema != null && table != null
                    && settings.isAutoCleanupWhitelisted(schema, table);
            if (operator == null && !whitelisted) {
                return GuardrailResult.block("DELETE_OLD_ROWS always needs an operator unless "
                        + schema + "." + table + " is in vcc.dba.auto-cleanup-whitelist");
            }
        }

        if ("KILL_CONNECTION".equals(action.commandType())) {
            if (operator == null && !settings.autoKillBlockingSessions()) {
                return GuardrailResult.block(
                        "AUTO_KILL_BLOCKING_SESSIONS is disabled; refusing to end a session without an operator");
            }
            String target = action.params().get("thread_id");
            boolean stillBlocking = m.locks().longTransactions().stream()
                    .anyMatch(t -> t.threadId().equals(target) && t.idle());
            if (!stillBlocking) {
                return GuardrailResult.block("thread " + target + " is no longer an idle blocking "
                        + "transaction; re-evaluating rather than killing a session that may now be doing work");
            }
        }

        if ("KILL_IDLE_CONNECTION".equals(action.commandType())) {
            if (operator == null && !settings.autoKillIdleConnections()) {
                return GuardrailResult.block(
                        "AUTO_KILL_IDLE_CONNECTIONS is disabled; refusing to end a session without an operator");
            }
            String target = action.params().get("thread_id");
            int minIdle = settings.idleConnectionKillSeconds();
            try {
                minIdle = Integer.parseInt(action.params().getOrDefault(
                        "min_idle_seconds", String.valueOf(minIdle)));
            } catch (NumberFormatException ignore) { /* fall back to settings default */ }
            final int minIdleSeconds = minIdle;
            boolean stillEligible = m.sleepSessions().stream()
                    .anyMatch(s -> s.id().equals(target) && s.timeSeconds() >= minIdleSeconds
                            && !settings.isProtectedUser(s.user()));
            if (!stillEligible) {
                return GuardrailResult.block("thread " + target + " is no longer an idle Sleep "
                        + "connection past the kill threshold (or is now a protected user); "
                        + "re-evaluating rather than killing a session that may now be active");
            }
        }

        // KILL_CONNECTION/KILL_IDLE_CONNECTION are exempt from the thread-saturation guardrail:
        // high Threads_running is often exactly the SYMPTOM these relieve, so refusing to act
        // because threads are high would be self-defeating.
        if (!"KILL_CONNECTION".equals(action.commandType())
                && !"KILL_IDLE_CONNECTION".equals(action.commandType())
                && m.globalStatus().threadsRunning() > settings.guardrailMaxThreadsRunning()) {
            return GuardrailResult.block("Threads_running " + m.globalStatus().threadsRunning()
                    + " > " + settings.guardrailMaxThreadsRunning() + "; aborting");
        }

        logger.info("[DBA] guardrail PASS: {} on {} (operator={})",
                action.commandType(), m.agentId(), operator);
        return GuardrailResult.OK;
    }
}
