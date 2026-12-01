package com.telemune.tool.database.dba;

import java.util.Set;

/**
 * Phase 2 — the subset of central_brain.py's {@code Settings} that the pure rules/guardrails
 * functions actually read. Passed in explicitly (not a hidden global, unlike the Python module's
 * module-level {@code SETTINGS}) so {@link DbaRulesEngine} and {@link DbaGuardrails} stay pure
 * and independently testable without mutating shared state between tests — a deliberate
 * IMPLEMENTATION difference from the Python source, not a BEHAVIOUR difference: every threshold
 * and default value below is copied verbatim from {@code Settings}' field defaults.
 */
public record DbaRulesSettings(
        int replicationLagWarnSeconds,
        int threadsRunningWarn,
        double bloatRatioWarn,
        long bloatMinDataBytes,
        int guardrailMaxLagSeconds,
        int guardrailMaxThreadsRunning,
        boolean autoSkipReplicationErrors,
        int maxSkipsPerHour,
        boolean autoKillBlockingSessions,
        int maxRepairsPerHour,
        Set<String> rebuildableAgents,
        String provisionSchemas,
        double diskHighThresholdPct,
        Set<String> autoCleanupWhitelist,
        boolean autoStartReplication,
        boolean autoRebuildReplica,
        boolean autoRepairAndResumeReplication,
        boolean autoKillIdleConnections,
        double connectionsHighPct,
        int idleConnectionKillSeconds,
        Set<String> protectedUsers
) {
    public static DbaRulesSettings defaults() {
        return new DbaRulesSettings(
                120,              // replication_lag_warn_s
                80,               // threads_running_warn
                0.30,             // bloat_ratio_warn
                100L * 1024 * 1024, // bloat_min_data_bytes
                10,               // guardrail_max_lag_s
                30,               // guardrail_max_threads_running
                false,            // auto_skip_replication_errors
                5,                // max_skips_per_hour
                false,            // auto_kill_blocking_sessions
                3,                // max_repairs_per_hour
                Set.of(),         // rebuildable_agents
                "",               // provision_schemas
                90.0,             // disk_high_threshold_pct
                Set.of(),         // auto_cleanup_whitelist - EMPTY by default: nothing auto-approves
                false,            // auto_start_replication
                false,            // auto_rebuild_replica
                false,            // auto_repair_and_resume_replication
                false,            // auto_kill_idle_connections
                90.0,             // connections_high_pct
                300,              // idle_connection_kill_seconds (CLAUDE.md load.killable min-seconds)
                Set.of()          // protected_users - EMPTY by default, see vcc.dba.protected-users
        );
    }

    public boolean isRebuildable(String agentId) {
        return rebuildableAgents.contains(agentId);
    }

    public boolean isAutoCleanupWhitelisted(String schema, String table) {
        return autoCleanupWhitelist.contains(schema + "." + table);
    }

    public boolean isProtectedUser(String user) {
        return user != null && protectedUsers.contains(user);
    }
}
