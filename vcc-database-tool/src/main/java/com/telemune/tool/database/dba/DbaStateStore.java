package com.telemune.tool.database.dba;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import com.telemune.tool.database.dba.DbaModels.Anomaly;
import com.telemune.tool.database.dba.DbaModels.CommandSpec;
import com.telemune.tool.database.dba.DbaModels.MetricsPayload;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Phase 3 of docs/dba-port-spec.md §5 — {@code DbaStateStore}: MySQL-backed replacement for
 * central_brain.py's in-memory {@code NODE_STATE}/{@code PENDING}/audit logging (via the
 * {@code dba_node_state}/{@code dba_pending}/{@code dba_audit} tables from
 * {@code db/migrations/004_dba_tables.sql}), so a pending approval and the latest per-node
 * picture survive a {@code vcc-database-tool} restart.
 *
 * <p>Per-channel/subject skip and repair budgets, and the proposal backoff window, stay
 * in-memory here deliberately — same as the Python (its own {@code _SKIP_HISTORY} /
 * {@code _REPAIR_HISTORY} / {@code _PROPOSAL_HISTORY} are module-level dicts, never persisted)
 * and the spec's own §5 only calls out {@code dba_pending}/{@code dba_audit}/{@code dba_node_state}
 * as needing MySQL durability — not these.
 */
@Component
public class DbaStateStore {

    private static final Logger logger = LoggerFactory.getLogger(DbaStateStore.class);
    private static final int STALE_AFTER_SECONDS = 180;

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper mapper = JsonMapper.builder().build();

    // In-memory, matching the Python's own non-durable bookkeeping (see class javadoc).
    private final Map<String, List<Long>> skipHistory = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, List<Long>> repairHistory = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, Long> proposalHistory = new java.util.concurrent.ConcurrentHashMap<>();

    public DbaStateStore(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    // -------------------------------------------------------------------------------------
    // Node state — one row per agent, upserted every ingest.
    // -------------------------------------------------------------------------------------

    public record NodeStateRow(String agentId, String siteId, String nodeRole, Instant receivedAt,
                                MetricsPayload payload, List<Anomaly> anomalies, Double queriesPerSec) {
        public boolean isStale() {
            return Instant.now().getEpochSecond() - receivedAt.getEpochSecond() > STALE_AFTER_SECONDS;
        }
    }

    public Optional<NodeStateRow> getNodeState(String agentId) {
        List<NodeStateRow> rows = jdbcTemplate.query(
                "SELECT agent_id, site_id, node_role, received_at, payload_json, anomalies_json, "
                        + "queries_per_sec FROM dba_node_state WHERE agent_id = ?",
                (rs, i) -> toNodeStateRow(rs), agentId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    public List<NodeStateRow> getAllNodeStates() {
        return jdbcTemplate.query(
                "SELECT agent_id, site_id, node_role, received_at, payload_json, anomalies_json, "
                        + "queries_per_sec FROM dba_node_state ORDER BY agent_id",
                (rs, i) -> toNodeStateRow(rs));
    }

    private NodeStateRow toNodeStateRow(java.sql.ResultSet rs) throws java.sql.SQLException {
        try {
            MetricsPayload payload = mapper.readValue(rs.getString("payload_json"), MetricsPayload.class);
            Anomaly[] anomalies = mapper.readValue(rs.getString("anomalies_json"), Anomaly[].class);
            Double qps = rs.getObject("queries_per_sec") == null ? null : rs.getDouble("queries_per_sec");
            return new NodeStateRow(rs.getString("agent_id"), rs.getString("site_id"),
                    rs.getString("node_role"), rs.getObject("received_at", LocalDateTime.class).toInstant(ZoneOffset.UTC), payload,
                    List.of(anomalies), qps);
        } catch (Exception e) {
            throw new java.sql.SQLException("failed to deserialize dba_node_state row for "
                    + rs.getString("agent_id"), e);
        }
    }

    /** Upserts this agent's latest snapshot. Mirrors NODE_STATE[payload.agent_id] = {...}.
     *
     * <p>Timestamps use {@code UTC_TIMESTAMP()} (never {@code NOW()}) on write, and are read
     * back as a plain {@link LocalDateTime} then explicitly stamped {@link ZoneOffset#UTC} —
     * confirmed LIVE that this MySQL server's session {@code time_zone} is {@code SYSTEM} (IST,
     * UTC+5:30), so {@code NOW()} returns local wall-clock time while the JDBC URL's
     * {@code serverTimezone=UTC} then (wrongly) told the driver to treat that value as already
     * UTC on read-back — producing node ages ~5.5h in the FUTURE (negative
     * {@code seconds_since_report}), which would have silently broken stale-node detection.
     * {@code UTC_TIMESTAMP()} is genuinely UTC regardless of session tz, and reading via
     * {@code LocalDateTime} + an explicit UTC offset sidesteps the driver's (unreliable, given
     * the mismatched config) own timezone conversion entirely. */
    public void saveNodeState(MetricsPayload payload, List<Anomaly> anomalies, Double queriesPerSec) {
        try {
            String payloadJson = mapper.writeValueAsString(payload);
            String anomaliesJson = mapper.writeValueAsString(anomalies);
            jdbcTemplate.update(
                    "INSERT INTO dba_node_state (agent_id, site_id, node_role, received_at, payload_json, "
                            + "anomalies_json, queries_per_sec) VALUES (?, ?, ?, UTC_TIMESTAMP(), ?, ?, ?) "
                            + "ON DUPLICATE KEY UPDATE site_id = VALUES(site_id), node_role = VALUES(node_role), "
                            + "received_at = VALUES(received_at), payload_json = VALUES(payload_json), "
                            + "anomalies_json = VALUES(anomalies_json), queries_per_sec = VALUES(queries_per_sec)",
                    payload.agentId(), payload.siteId(), payload.nodeRole(), payloadJson, anomaliesJson,
                    queriesPerSec);
        } catch (Exception e) {
            logger.error("[DBA] failed to persist node state for {}: {}", payload.agentId(), e.getMessage());
        }
    }

    // -------------------------------------------------------------------------------------
    // Pending approvals — mirrors PENDING dict.
    // -------------------------------------------------------------------------------------

    public record PendingRow(String actionId, String agentId, String siteId, MetricsPayload metrics,
                              CommandSpec action, String sourceCode, DbaModels.Diagnosis diagnosis,
                              Instant createdAt, Instant scheduledAt, String scheduledBy) {
    }

    public String createPending(MetricsPayload metrics, CommandSpec action, String sourceCode,
                                 DbaModels.Diagnosis diagnosis) {
        String actionId = UUID.randomUUID().toString();
        try {
            // Supersede, don't stack: while a single anomaly (sourceCode) stays open across many
            // poll cycles, Tier-2 is free to propose a DIFFERENT command each time (observed live
            // 2026-11-25: PT_ARCHIVER, then OPTIMIZE_TABLE, then PT_ARCHIVER again for the same
            // still-open DISK_HIGH_WITH_CANDIDATES). Nothing else here ever removed the OLD card,
            // so every cycle just piled on a new "Approve" button next to the old dead ones -
            // this is the only place every such card is created, so this is the one place that
            // can guarantee at most one live pending card per (agent, sourceCode).
            if (sourceCode != null) {
                jdbcTemplate.update(
                        "DELETE FROM dba_pending WHERE agent_id = ? AND source_code = ?",
                        metrics.agentId(), sourceCode);
            }
            jdbcTemplate.update(
                    "INSERT INTO dba_pending (action_id, agent_id, site_id, metrics_json, action_json, "
                            + "source_code, diagnosis_json, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, UTC_TIMESTAMP())",
                    actionId, metrics.agentId(), metrics.siteId(),
                    mapper.writeValueAsString(metrics), mapper.writeValueAsString(action), sourceCode,
                    diagnosis == null ? null : mapper.writeValueAsString(diagnosis));
        } catch (Exception e) {
            logger.error("[DBA] failed to persist pending approval for {}: {}", metrics.agentId(), e.getMessage());
        }
        return actionId;
    }

    private static final String PENDING_COLUMNS =
            "action_id, agent_id, site_id, metrics_json, action_json, source_code, diagnosis_json, "
                    + "created_at, scheduled_at, scheduled_by";

    public Optional<PendingRow> getPending(String actionId) {
        List<PendingRow> rows = jdbcTemplate.query(
                "SELECT " + PENDING_COLUMNS + " FROM dba_pending WHERE action_id = ?",
                (rs, i) -> toPendingRow(rs), actionId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    public List<PendingRow> getAllPending() {
        return jdbcTemplate.query(
                "SELECT " + PENDING_COLUMNS + " FROM dba_pending ORDER BY created_at",
                (rs, i) -> toPendingRow(rs));
    }

    public List<PendingRow> getPendingForAgent(String agentId) {
        return jdbcTemplate.query(
                "SELECT " + PENDING_COLUMNS + " FROM dba_pending WHERE agent_id = ?",
                (rs, i) -> toPendingRow(rs), agentId);
    }

    public void removePending(String actionId) {
        jdbcTemplate.update("DELETE FROM dba_pending WHERE action_id = ?", actionId);
    }

    /** Defers an already-created, already-reviewed pending action to run at a specific future
     *  time instead of immediately - NOT unattended auto-approval: {@code scheduledBy} is the
     *  operator who is choosing to delay execution (e.g. a big cleanup to 3 AM to avoid any
     *  live-traffic impact), and is used as the approving identity when DbaScheduledExecutor
     *  fires it. Requires the action to still exist and not already be scheduled. */
    public void schedulePending(String actionId, Instant scheduledAt, String scheduledBy) {
        jdbcTemplate.update(
                "UPDATE dba_pending SET scheduled_at = ?, scheduled_by = ? WHERE action_id = ?",
                LocalDateTime.ofInstant(scheduledAt, ZoneOffset.UTC), scheduledBy, actionId);
    }

    /** Pending actions whose scheduled time has arrived - polled by DbaScheduledExecutor. */
    public List<PendingRow> getDuePending() {
        return jdbcTemplate.query(
                "SELECT " + PENDING_COLUMNS + " FROM dba_pending "
                        + "WHERE scheduled_at IS NOT NULL AND scheduled_at <= UTC_TIMESTAMP()",
                (rs, i) -> toPendingRow(rs));
    }

    private PendingRow toPendingRow(java.sql.ResultSet rs) throws java.sql.SQLException {
        try {
            MetricsPayload metrics = mapper.readValue(rs.getString("metrics_json"), MetricsPayload.class);
            CommandSpec action = mapper.readValue(rs.getString("action_json"), CommandSpec.class);
            String diagnosisJson = rs.getString("diagnosis_json");
            DbaModels.Diagnosis diagnosis = diagnosisJson == null ? null
                    : mapper.readValue(diagnosisJson, DbaModels.Diagnosis.class);
            LocalDateTime scheduledAtRaw = rs.getObject("scheduled_at", LocalDateTime.class);
            return new PendingRow(rs.getString("action_id"), rs.getString("agent_id"),
                    rs.getString("site_id"), metrics, action, rs.getString("source_code"), diagnosis,
                    rs.getObject("created_at", LocalDateTime.class).toInstant(ZoneOffset.UTC),
                    scheduledAtRaw == null ? null : scheduledAtRaw.toInstant(ZoneOffset.UTC),
                    rs.getString("scheduled_by"));
        } catch (Exception e) {
            throw new java.sql.SQLException("failed to deserialize dba_pending row "
                    + rs.getString("action_id"), e);
        }
    }

    // -------------------------------------------------------------------------------------
    // Audit log — append-only, mirrors audit_log().
    // -------------------------------------------------------------------------------------

    public void audit(String event, MetricsPayload m, String actionId, String operator,
                       String commandType, Map<String, Object> detail) {
        logger.info("[DBA-AUDIT] event={} agent={} site={} action_id={} operator={} command={} detail={}",
                event, m == null ? null : m.agentId(), m == null ? null : m.siteId(), actionId, operator,
                commandType, detail);
        try {
            String detailJson = detail == null ? null : mapper.writeValueAsString(detail);
            jdbcTemplate.update(
                    "INSERT INTO dba_audit (ts, event, site_id, node_role, agent_id, action_id, operator, "
                            + "command_type, detail_json) VALUES (UTC_TIMESTAMP(), ?, ?, ?, ?, ?, ?, ?, ?)",
                    event, m == null ? null : m.siteId(), m == null ? null : m.nodeRole(),
                    m == null ? null : m.agentId(), actionId, operator, commandType, detailJson);
        } catch (Exception e) {
            logger.error("[DBA] failed to persist audit row for event {}: {}", event, e.getMessage());
        }
    }

    public List<Map<String, Object>> recentActivity(int limit) {
        return jdbcTemplate.queryForList(
                "SELECT ts, event, site_id, node_role, agent_id, action_id, operator, command_type, "
                        + "detail_json FROM dba_audit ORDER BY ts DESC, id DESC LIMIT ?", limit);
    }

    // -------------------------------------------------------------------------------------
    // Skip/repair budgets + proposal backoff — in-memory, 1-hour sliding window.
    // -------------------------------------------------------------------------------------

    private static final long ONE_HOUR_MILLIS = 3_600_000L;

    public int skipBudgetRemaining(String siteId, String channel, int maxPerHour) {
        return maxPerHour - countRecent(skipHistory, siteId + "/" + channel);
    }

    public void recordSkip(String siteId, String channel) {
        skipHistory.computeIfAbsent(siteId + "/" + channel, k -> new ArrayList<>()).add(System.currentTimeMillis());
    }

    public int repairBudgetRemaining(String siteId, String subject, int maxPerHour) {
        return maxPerHour - countRecent(repairHistory, siteId + "/" + subject);
    }

    public void recordRepair(String siteId, String subject) {
        repairHistory.computeIfAbsent(siteId + "/" + subject, k -> new ArrayList<>()).add(System.currentTimeMillis());
    }

    private synchronized int countRecent(Map<String, List<Long>> history, String key) {
        long cutoff = System.currentTimeMillis() - ONE_HOUR_MILLIS;
        List<Long> recent = history.getOrDefault(key, List.of()).stream()
                .filter(t -> t > cutoff).toList();
        history.put(key, new ArrayList<>(recent));
        return recent.size();
    }

    /** True if this exact (site, node_role, command_type, sorted params) was already proposed
     *  inside the backoff window — mirrors proposal_suppressed(). Records the attempt as a side
     *  effect, exactly like the Python (a quirk of the original, preserved deliberately). */
    public boolean proposalSuppressed(MetricsPayload m, CommandSpec action, int backoffSeconds) {
        String key = proposalKey(m, action);
        long now = System.currentTimeMillis();
        Long last = proposalHistory.get(key);
        if (last != null && now - last < backoffSeconds * 1000L) {
            return true;
        }
        proposalHistory.put(key, now);
        return false;
    }

    public void clearProposalBackoff(MetricsPayload m, CommandSpec action) {
        proposalHistory.remove(proposalKey(m, action));
    }

    private String proposalKey(MetricsPayload m, CommandSpec action) {
        Map<String, String> sorted = new LinkedHashMap<>(new java.util.TreeMap<>(action.params()));
        StringBuilder params = new StringBuilder();
        sorted.forEach((k, v) -> {
            if (params.length() > 0) params.append(',');
            params.append(k).append('=').append(v);
        });
        return m.siteId() + "/" + m.nodeRole() + "/" + action.commandType() + "/" + params;
    }
}
