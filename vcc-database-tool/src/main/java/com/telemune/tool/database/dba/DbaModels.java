package com.telemune.tool.database.dba;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;
import java.util.Map;

/**
 * Plain data carriers mirroring central_brain.py's pydantic models (MetricsPayload,
 * ReplicationStatus, GlobalStatus, LockStatus, TableSpace, CommandSpec, Anomaly, RiskLevel).
 * No Spring, no I/O — stays pure per the spec; {@code collectedAt} is carried as a plain String
 * since rules/guardrails never read it (only phase 3's stale-node detection does, and that
 * uses the ingest wall-clock time, not this field).
 *
 * <p>{@code @JsonProperty} annotations (added in phase 3) map these to the REAL wire format the
 * unmodified {@code DbaLocalAgent.java} collector actually POSTs — snake_case, confirmed
 * against its {@code out.put("agent_id", ...)} etc. calls. Jackson's own naming-strategy
 * mechanism isn't used here (it's awkward to scope to just one controller without affecting
 * every other JSON endpoint in this shared MCP tool-server), so field-by-field annotation is
 * the more contained choice. Annotations are metadata only — this still adds no I/O or Spring
 * dependency, so it doesn't compromise the "pure" requirement that matters here: no behaviour
 * depends on a framework, only the wire-format label does.
 */
public final class DbaModels {

    private DbaModels() {
    }

    public enum RiskLevel { LOW, MEDIUM, HIGH }

    public record ReplicationStatus(
            @JsonProperty("channel") String channel,
            @JsonProperty("slave_io_running") String slaveIoRunning,
            @JsonProperty("slave_sql_running") String slaveSqlRunning,
            @JsonProperty("seconds_behind_master") Integer secondsBehindMaster,
            @JsonProperty("last_io_errno") Integer lastIoErrno,
            @JsonProperty("last_sql_errno") Integer lastSqlErrno,
            @JsonProperty("last_error") String lastError) {

        public ReplicationStatus {
            if (channel == null) channel = "default";
        }
    }

    public record GlobalStatus(
            @JsonProperty("threads_running") int threadsRunning,
            @JsonProperty("threads_connected") int threadsConnected,
            @JsonProperty("slow_queries") int slowQueries,
            @JsonProperty("uptime") long uptime,
            @JsonProperty("aborted_connects") int abortedConnects,
            @JsonProperty("questions") long questions,
            // Cumulative since server start (Innodb_deadlocks) - report-only (CLAUDE.md §6:
            // "1205/1213 lock wait / deadlock -> ... report deadlock section"), never auto-fixed:
            // a deadlock already self-resolved by the time it's visible here (InnoDB already
            // rolled back the loser), there is nothing left to DO about it, only to tell a human.
            // Boxed (not primitive long) so pre-existing fixture JSON missing this brand-new
            // field deserializes as null -> normalized to 0L below, instead of hard-failing.
            @JsonProperty("innodb_deadlocks") Long innodbDeadlocksBoxed,
            // Boxed/nullable for the same reason as innodbDeadlocksBoxed: pre-existing fixture
            // JSON predating this field deserializes as null -> normalized to 0 (treated as
            // "unknown/unlimited", never as "already over the limit").
            @JsonProperty("max_connections") Long maxConnectionsBoxed) {
        public GlobalStatus {
            if (innodbDeadlocksBoxed == null) innodbDeadlocksBoxed = 0L;
            if (maxConnectionsBoxed == null) maxConnectionsBoxed = 0L;
        }

        public long innodbDeadlocks() {
            return innodbDeadlocksBoxed;
        }

        public long maxConnections() {
            return maxConnectionsBoxed;
        }

        /** -1 if max_connections wasn't collected (treated as "don't know", never as "high"). */
        public double connectionsUsedPct() {
            if (maxConnectionsBoxed <= 0) return -1.0;
            return (threadsConnected * 100.0) / maxConnectionsBoxed;
        }
    }

    /** One idle (COMMAND='Sleep') PROCESSLIST row, reported by the agent for the
     *  too-many-connections playbook (CLAUDE.md §6: "kill idle Sleep connections older than
     *  threshold, non-protected users"). The agent itself already excludes its own connection
     *  (ID<>CONNECTION_ID()) before reporting these - see DbaLocalAgent's collector. */
    public record SleepSession(
            @JsonProperty("id") String id,
            @JsonProperty("user") String user,
            @JsonProperty("time") int timeSeconds) {
    }

    /** One row of the agent's top-10-largest-tables sweep (information_schema.TABLES,
     *  DATA_LENGTH+INDEX_LENGTH), used by the disk-high cleanup workflow. */
    public record TableSizeInfo(
            @JsonProperty("schema_name") String schemaName,
            @JsonProperty("table_name") String tableName,
            @JsonProperty("engine") String engine,
            @JsonProperty("size_mb") long sizeMb) {
    }

    /** Mirrors DiskStatus — both byte fields nullable (collector may not report disk usage).
     *  {@code topTables} is the agent's top-10-largest-tables sweep, added for the disk-high
     *  cleanup workflow; always collected by the agent (cheap metadata query), regardless of
     *  whether disk usage is currently high. */
    public record DiskStatus(
            @JsonProperty("total_bytes") Long totalBytes,
            @JsonProperty("free_bytes") Long freeBytes,
            @JsonProperty("top_tables") List<TableSizeInfo> topTables) {
        public DiskStatus {
            if (topTables == null) topTables = List.of();
        }

        /** Used percentage of the datadir filesystem, or -1 if not collected. */
        public double usedPct() {
            if (totalBytes == null || totalBytes <= 0 || freeBytes == null) return -1.0;
            return (1.0 - ((double) freeBytes / (double) totalBytes)) * 100.0;
        }
    }

    public record BlockedWaiter(
            @JsonProperty("id") String id, @JsonProperty("time") int time,
            @JsonProperty("state") String state, @JsonProperty("info") String info) {
    }

    public record LongTransaction(
            @JsonProperty("thread_id") String threadId,
            @JsonProperty("age_seconds") int ageSeconds,
            @JsonProperty("idle") boolean idle) {
    }

    public record LockStatus(
            @JsonProperty("blocked_waiters") List<BlockedWaiter> blockedWaiters,
            @JsonProperty("long_transactions") List<LongTransaction> longTransactions) {
        public LockStatus {
            if (blockedWaiters == null) blockedWaiters = List.of();
            if (longTransactions == null) longTransactions = List.of();
        }
    }

    public record TableSpace(
            @JsonProperty("schema_name") String schemaName,
            @JsonProperty("table_name") String tableName,
            @JsonProperty("engine") String engine,
            @JsonProperty("data_length") long dataLength,
            @JsonProperty("data_free") long dataFree,
            @JsonProperty("corrupt") boolean corrupt,
            @JsonProperty("check_msg") String checkMsg) {
        /** Mirrors TableSpace.bloat_ratio — data_free / (data_length + data_free), 0 if empty. */
        public double bloatRatio() {
            long total = dataLength + dataFree;
            return total == 0 ? 0.0 : (double) dataFree / total;
        }
    }

    public record MetricsPayload(
            @JsonProperty("agent_id") String agentId,
            @JsonProperty("site_id") String siteId,
            @JsonProperty("node_role") String nodeRole,
            @JsonProperty("read_only") boolean readOnly,
            @JsonProperty("collected_at") String collectedAt,
            @JsonProperty("replication") List<ReplicationStatus> replication,
            @JsonProperty("global_status") GlobalStatus globalStatus,
            @JsonProperty("disk") DiskStatus disk,
            @JsonProperty("locks") LockStatus locks,
            @JsonProperty("tables") List<TableSpace> tables,
            @JsonProperty("sleep_sessions") List<SleepSession> sleepSessions,
            @JsonProperty("telemetry_errors") List<String> telemetryErrors) {
        public MetricsPayload {
            if (replication == null) replication = List.of();
            if (globalStatus == null) globalStatus = new GlobalStatus(0, 0, 0, 0, 0, 0, 0L, 0L);
            if (disk == null) disk = new DiskStatus(null, null, List.of());
            if (locks == null) locks = new LockStatus(List.of(), List.of());
            if (tables == null) tables = List.of();
            if (sleepSessions == null) sleepSessions = List.of();
            if (telemetryErrors == null) telemetryErrors = List.of();
        }
    }

    /** A parameterized, allow-listed action. NEVER a raw shell string — mirrors CommandSpec. */
    public record CommandSpec(
            @JsonProperty("command_type") String commandType,
            @JsonProperty("params") Map<String, String> params,
            @JsonProperty("target_agent_url") String targetAgentUrl) {
        public CommandSpec {
            if (params == null) params = Map.of();
        }

        public CommandSpec(String commandType, Map<String, String> params) {
            this(commandType, params, null);
        }

        public CommandSpec withTargetAgentUrl(String url) {
            return new CommandSpec(commandType, params, url);
        }
    }

    public record Anomaly(String code, RiskLevel risk, RiskLevel severity, String subject,
                           String summary, CommandSpec suggestedCommand) {
    }

    /** Advisory Tier-2 opinion from vcc-mcp-client's DbaDiagnosisService — mirrors Diagnosis.
     *  {@code rootCause} is literally "LLM unavailable" on any failure (see that service's own
     *  javadoc), which is what {@code DbaRulesEngine.effectiveRisk}'s fail-safe check matches on. */
    public record Diagnosis(String rootCause, double confidence, String risk, String reasoning,
                             CommandSpec recommendedAction) {
        public static Diagnosis unavailable(String reason) {
            return new Diagnosis("LLM unavailable", 0.0, "HIGH", reason, null);
        }
    }
}
