package com.telemune.tool.database.dba;

/**
 * The authority-gate subset of central_brain.py's {@code Settings} — separate from
 * {@link DbaRulesSettings} (which is specifically what the PURE rules/guardrails functions
 * read) because operating mode, maintenance, and backoff are gate/dispatch concerns, not
 * rule-evaluation concerns.
 */
public record DbaGateSettings(
        OperatingMode operatingMode,
        String maintenanceFlagFile,
        int proposalBackoffSeconds,
        long commandTtlSeconds,
        boolean llmRiskVeto,
        String dbaDiagnoseUrl
) {
    public enum OperatingMode { SANDBOX, SHADOW, HITL, AUTONOMOUS }

    public static DbaGateSettings defaults() {
        // SHADOW by default — the safest possible default per spec §2 invariant 5
        // ("SHADOW never dispatches. This is also the kill switch"), especially given
        // /api/dba/metrics currently has no inbound authentication (see DbaIngestController's
        // own javadoc for why) — defaulting anywhere else would let an unauthenticated ingest
        // potentially trigger a real dispatch.
        return new DbaGateSettings(OperatingMode.SHADOW, "/etc/ai-dba/maintenance", 300, 60,
                true, "http://localhost:8083/agent/dba-diagnose");
    }
}
