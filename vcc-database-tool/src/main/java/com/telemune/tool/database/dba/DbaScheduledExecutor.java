package com.telemune.tool.database.dba;

import com.telemune.tool.database.dba.DbaActionController.ApprovalOutcome;
import com.telemune.tool.database.dba.DbaStateStore.PendingRow;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Fires a pending action once its {@code scheduled_at} time arrives (built 2026-11-25 at the
 * operator's request: defer a large cleanup to a specific off-hours time, e.g. 3 AM, instead of
 * running it immediately). This is deliberately NOT unattended auto-approval — the action was
 * already fully reviewed (same preview/row-count bar as every other action) and a human
 * explicitly chose to delay its execution via POST /api/dba/schedule; that same human's identity
 * ({@code scheduled_by}) is recorded and used as the approver here, and the guardrail re-check
 * still runs again at the moment it actually fires (same as a normal Approve click), so a
 * condition that changed in the meantime (e.g. the table is no longer bloated, or a stale
 * row-count) is still caught, not blindly executed.
 */
@Component
public class DbaScheduledExecutor {

    private static final Logger logger = LoggerFactory.getLogger(DbaScheduledExecutor.class);

    private final DbaStateStore stateStore;
    private final DbaActionController actionController;

    public DbaScheduledExecutor(DbaStateStore stateStore, DbaActionController actionController) {
        this.stateStore = stateStore;
        this.actionController = actionController;
    }

    @Scheduled(fixedDelay = 30_000)
    public void runDueActions() {
        for (PendingRow entry : stateStore.getDuePending()) {
            String approver = entry.scheduledBy() != null ? entry.scheduledBy() : "scheduled";
            logger.info("[DBA] firing scheduled action {} ({}) for {}, scheduled by {} at {}",
                    entry.actionId(), entry.action().commandType(), entry.agentId(), approver,
                    entry.scheduledAt());
            ApprovalOutcome outcome = actionController.executeApproval(entry, approver, "SCHEDULED_EXECUTED");
            if (!outcome.ok()) {
                logger.warn("[DBA] scheduled action {} failed at fire time: {}",
                        entry.actionId(), outcome.body());
            }
        }
    }
}
