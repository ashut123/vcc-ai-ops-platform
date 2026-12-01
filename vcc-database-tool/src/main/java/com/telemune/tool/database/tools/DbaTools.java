package com.telemune.tool.database.tools;

import com.telemune.tool.database.dba.DbaBrainClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;

/**
 * READ-ONLY @Tool methods over the AI-DBA brain, so the Operations Assistant can answer
 * questions like "is the replica running?".
 *
 * Invariant: nothing in this class may start, stop, repair, skip, rebuild, approve or reject
 * anything. The LLM proposes; it never executes.
 */
@Component
public class DbaTools {

    private static final Logger logger = LoggerFactory.getLogger(DbaTools.class);

    private final DbaBrainClient brain;

    public DbaTools(DbaBrainClient brain) {
        this.brain = brain;
    }

    @Tool(description = "Replication and health status of the database servers (master and "
            + "replica) monitored by the AI-DBA agent: whether replication threads are running, "
            + "replication lag in seconds, open threads and connections, and any open alerts. "
            + "Use for questions such as 'is the replica running?' or 'is replication lagging?'.")
    public String getDbaFleetStatus() {
        Map<String, Object> state = fetch();
        if (state == null) return "The AI-DBA brain is unreachable, so database health is unknown.";
        List<Map<String, Object>> nodes = list(state.get("nodes"));
        if (nodes.isEmpty()) return "The AI-DBA brain has received no telemetry from any node yet.";

        StringBuilder sb = new StringBuilder("AI-DBA mode: ").append(state.get("mode")).append('\n');
        for (Map<String, Object> n : nodes) {
            sb.append("- ").append(n.get("agent_id")).append(" (").append(n.get("node_role")).append(')');
            if (Boolean.TRUE.equals(n.get("stale"))) sb.append(" [STALE: no report for ")
                    .append(n.get("seconds_since_report")).append("s]");
            sb.append(": threads_running=").append(n.get("threads_running"))
              .append(", connections=").append(n.get("threads_connected"));
            for (Map<String, Object> r : list(n.get("replication"))) {
                sb.append("; replication '").append(r.get("channel")).append("' IO=")
                  .append(r.get("slave_io_running")).append(" SQL=").append(r.get("slave_sql_running"))
                  .append(" lag=").append(r.get("seconds_behind_master")).append('s');
                if (r.get("last_io_errno") != null && !"0".equals(String.valueOf(r.get("last_io_errno")))) {
                    sb.append(" io_errno=").append(r.get("last_io_errno"));
                }
            }
            List<Map<String, Object>> alerts = list(n.get("anomalies"));
            if (alerts.isEmpty()) sb.append("; no open alerts");
            for (Map<String, Object> a : alerts) {
                sb.append("; ALERT ").append(a.get("code")).append(": ").append(a.get("summary"));
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    @Tool(description = "Database remediation actions the AI-DBA system has proposed and that "
            + "are waiting for a human DBA to approve. Read-only: this tool cannot approve or "
            + "run anything.")
    public String getPendingDbaApprovals() {
        Map<String, Object> state = fetch();
        if (state == null) return "The AI-DBA brain is unreachable.";
        List<Map<String, Object>> pending = list(state.get("pending"));
        if (pending.isEmpty()) return "No database actions are waiting for approval.";
        StringBuilder sb = new StringBuilder(pending.size() + " action(s) waiting for approval:\n");
        for (Map<String, Object> p : pending) {
            Map<String, Object> action = map(p.get("action"));
            sb.append("- ").append(action.get("command_type")).append(" on ").append(p.get("agent_id"))
              .append(" (raised for ").append(p.get("source_code")).append(", ")
              .append(p.get("age_seconds")).append("s ago)\n");
        }
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> fetch() {
        try {
            return JsonMapper.shared().readValue(brain.getState(), Map.class);
        } catch (Exception e) {
            logger.warn("[DBA tool] brain unreachable or unparsable: {}", e.getMessage());
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> list(Object o) {
        return o instanceof List<?> l ? (List<Map<String, Object>>) l : List.of();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object o) {
        return o instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }
}
