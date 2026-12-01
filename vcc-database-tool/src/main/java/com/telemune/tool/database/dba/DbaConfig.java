package com.telemune.tool.database.dba;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Wires {@link DbaRulesSettings} and {@link DbaGateSettings} as Spring beans, reading from
 * {@code application.properties}/{@code db-tool.properties} with the SAME defaults
 * {@code central_brain.py}'s {@code Settings} class uses for its own env-var-backed fields, so
 * an unconfigured deployment behaves identically to an unconfigured Python one.
 */
@Configuration
public class DbaConfig {

    @Bean
    public DbaRulesSettings dbaRulesSettings(
            @Value("${vcc.dba.replication-lag-warn-seconds:120}") int replicationLagWarnSeconds,
            @Value("${vcc.dba.threads-running-warn:80}") int threadsRunningWarn,
            @Value("${vcc.dba.bloat-ratio-warn:0.30}") double bloatRatioWarn,
            @Value("${vcc.dba.bloat-min-data-bytes:104857600}") long bloatMinDataBytes,
            @Value("${vcc.dba.guardrail-max-lag-seconds:10}") int guardrailMaxLagSeconds,
            @Value("${vcc.dba.guardrail-max-threads-running:30}") int guardrailMaxThreadsRunning,
            @Value("${vcc.dba.auto-skip-replication-errors:false}") boolean autoSkipReplicationErrors,
            @Value("${vcc.dba.max-skips-per-hour:5}") int maxSkipsPerHour,
            @Value("${vcc.dba.auto-kill-blocking-sessions:false}") boolean autoKillBlockingSessions,
            @Value("${vcc.dba.max-repairs-per-hour:3}") int maxRepairsPerHour,
            @Value("${vcc.dba.rebuildable-agents:}") String rebuildableAgentsCsv,
            @Value("${vcc.dba.provision-schemas:}") String provisionSchemas,
            @Value("${vcc.dba.disk-high-threshold-pct:90}") double diskHighThresholdPct,
            @Value("${vcc.dba.auto-cleanup-whitelist:}") String autoCleanupWhitelistCsv,
            // Both default false (same "nothing auto-approves until explicitly turned on"
            // posture as auto-cleanup-whitelist) - flipped true 2026-11-25 at the operator's
            // explicit request: REPL_STOPPED's clean-stop case (REPLICATION_START, lossless,
            // idempotent) and the binlog-purged case (REBUILD_REPLICA, destructive - re-seeds
            // the WHOLE node from the master) both bypass HITL once true. Safety then comes
            // entirely from the guardrails these two already carry (REBUILD_REPLICA re-proves
            // "still failing with IO errno 1236" and REBUILDABLE_AGENTS membership at dispatch
            // time, every time - see DbaGuardrails), not from a human click, per this project's
            // own stated design (DBAgent CLAUDE.md s1: "fixes them automatically without asking
            // for permission... safety comes from built-in guardrails... not from humans").
            @Value("${vcc.dba.auto-start-replication:false}") boolean autoStartReplication,
            @Value("${vcc.dba.auto-rebuild-replica:false}") boolean autoRebuildReplica,
            // Added 2026-11-26, same carve-out family: skip-counter (duplicate-key/missing-row
            // errors 1062/1032 - REPLICATION_SKIP_ONE) and crashed-table repair-then-resume
            // (1194/1195/1034/126/145 - REPAIR_AND_RESUME_REPLICATION) now also bypass HITL when
            // enabled, mail-only, same as auto-start-replication/auto-rebuild-replica. Skip
            // reuses the EXISTING auto-skip-replication-errors flag (it already gated
            // DbaGuardrails' operator-required check for REPLICATION_SKIP_ONE - that flag just
            // never used to matter because DbaAuthorityGate's own mode/risk check overrode it
            // regardless; now it actually reaches that guardrail). Repair gets its own new flag
            // since no equivalent existed before.
            @Value("${vcc.dba.auto-repair-and-resume-replication:false}") boolean autoRepairAndResumeReplication,
            // Added 2026-11-30: CLAUDE.md §6 "1040 too many connections -> kill idle Sleep
            // connections older than threshold (non-protected users)". Same carve-out family as
            // auto-kill-blocking-sessions - mail-only, no approval click - but a DIFFERENT
            // command (KILL_IDLE_CONNECTION) with its own guardrail, since "still idle past N
            // seconds" is a different live re-check than "still idle inside an open transaction".
            @Value("${vcc.dba.auto-kill-idle-connections:false}") boolean autoKillIdleConnections,
            @Value("${vcc.dba.connections-high-pct:90}") double connectionsHighPct,
            @Value("${vcc.dba.idle-connection-kill-seconds:300}") int idleConnectionKillSeconds,
            @Value("${vcc.dba.protected-users:}") String protectedUsersCsv) {
        Set<String> rebuildable = Stream.of(rebuildableAgentsCsv.split(","))
                .map(String::strip).filter(s -> !s.isEmpty()).collect(Collectors.toSet());
        Set<String> autoCleanupWhitelist = Stream.of(autoCleanupWhitelistCsv.split(","))
                .map(String::strip).filter(s -> !s.isEmpty()).collect(Collectors.toSet());
        Set<String> protectedUsers = Stream.of(protectedUsersCsv.split(","))
                .map(String::strip).filter(s -> !s.isEmpty()).collect(Collectors.toSet());
        return new DbaRulesSettings(replicationLagWarnSeconds, threadsRunningWarn, bloatRatioWarn,
                bloatMinDataBytes, guardrailMaxLagSeconds, guardrailMaxThreadsRunning,
                autoSkipReplicationErrors, maxSkipsPerHour, autoKillBlockingSessions, maxRepairsPerHour,
                rebuildable, provisionSchemas, diskHighThresholdPct, autoCleanupWhitelist,
                autoStartReplication, autoRebuildReplica, autoRepairAndResumeReplication,
                autoKillIdleConnections, connectionsHighPct, idleConnectionKillSeconds, protectedUsers);
    }

    @Bean
    public DbaGateSettings dbaGateSettings(
            // SHADOW by default — see DbaGateSettings.defaults()'s own javadoc for why.
            @Value("${vcc.dba.operating-mode:SHADOW}") String operatingMode,
            @Value("${vcc.dba.maintenance-flag-file:/etc/ai-dba/maintenance}") String maintenanceFlagFile,
            @Value("${vcc.dba.proposal-backoff-seconds:300}") int proposalBackoffSeconds,
            @Value("${vcc.dba.command-ttl-seconds:60}") long commandTtlSeconds,
            @Value("${vcc.dba.llm-risk-veto:true}") boolean llmRiskVeto,
            @Value("${vcc.dba.diagnose-url:http://localhost:8083/agent/dba-diagnose}") String dbaDiagnoseUrl) {
        return new DbaGateSettings(
                DbaGateSettings.OperatingMode.valueOf(operatingMode.toUpperCase()),
                maintenanceFlagFile, proposalBackoffSeconds, commandTtlSeconds, llmRiskVeto, dbaDiagnoseUrl);
    }
}
