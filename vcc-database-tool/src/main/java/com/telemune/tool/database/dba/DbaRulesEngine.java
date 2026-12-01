package com.telemune.tool.database.dba;

import com.telemune.tool.database.dba.DbaModels.Anomaly;
import com.telemune.tool.database.dba.DbaModels.BlockedWaiter;
import com.telemune.tool.database.dba.DbaModels.CommandSpec;
import com.telemune.tool.database.dba.DbaModels.LongTransaction;
import com.telemune.tool.database.dba.DbaModels.MetricsPayload;
import com.telemune.tool.database.dba.DbaModels.ReplicationStatus;
import com.telemune.tool.database.dba.DbaModels.RiskLevel;
import com.telemune.tool.database.dba.DbaModels.TableSpace;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Phase 2 of docs/dba-port-spec.md — pure, no-I/O port of {@code central_brain.py}'s
 * {@code evaluate_rules} and {@code classify_replication_error}. Reproduces behaviour; this is
 * NOT a reinterpretation. Where this file and the Python disagree, the Python
 * ({@code DBAgent/central/central_brain.py}) is the bug report, not this one.
 *
 * <p>Skip/repair budgets are the one place this port's SIGNATURE differs from the Python: the
 * Python reads module-level mutable history dicts ({@code _SKIP_HISTORY}/{@code _REPAIR_HISTORY})
 * internally. That can't be pure. Here the caller supplies the already-computed "remaining this
 * hour" count per channel/subject (see {@link #evaluateRules}'s map parameters) — the actual
 * 1-hour sliding-window bookkeeping belongs in {@code DbaStateStore} (phase 3), not here. A
 * channel/subject absent from the map means "no history yet", i.e. full budget — exactly what
 * Python's {@code skip_budget_remaining}/{@code repair_budget_remaining} return when their
 * history dict has no entries for that key.
 */
public final class DbaRulesEngine {

    private DbaRulesEngine() {
    }

    /** disposition in {none, skippable, repairable, structural, unknown} — classify_replication_error. */
    public record Disposition(String disposition, String reason) {
    }

    // Skipping discards a transaction the master applied — only defensible when the row is
    // already in the state the master wants (transient divergence on an idempotent workload).
    private static final Map<Integer, String> SKIPPABLE_SQL_ERRNOS = Map.of(
            1062, "duplicate key - row already present at the desired state",
            1032, "row not found - delete/update of an already-absent row"
    );

    // Schema drift. Skipping these does NOT recover the channel — the next statement hits the
    // same missing/mismatched object, discarding real data forever while appearing to progress.
    private static final Map<Integer, String> NEVER_SKIP_SQL_ERRNOS = Map.ofEntries(
            Map.entry(1146, "table does not exist on this replica - schema is out of sync"),
            Map.entry(1050, "table already exists - conflicting DDL"),
            Map.entry(1051, "unknown table - conflicting DDL"),
            Map.entry(1054, "unknown column - schema drift"),
            Map.entry(1049, "unknown database - schema drift"),
            Map.entry(1091, "cannot drop; object missing - schema drift")
    );

    // Storage-level damage to a MyISAM/Aria table. Nothing is discarded by fixing these: the
    // table is rebuilt, then the SAME transaction is applied.
    private static final Map<Integer, String> REPAIRABLE_SQL_ERRNOS = Map.of(
            1194, "table is marked as crashed and should be repaired",
            1195, "table is marked as crashed and the last repair failed",
            1034, "incorrect key file for table; index needs rebuilding",
            126, "index file for the table is corrupt",
            145, "table file is marked as crashed"
    );

    /** The master no longer has the binlogs this replica needs — a plain START can never recover it. */
    public static final int BINLOG_PURGED_IO_ERRNO = 1236;

    public static Disposition classifyReplicationError(Integer errno) {
        if (errno == null || errno == 0) {
            return new Disposition("none", "threads stopped without a SQL error");
        }
        if (REPAIRABLE_SQL_ERRNOS.containsKey(errno)) {
            return new Disposition("repairable", REPAIRABLE_SQL_ERRNOS.get(errno));
        }
        if (SKIPPABLE_SQL_ERRNOS.containsKey(errno)) {
            return new Disposition("skippable", SKIPPABLE_SQL_ERRNOS.get(errno));
        }
        if (NEVER_SKIP_SQL_ERRNOS.containsKey(errno)) {
            return new Disposition("structural", NEVER_SKIP_SQL_ERRNOS.get(errno));
        }
        return new Disposition("unknown", "unclassified SQL error " + errno);
    }

    private static final Pattern TABLE_IN_ERROR = Pattern.compile("[Tt]able '([^']+)'");
    private static final Pattern DEFAULT_DB_IN_ERROR = Pattern.compile("Default database: '([^']+)'");
    private static final Pattern VALID_IDENT = Pattern.compile("[A-Za-z0-9_]{1,64}");
    private static final String[] TABLE_FILE_SUFFIXES = {".MYI", ".MYD", ".MAI", ".MAD", ".frm", ".ibd"};

    /** Pulls (schema, table) out of a replication error message. Empty if it can't be parsed to
     *  two clean identifiers — the caller must then escalate rather than guess at a table name. */
    static Optional<String[]> parseCrashedTable(String errorText) {
        if (errorText == null) return Optional.empty();
        Matcher m = TABLE_IN_ERROR.matcher(errorText);
        if (!m.find()) return Optional.empty();

        String raw = m.group(1).strip();
        int start = 0;
        while (start < raw.length() && (raw.charAt(start) == '.' || raw.charAt(start) == '/')) start++;
        raw = raw.substring(start).replace("/", ".");

        for (String suffix : TABLE_FILE_SUFFIXES) {
            if (raw.toUpperCase().endsWith(suffix.toUpperCase())) {
                raw = raw.substring(0, raw.length() - suffix.length());
            }
        }

        String[] rawParts = raw.split("\\.");
        List<String> parts = new ArrayList<>();
        for (String p : rawParts) {
            String stripped = stripBackticks(p);
            if (!stripped.isEmpty()) parts.add(stripped);
        }

        if (parts.size() == 1) {
            Matcher dbm = DEFAULT_DB_IN_ERROR.matcher(errorText);
            if (!dbm.find()) return Optional.empty();
            parts = List.of(dbm.group(1), parts.get(0));
        }
        if (parts.size() != 2) return Optional.empty();
        for (String p : parts) {
            if (!VALID_IDENT.matcher(p).matches()) return Optional.empty();
        }
        return Optional.of(parts.toArray(new String[0]));
    }

    private static String stripBackticks(String s) {
        int from = 0, to = s.length();
        while (from < to && s.charAt(from) == '`') from++;
        while (to > from && s.charAt(to - 1) == '`') to--;
        return s.substring(from, to);
    }

    /**
     * Cheap, explainable, hard-threshold checks — port of {@code evaluate_rules}. Runs over
     * every field of the payload; order of checks (and therefore order of returned anomalies)
     * matches the Python function exactly.
     *
     * @param skipBudgetRemainingByChannel remaining skips this hour, keyed by replication channel;
     *                                     absent key = full budget ({@code settings.maxSkipsPerHour()}).
     * @param repairBudgetRemainingBySubject remaining repairs this hour, keyed by "schema.table";
     *                                       absent key = full budget ({@code settings.maxRepairsPerHour()}).
     */
    public static List<Anomaly> evaluateRules(MetricsPayload m, DbaRulesSettings settings,
                                               Map<String, Integer> skipBudgetRemainingByChannel,
                                               Map<String, Integer> repairBudgetRemainingBySubject) {
        List<Anomaly> anomalies = new ArrayList<>();

        // Telemetry we could not collect — reported explicitly so "blind" never looks "healthy".
        for (String err : m.telemetryErrors()) {
            String subject = err.contains(":") ? err.substring(0, err.indexOf(':')) : null;
            anomalies.add(new Anomaly("TELEMETRY_BLIND", RiskLevel.MEDIUM, RiskLevel.HIGH, subject,
                    "Collector could not read telemetry: " + err,
                    new CommandSpec("COLLECT_THREAD_DUMP", Map.of("reason", "telemetry_unavailable"))));
        }

        // A node supposed to be a replica but with no replication channel at all — only ever
        // raised for nodes explicitly nominated rebuildable; never inferred from telemetry alone.
        if (m.replication().isEmpty() && settings.isRebuildable(m.agentId())) {
            String schemas = settings.provisionSchemas().strip();
            if (schemas.isEmpty()) {
                anomalies.add(new Anomaly("REPLICA_NOT_CONFIGURED", RiskLevel.HIGH, RiskLevel.HIGH, null,
                        m.agentId() + " is listed as rebuildable but has no replication channel, and "
                                + "PROVISION_SCHEMAS is not set", null));
            } else {
                anomalies.add(new Anomaly("REPLICA_NOT_CONFIGURED", RiskLevel.HIGH, RiskLevel.MEDIUM,
                        m.agentId(),
                        m.agentId() + " has no replication channel; it can be built into a replica of "
                                + "the configured master (schemas: " + schemas + "). This DUMPS the master "
                                + "and LOADS it here - always human-approved.",
                        new CommandSpec("PROVISION_REPLICA", Map.of("schemas", schemas))));
            }
        }

        // Replication lag / breakage.
        for (ReplicationStatus r : m.replication()) {
            if ("No".equals(r.slaveIoRunning()) || "No".equals(r.slaveSqlRunning())) {
                Disposition d = classifyReplicationError(r.lastSqlErrno());
                int skipBudget = skipBudgetRemainingByChannel.getOrDefault(r.channel(), settings.maxSkipsPerHour());

                boolean binlogPurged = r.lastIoErrno() != null && r.lastIoErrno() == BINLOG_PURGED_IO_ERRNO
                        && !"Yes".equals(r.slaveIoRunning());

                CommandSpec cmd;
                RiskLevel risk;
                String note;
                if (binlogPurged) {
                    if (settings.isRebuildable(m.agentId())) {
                        cmd = new CommandSpec("REBUILD_REPLICA", Map.of("channel", r.channel()));
                        risk = RiskLevel.HIGH;
                        note = "the master purged binlogs this replica needs (IO errno 1236); START cannot "
                                + "recover it. REBUILD re-seeds ALL user schemas from the master and "
                                + "OVERWRITES this node's data - approve only if this replica holds nothing "
                                + "the master lacks";
                    } else {
                        cmd = new CommandSpec("REPLICATION_STATUS", Map.of("channel", r.channel()));
                        risk = RiskLevel.HIGH;
                        note = "the master purged binlogs this replica needs (IO errno 1236); it must be "
                                + "re-seeded, but " + m.agentId() + " is not in REBUILDABLE_AGENTS so no "
                                + "rebuild is offered";
                    }
                } else if (d.disposition().equals("none")) {
                    // Threads stopped cleanly (maintenance, restart). Restarting is lossless,
                    // idempotent and trivially reversible — LOW risk, eligible for autonomous run.
                    cmd = new CommandSpec("REPLICATION_START", Map.of("channel", r.channel()));
                    risk = RiskLevel.LOW;
                    note = "no SQL error; a clean START is lossless";
                } else if (d.disposition().equals("repairable")) {
                    Optional<String[]> target = parseCrashedTable(r.lastError());
                    if (target.isEmpty()) {
                        cmd = new CommandSpec("REPLICATION_STATUS", Map.of("channel", r.channel()));
                        risk = RiskLevel.HIGH;
                        note = d.reason() + ", but the table name could not be parsed from the error; "
                                + "refusing to guess";
                    } else {
                        String subject = target.get()[0] + "." + target.get()[1];
                        int repairBudget = repairBudgetRemainingBySubject.getOrDefault(subject, settings.maxRepairsPerHour());
                        if (repairBudget <= 0) {
                            cmd = new CommandSpec("REPLICATION_STATUS", Map.of("channel", r.channel()));
                            risk = RiskLevel.HIGH;
                            note = subject + " has been repaired " + settings.maxRepairsPerHour()
                                    + "x this hour; repeated corruption is a hardware/filesystem fault, "
                                    + "not a repair candidate";
                        } else {
                            cmd = new CommandSpec("REPAIR_AND_RESUME_REPLICATION", Map.of(
                                    "channel", r.channel(), "schema", target.get()[0], "table", target.get()[1],
                                    "expect_errno", String.valueOf(r.lastSqlErrno())));
                            // On a replica the master still holds the authoritative copy, so a
                            // failed repair costs a re-seed, not data. On a writer there is no
                            // second copy — require a human.
                            risk = m.readOnly() ? RiskLevel.LOW : RiskLevel.MEDIUM;
                            String writerWarning = m.readOnly() ? ""
                                    : "; node is a WRITER - repair may lose rows with no second copy";
                            note = d.reason() + "; repair " + subject + " then resume (" + repairBudget
                                    + " repairs left this hour)" + writerWarning;
                        }
                    }
                } else if (d.disposition().equals("skippable") && skipBudget > 0) {
                    // Offer the skip, but never automatically: risk HIGH always needs a human.
                    cmd = new CommandSpec("REPLICATION_SKIP_ONE", Map.of(
                            "channel", r.channel(), "expect_errno", String.valueOf(r.lastSqlErrno())));
                    risk = RiskLevel.HIGH;
                    note = d.reason() + ". Skipping DISCARDS this transaction - only do it if you have "
                            + "verified the replica is already in the desired state (" + skipBudget
                            + " skips left this hour)";
                } else if (d.disposition().equals("skippable")) {
                    cmd = new CommandSpec("REPLICATION_STATUS", Map.of("channel", r.channel()));
                    risk = RiskLevel.HIGH;
                    note = "skip budget exhausted - repeated skips indicate a structural fault";
                } else {
                    // structural / unknown: never skip. Collect evidence and escalate.
                    cmd = new CommandSpec("REPLICATION_STATUS", Map.of("channel", r.channel()));
                    risk = RiskLevel.HIGH;
                    note = "NOT auto-recoverable: " + d.reason();
                }

                String summary = "Replication stopped on '" + r.channel() + "' (IO=" + r.slaveIoRunning()
                        + " SQL=" + r.slaveSqlRunning() + " errno=" + r.lastSqlErrno() + "): "
                        + (r.lastError() != null ? r.lastError() : "no error text") + " -- " + note;
                anomalies.add(new Anomaly("REPL_STOPPED", risk, RiskLevel.HIGH, r.channel(), summary, cmd));
            } else if (orZero(r.secondsBehindMaster()) > settings.replicationLagWarnSeconds()) {
                anomalies.add(new Anomaly("REPL_LAG", RiskLevel.MEDIUM, RiskLevel.MEDIUM, r.channel(),
                        "Replication lag " + r.secondsBehindMaster() + "s on '" + r.channel() + "'",
                        new CommandSpec("COLLECT_THREAD_DUMP", Map.of("reason", "replication_lag"))));
            }
        }

        // Thread saturation.
        if (m.globalStatus().threadsRunning() > settings.threadsRunningWarn()) {
            anomalies.add(new Anomaly("THREADS_HIGH", RiskLevel.MEDIUM, RiskLevel.MEDIUM, null,
                    "Threads_running " + m.globalStatus().threadsRunning() + " > " + settings.threadsRunningWarn(),
                    new CommandSpec("COLLECT_THREAD_DUMP", Map.of("reason", "thread_saturation"))));
        }

        // Too many connections (CLAUDE.md §6: 1040 -> kill idle Sleep connections older than
        // threshold, non-protected users). max_connections==0 means not collected ("don't know"),
        // never treated as "already over".
        double connPct = m.globalStatus().connectionsUsedPct();
        if (connPct >= 0 && connPct >= settings.connectionsHighPct()) {
            List<DbaModels.SleepSession> candidates = m.sleepSessions().stream()
                    .filter(s -> s.timeSeconds() >= settings.idleConnectionKillSeconds())
                    .filter(s -> !settings.isProtectedUser(s.user()))
                    .sorted(Comparator.comparingInt(DbaModels.SleepSession::timeSeconds).reversed())
                    .toList();
            if (!candidates.isEmpty()) {
                DbaModels.SleepSession victim = candidates.get(0);
                anomalies.add(new Anomaly("CONN_LIMIT_HIGH", RiskLevel.HIGH, RiskLevel.HIGH, victim.id(),
                        "Connections at " + String.format("%.1f", connPct) + "% of max_connections ("
                                + m.globalStatus().threadsConnected() + "/" + m.globalStatus().maxConnections()
                                + "). Killing thread " + victim.id() + " (user=" + victim.user() + ", idle "
                                + victim.timeSeconds() + "s, Sleep) to relieve pressure.",
                        new CommandSpec("KILL_IDLE_CONNECTION", Map.of(
                                "thread_id", victim.id(),
                                "min_idle_seconds", String.valueOf(settings.idleConnectionKillSeconds())))));
            } else {
                anomalies.add(new Anomaly("CONN_LIMIT_HIGH", RiskLevel.HIGH, RiskLevel.HIGH, null,
                        "Connections at " + String.format("%.1f", connPct) + "% of max_connections ("
                                + m.globalStatus().threadsConnected() + "/" + m.globalStatus().maxConnections()
                                + "). No safely-killable idle Sleep connection found (all active, "
                                + "too young, or protected) - inspect PROCESSLIST directly.",
                        new CommandSpec("COLLECT_THREAD_DUMP", Map.of("reason", "connection_limit_no_candidate"))));
            }
        }

        // Table/row lock contention.
        List<BlockedWaiter> waiters = m.locks().blockedWaiters();
        if (!waiters.isEmpty()) {
            String waiterSummary = waiters.stream().limit(3)
                    .map(w -> "id=" + w.id() + " waiting " + w.time() + "s (" + w.state() + ")")
                    .reduce((a, b) -> a + "; " + b).orElse("");
            List<LongTransaction> idleBlockers = m.locks().longTransactions().stream()
                    .filter(LongTransaction::idle)
                    .sorted(Comparator.comparingInt(LongTransaction::ageSeconds).reversed())
                    .toList();
            if (!idleBlockers.isEmpty()) {
                LongTransaction culprit = idleBlockers.get(0);
                anomalies.add(new Anomaly("TABLE_LOCKED", RiskLevel.HIGH, RiskLevel.HIGH, culprit.threadId(),
                        waiters.size() + " session(s) blocked on a lock: " + waiterSummary + ". Thread "
                                + culprit.threadId() + " has been idle in an open transaction for "
                                + culprit.ageSeconds() + "s and is the likely cause.",
                        new CommandSpec("KILL_CONNECTION", Map.of("thread_id", culprit.threadId()))));
            } else {
                anomalies.add(new Anomaly("TABLE_LOCKED", RiskLevel.HIGH, RiskLevel.HIGH, null,
                        waiters.size() + " session(s) blocked on a lock: " + waiterSummary + ". No clearly "
                                + "idle blocking transaction was found - inspect PROCESSLIST directly before acting.",
                        new CommandSpec("COLLECT_THREAD_DUMP", Map.of("reason", "table_lock_no_clear_blocker"))));
            }
        }

        // Crashed/corrupt tables. MyISAM/Aria: REPAIR TABLE is lossless-ish and engine-local,
        // genuinely safe autonomous write. InnoDB does NOT support REPAIR TABLE at all (it is a
        // documented no-op there) — the remedy instead is rebuilding the table in place via
        // ALTER TABLE ... ENGINE=InnoDB (REPAIR_INNODB_TABLE), which never leaves InnoDB. That
        // rebuild can lock/take time on a large table, so it is MEDIUM risk and always goes
        // through an operator, unlike the MyISAM/Aria case.
        for (TableSpace t : m.tables()) {
            if (t.corrupt()) {
                String engine = t.engine() == null ? "" : t.engine().toUpperCase();
                CommandSpec cmd;
                RiskLevel risk;
                if (engine.equals("INNODB")) {
                    cmd = new CommandSpec("REPAIR_INNODB_TABLE",
                            Map.of("schema", t.schemaName(), "table", t.tableName()));
                    risk = RiskLevel.MEDIUM;
                } else {
                    cmd = new CommandSpec("REPAIR_TABLE",
                            Map.of("schema", t.schemaName(), "table", t.tableName()));
                    risk = RiskLevel.LOW;
                }
                anomalies.add(new Anomaly("TABLE_CORRUPT", risk, RiskLevel.HIGH,
                        t.schemaName() + "." + t.tableName(),
                        t.schemaName() + "." + t.tableName() + " (" + t.engine() + ") failed CHECK TABLE: "
                                + (t.checkMsg() != null ? t.checkMsg() : "marked as crashed"),
                        cmd));
            }
        }

        // Disk usage high — surface the top-10 largest tables as cleanup candidates. Read-only:
        // INSPECT_TABLE_FOR_CLEANUP only shows the list on the dashboard, it never deletes
        // anything by itself. The actual DELETE_OLD_ROWS is only ever reached through the
        // preview -> approve flow in DbaActionController/DbaGuardrails.
        double usedPct = m.disk().usedPct();
        if (usedPct >= settings.diskHighThresholdPct()) {
            List<DbaModels.TableSizeInfo> topTables = m.disk().topTables();
            String summary = "Disk usage " + Math.round(usedPct) + "% on " + m.agentId()
                    + " (threshold " + Math.round(settings.diskHighThresholdPct()) + "%)"
                    + (topTables.isEmpty() ? "" : "; largest table: " + topTables.get(0).schemaName()
                            + "." + topTables.get(0).tableName() + " (" + topTables.get(0).sizeMb() + " MB)");
            anomalies.add(new Anomaly("DISK_HIGH_WITH_CANDIDATES", RiskLevel.MEDIUM, RiskLevel.HIGH,
                    m.agentId(), summary,
                    new CommandSpec("INSPECT_TABLE_FOR_CLEANUP", Map.of("agent_id", m.agentId()))));
        }

        // Table bloat / fragmentation.
        for (TableSpace t : m.tables()) {
            if (t.bloatRatio() > settings.bloatRatioWarn() && t.dataLength() >= settings.bloatMinDataBytes()) {
                String engine = t.engine() == null ? "" : t.engine().toUpperCase();
                CommandSpec cmd;
                RiskLevel risk;
                if (engine.equals("INNODB")) {
                    // InnoDB defrag == online schema change -> HIGH risk, gated.
                    cmd = new CommandSpec("ONLINE_SCHEMA_NOOP", Map.of("schema", t.schemaName(), "table", t.tableName()));
                    risk = RiskLevel.HIGH;
                } else if (engine.equals("MYISAM") || engine.equals("ARIA")) {
                    cmd = new CommandSpec("OPTIMIZE_TABLE", Map.of("schema", t.schemaName(), "table", t.tableName()));
                    risk = RiskLevel.LOW;
                } else {
                    cmd = null;
                    risk = RiskLevel.MEDIUM;
                }
                anomalies.add(new Anomaly("TABLE_BLOAT", risk, RiskLevel.LOW,
                        t.schemaName() + "." + t.tableName(),
                        t.schemaName() + "." + t.tableName() + " bloat "
                                + Math.round(t.bloatRatio() * 100) + "% (" + engine + ")", cmd));
            }
        }

        return anomalies;
    }

    private static int orZero(Integer i) {
        return i == null ? 0 : i;
    }

    private static final Set<String> LLM_UNUSABLE_ROOT_CAUSES =
            Set.of("diagnosis error", "LLM unavailable", "unknown");

    /**
     * Port of {@code effective_risk} — the authority-deciding risk. The deterministic Tier-1
     * classification is the floor. A SUCCESSFUL LLM diagnosis may RAISE the risk (never lower
     * it) — it is allowed to veto, never to authorise. A failed/unavailable LLM is ignored
     * entirely: its fail-safe HIGH must not silently disable autonomy Tier-1 already justified.
     */
    public static RiskLevel effectiveRisk(RiskLevel tier1, DbaModels.Diagnosis dx, boolean llmRiskVeto) {
        boolean llmUsable = dx.confidence() > 0 && !LLM_UNUSABLE_ROOT_CAUSES.contains(dx.rootCause());
        if (!llmUsable || !llmRiskVeto) {
            return tier1;
        }
        RiskLevel dxRisk;
        try {
            dxRisk = RiskLevel.valueOf(dx.risk());
        } catch (IllegalArgumentException e) {
            return tier1; // an unparseable risk string is itself untrustworthy — ignore it
        }
        return severityOrder(tier1) >= severityOrder(dxRisk) ? tier1 : dxRisk;
    }

    private static int severityOrder(RiskLevel r) {
        return switch (r) { case LOW -> 0; case MEDIUM -> 1; case HIGH -> 2; };
    }
}
