package com.telemune.tool.database.dba;

import com.telemune.tool.database.dba.DbaModels.Anomaly;
import com.telemune.tool.database.dba.DbaModels.MetricsPayload;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * Replica stop/recovery alert emails — triggered from {@link DbaIngestController} the moment
 * a REPL_STOPPED anomaly is first detected or clears for a node, mirroring the Mail
 * 1 (DETECTED)/Mail 2 (RESOLVED) pattern. Deliberately scoped to REPL_STOPPED only, per the
 * request this was built for — not a general-purpose alert-on-every-anomaly mailer.
 *
 * <p>Fails loud in logs, never throws into the ingest path — a down/misconfigured SMTP server
 * must never block metrics ingestion or anomaly detection, only the notification on top of it.
 */
@Service
public class DbaMailService {

    private static final Logger logger = LoggerFactory.getLogger(DbaMailService.class);
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss 'UTC'")
            .withZone(java.time.ZoneOffset.UTC);

    private final JavaMailSender mailSender;
    private final String fromAddress;
    private final String fromName;
    private final List<String> recipients;

    public DbaMailService(JavaMailSender mailSender,
                           @Value("${agent.mail.from-address:}") String fromAddress,
                           @Value("${agent.mail.from-name:Telemune Support}") String fromName,
                           @Value("${agent.mail.recipients:}") List<String> recipients) {
        this.mailSender = mailSender;
        this.fromAddress = fromAddress;
        this.fromName = fromName;
        this.recipients = recipients;
    }

    public void sendReplicationStopped(MetricsPayload m, Anomaly anomaly) {
        if (!canSend()) return;
        String subject = "[DB-AGENT] Replication STOPPED on " + m.agentId();
        String body = "Replication has stopped on node '" + m.agentId() + "' (site " + m.siteId() + ").\n\n"
                + "Channel: " + anomaly.subject() + "\n"
                + "Detected at: " + TS.format(Instant.now()) + "\n"
                + "Details: " + anomaly.summary() + "\n\n"
                + "The AI-DBA agent has raised this on the Database Operations dashboard and, "
                + "if a safe fix is available, proposed it there. A follow-up email will be sent "
                + "once replication is confirmed streaming again.";
        send(subject, body);
    }

    public void sendReplicationRecovered(MetricsPayload m) {
        if (!canSend()) return;
        String subject = "[DB-AGENT] Replication RESOLVED on " + m.agentId();
        String body = "Replication has been restarted successfully on node '" + m.agentId()
                + "' (site " + m.siteId() + ") and is streaming again.\n\n"
                + "Resolved at: " + TS.format(Instant.now());
        send(subject, body);
    }

    /** Report-only (CLAUDE.md §6: "report deadlock section of SHOW ENGINE INNODB STATUS") - no
     *  RESOLVED follow-up exists because there's nothing to resolve: InnoDB already rolled back
     *  the loser transaction on its own by the time this cumulative counter increments. */
    public void sendDeadlockDetected(MetricsPayload m, long newDeadlocks, long totalDeadlocks) {
        if (!canSend()) return;
        String subject = "[DB-AGENT] Deadlock detected on " + m.agentId();
        String body = newDeadlocks + " new deadlock(s) detected on node '" + m.agentId()
                + "' (site " + m.siteId() + ") since the last check (Innodb_deadlocks now "
                + totalDeadlocks + " total since server start).\n\n"
                + "Detected at: " + TS.format(Instant.now()) + "\n\n"
                + "No action is taken automatically - InnoDB has already rolled back the losing "
                + "transaction on its own by the time this is visible. Investigate via "
                + "SHOW ENGINE INNODB STATUS's LATEST DETECTED DEADLOCK section on this node if "
                + "the application-level impact needs to be understood.";
        send(subject, body);
    }

    public void sendTableCorruptDetected(MetricsPayload m, Anomaly anomaly) {
        if (!canSend()) return;
        String subject = "[DB-AGENT] Table CORRUPT on " + m.agentId() + " - " + anomaly.subject();
        String body = "CHECK TABLE reported a crashed/corrupt table on node '" + m.agentId()
                + "' (site " + m.siteId() + ").\n\n"
                + "Table: " + anomaly.subject() + "\n"
                + "Detected at: " + TS.format(Instant.now()) + "\n"
                + "Details: " + anomaly.summary() + "\n\n"
                + "The AI-DBA agent has raised this on the Database Operations dashboard and, "
                + "if a safe fix is available, proposed it there. A follow-up email will be sent "
                + "once CHECK TABLE reports this table clean again.";
        send(subject, body);
    }

    public void sendTableCorruptResolved(MetricsPayload m, String tableSubject) {
        if (!canSend()) return;
        String subject = "[DB-AGENT] Table RESOLVED on " + m.agentId() + " - " + tableSubject;
        String body = "Table '" + tableSubject + "' on node '" + m.agentId() + "' (site " + m.siteId()
                + ") has been repaired and now passes CHECK TABLE.\n\n"
                + "Resolved at: " + TS.format(Instant.now());
        send(subject, body);
    }

    public void sendDiskCleanupProposed(MetricsPayload m, Anomaly anomaly) {
        if (!canSend()) return;
        String subject = "[DB-AGENT] Disk usage HIGH on " + m.agentId() + " - cleanup candidates";
        StringBuilder tables = new StringBuilder();
        for (var t : m.disk().topTables()) {
            tables.append("  - ").append(t.schemaName()).append('.').append(t.tableName())
                    .append(" (").append(t.engine()).append(", ").append(t.sizeMb()).append(" MB)\n");
        }
        String body = "Disk usage is high on node '" + m.agentId() + "' (site " + m.siteId() + ").\n\n"
                + "Detected at: " + TS.format(Instant.now()) + "\n"
                + "Details: " + anomaly.summary() + "\n\n"
                + "Top 10 largest tables (candidates for a cleanup, not deleted yet):\n" + tables
                + "\nReview these on the Database Operations dashboard's DISK CLEANUP panel, preview "
                + "a row-count for any candidate, and request cleanup - nothing is deleted without "
                + "operator approval.";
        send(subject, body);
    }

    public void sendDiskCleanupResolved(MetricsPayload m, String subjectAgentId, long rowsDeleted,
                                         String schemaTable) {
        if (!canSend()) return;
        String subject = "[DB-AGENT] Disk cleanup RESOLVED on " + subjectAgentId;
        String body = "A disk cleanup has completed on node '" + subjectAgentId + "' (site " + m.siteId() + ").\n\n"
                + "Table: " + schemaTable + "\n"
                + "Rows deleted: " + rowsDeleted + "\n"
                + "Resolved at: " + TS.format(Instant.now()) + "\n\n"
                + "Current disk usage: " + (m.disk().usedPct() < 0 ? "not collected"
                        : Math.round(m.disk().usedPct()) + "%");
        send(subject, body);
    }

    public void sendTableLockedDetected(MetricsPayload m, Anomaly anomaly) {
        if (!canSend()) return;
        String subject = "[DB-AGENT] Table lock contention on " + m.agentId();
        String body = "A blocking session was detected on node '" + m.agentId() + "' (site " + m.siteId() + ").\n\n"
                + "Blocking thread: " + anomaly.subject() + "\n"
                + "Detected at: " + TS.format(Instant.now()) + "\n"
                + "Details: " + anomaly.summary() + "\n\n"
                + "The AI-DBA agent has raised this on the Database Operations dashboard and, "
                + "if a safe fix is available, proposed it there. A follow-up email will be sent "
                + "once the lock contention clears.";
        send(subject, body);
    }

    public void sendTableLockedResolved(MetricsPayload m) {
        if (!canSend()) return;
        String subject = "[DB-AGENT] Table lock contention RESOLVED on " + m.agentId();
        String body = "The blocking session on node '" + m.agentId() + "' (site " + m.siteId()
                + ") is no longer present.\n\n"
                + "Resolved at: " + TS.format(Instant.now());
        send(subject, body);
    }

    public void sendConnLimitDetected(MetricsPayload m, Anomaly anomaly) {
        if (!canSend()) return;
        String subject = "[DB-AGENT] Connections HIGH on " + m.agentId();
        String body = "Connection usage is high on node '" + m.agentId() + "' (site " + m.siteId() + ").\n\n"
                + "Target: " + anomaly.subject() + "\n"
                + "Detected at: " + TS.format(Instant.now()) + "\n"
                + "Details: " + anomaly.summary() + "\n\n"
                + "The AI-DBA agent has raised this on the Database Operations dashboard and, "
                + "if a safe fix is available, proposed it there. A follow-up email will be sent "
                + "once connection usage returns to normal.";
        send(subject, body);
    }

    public void sendConnLimitResolved(MetricsPayload m) {
        if (!canSend()) return;
        String subject = "[DB-AGENT] Connections RESOLVED on " + m.agentId();
        String body = "Connection usage on node '" + m.agentId() + "' (site " + m.siteId()
                + ") has returned to normal.\n\n"
                + "Resolved at: " + TS.format(Instant.now());
        send(subject, body);
    }

    /**
     * Generic DETECTED mail for any anomaly code that doesn't have its own hand-written
     * {@code send*Detected} method above — ensures every anomaly type gets a before-the-fix
     * notification, not just the ones with bespoke wording. Keyed by {@code code}+{@code subject}
     * in {@link DbaIngestController} so independent instances (two different tables/channels)
     * each get their own mail.
     */
    public void sendAnomalyDetected(MetricsPayload m, Anomaly anomaly) {
        if (!canSend()) return;
        String subject = "[DB-AGENT] " + humanize(anomaly.code()) + " detected on " + m.agentId()
                + (anomaly.subject() != null ? " - " + anomaly.subject() : "");
        String body = "Anomaly '" + anomaly.code() + "' detected on node '" + m.agentId()
                + "' (site " + m.siteId() + ").\n\n"
                + (anomaly.subject() != null ? "Subject: " + anomaly.subject() + "\n" : "")
                + "Risk: " + anomaly.risk() + "\n"
                + "Detected at: " + TS.format(Instant.now()) + "\n"
                + "Details: " + anomaly.summary() + "\n\n"
                + (anomaly.suggestedCommand() != null
                        ? "Planned action: " + anomaly.suggestedCommand().commandType() + "\n\n"
                        : "")
                + "The AI-DBA agent has raised this on the Database Operations dashboard and, "
                + "if a safe fix is available, proposed or executed it. A follow-up email will be "
                + "sent once this is confirmed resolved.";
        send(subject, body);
    }

    /** Generic RESOLVED counterpart to {@link #sendAnomalyDetected}. */
    public void sendAnomalyResolved(MetricsPayload m, String code, String subject) {
        if (!canSend()) return;
        String mailSubject = "[DB-AGENT] " + humanize(code) + " RESOLVED on " + m.agentId()
                + (subject != null ? " - " + subject : "");
        String body = "Anomaly '" + code + "' on node '" + m.agentId() + "' (site " + m.siteId()
                + ") is no longer present.\n\n"
                + (subject != null ? "Subject: " + subject + "\n" : "")
                + "Resolved at: " + TS.format(Instant.now());
        send(mailSubject, body);
    }

    private static String humanize(String code) {
        return code.replace('_', ' ');
    }

    private boolean canSend() {
        if (fromAddress == null || fromAddress.isBlank() || recipients == null || recipients.isEmpty()) {
            logger.warn("[DBA-MAIL] not configured (agent.mail.from-address / agent.mail.recipients) — skipping send");
            return false;
        }
        return true;
    }

    private void send(String subject, String body) {
        try {
            SimpleMailMessage message = new SimpleMailMessage();
            message.setFrom(fromName + " <" + fromAddress + ">");
            message.setTo(recipients.toArray(new String[0]));
            message.setSubject(subject);
            message.setText(body);
            mailSender.send(message);
        } catch (Exception e) {
            logger.warn("[DBA-MAIL] failed to send '{}': {}", subject, e.getMessage());
        }
    }
}
