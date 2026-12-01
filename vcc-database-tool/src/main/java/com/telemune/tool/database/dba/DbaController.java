package com.telemune.tool.database.dba;

import com.telemune.tool.database.dba.DbaModels.Anomaly;
import com.telemune.tool.database.dba.DbaModels.ReplicationStatus;
import com.telemune.tool.database.dba.DbaStateStore.NodeStateRow;
import com.telemune.tool.database.dba.DbaStateStore.PendingRow;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code GET /api/dba/state}, consumed by the portal's {@code /dba} page
 * ({@code src/lib/dba-api.ts}'s {@code fetchDbaState}).
 *
 * <p><b>Phase 6 cutover (read path only):</b> this used to proxy to the Python brain via
 * {@link DbaBrainClient} (see git history / the class's own now-stale javadoc) — the portal's
 * {@code /dba} page was built against that shape first, phase 0. As of this phase, it's built
 * natively from this port's own {@link DbaStateStore}, so what you see in the browser reflects
 * Tier-1 + Tier-2 (Sarvam) results from THIS pipeline, not the separate Python service. This is
 * only the READ side of the phase 7 cutover the spec describes (§9 item 7) — the Python brain
 * still runs independently and {@link DbaBrainClient}/{@link
 * com.telemune.tool.database.tools.DbaTools} still talk to it for the chat agent's read-only
 * tools; the two are not yet reconciled or compared against each other, which full phase 7
 * cutover calls for.
 *
 * <p>JSON field names are intentionally snake_case to match the existing frontend's
 * {@code DbaState}/{@code DbaNode}/{@code DbaPending}/{@code DbaActivity} TypeScript types
 * exactly — built as a {@code Map} here (not reusing {@link DbaModels} records directly)
 * specifically so this controller can keep that naming contract stable independent of the main
 * Java-side models, which use camelCase throughout.
 */
@RestController
@RequestMapping("/api/dba")
public class DbaController {

    private final DbaStateStore stateStore;
    private final DbaGateSettings gateSettings;

    public DbaController(DbaStateStore stateStore, DbaGateSettings gateSettings) {
        this.stateStore = stateStore;
        this.gateSettings = gateSettings;
    }

    @GetMapping("/state")
    public Map<String, Object> state() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("mode", gateSettings.operatingMode().name());
        out.put("generated_at", java.time.Instant.now().toString());
        out.put("nodes", stateStore.getAllNodeStates().stream().map(this::nodeJson).toList());
        out.put("pending", stateStore.getAllPending().stream().map(this::pendingJson).toList());
        out.put("activity", stateStore.recentActivity(40).stream().map(this::activityJson).toList());
        return out;
    }

    private Map<String, Object> nodeJson(NodeStateRow n) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("agent_id", n.agentId());
        out.put("site_id", n.siteId());
        out.put("node_role", n.nodeRole());
        out.put("read_only", n.payload().readOnly());
        out.put("threads_running", n.payload().globalStatus().threadsRunning());
        out.put("threads_connected", n.payload().globalStatus().threadsConnected());
        out.put("uptime", n.payload().globalStatus().uptime());
        out.put("slow_queries", n.payload().globalStatus().slowQueries());
        out.put("queries_per_sec", n.queriesPerSec());
        out.put("disk_used_pct", diskUsedPct(n));
        out.put("replication", n.payload().replication().stream().map(this::replicationJson).toList());
        out.put("telemetry_errors", n.payload().telemetryErrors());
        out.put("seconds_since_report",
                java.time.Duration.between(n.receivedAt(), java.time.Instant.now()).toSeconds());
        out.put("stale", n.isStale());
        out.put("anomalies", n.anomalies().stream().map(this::anomalyJson).toList());
        return out;
    }

    private Double diskUsedPct(NodeStateRow n) {
        var disk = n.payload().disk();
        if (disk == null || disk.totalBytes() == null || disk.freeBytes() == null || disk.totalBytes() == 0) {
            return null;
        }
        long used = disk.totalBytes() - disk.freeBytes();
        return Math.round((used / (double) disk.totalBytes()) * 1000.0) / 10.0;
    }

    private Map<String, Object> replicationJson(ReplicationStatus r) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("channel", r.channel());
        out.put("slave_io_running", r.slaveIoRunning());
        out.put("slave_sql_running", r.slaveSqlRunning());
        out.put("seconds_behind_master", r.secondsBehindMaster());
        out.put("last_io_errno", r.lastIoErrno());
        out.put("last_sql_errno", r.lastSqlErrno());
        out.put("last_error", r.lastError());
        return out;
    }

    private Map<String, Object> anomalyJson(Anomaly a) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("code", a.code());
        out.put("severity", a.severity().name());
        out.put("risk", a.risk().name());
        out.put("summary", a.summary());
        out.put("subject", a.subject());
        return out;
    }

    private Map<String, Object> pendingJson(PendingRow p) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("action_id", p.actionId());
        out.put("agent_id", p.agentId());
        out.put("node_role", p.metrics().nodeRole());
        out.put("source_code", p.sourceCode());
        out.put("age_seconds",
                java.time.Duration.between(p.createdAt(), java.time.Instant.now()).toSeconds());
        out.put("scheduled_at", p.scheduledAt() == null ? null : p.scheduledAt().toString());
        out.put("scheduled_by", p.scheduledBy());
        out.put("action", Map.of("command_type", p.action().commandType(), "params", p.action().params()));
        if (p.diagnosis() != null) {
            out.put("diagnosis", Map.of(
                    "root_cause", p.diagnosis().rootCause(),
                    "reasoning", p.diagnosis().reasoning(),
                    "risk", p.diagnosis().risk(),
                    "confidence", p.diagnosis().confidence()));
        } else {
            out.put("diagnosis", null);
        }
        return out;
    }

    private Map<String, Object> activityJson(Map<String, Object> row) {
        Map<String, Object> out = new LinkedHashMap<>();
        Object ts = row.get("ts");
        out.put("ts", ts == null ? null : ts.toString());
        out.put("event", row.get("event"));
        out.put("agent_id", row.get("agent_id"));
        out.put("command_type", row.get("command_type"));
        out.put("operator", row.get("operator"));
        Object detail = row.get("detail_json");
        out.put("reason", detail == null ? null : extractReasonOrError(detail.toString()));
        out.put("result", null); // reason/result both come from detail_json; kept simple for now
        return out;
    }

    /** The audit "detail" blob varies by event type (reason/error/result keys) — pull whichever
     *  is present for the activity feed's one-line display rather than dumping raw JSON. */
    private String extractReasonOrError(String detailJson) {
        for (String key : List.of("\"reason\"", "\"error\"")) {
            int i = detailJson.indexOf(key);
            if (i < 0) continue;
            int colon = detailJson.indexOf(':', i);
            int start = detailJson.indexOf('"', colon + 1);
            int end = detailJson.indexOf('"', start + 1);
            if (start >= 0 && end > start) return detailJson.substring(start + 1, end);
        }
        return null;
    }
}
