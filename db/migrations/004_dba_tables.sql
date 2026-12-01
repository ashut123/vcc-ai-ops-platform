-- docs/dba-port-spec.md §5 — DBA fleet monitoring/remediation state.
--
-- RUN AS: `vcc` (or any account with DDL on the vcc schema). vcc_portal has no DDL.
--
-- Mirrors central_brain.py's in-memory NODE_STATE/PENDING/ACTIVITY dicts, made durable so
-- pending approvals and the latest per-node picture survive a vcc-database-tool restart (the
-- spec's own "known in-memory PENDING -> durable store shortcut" item). `dba_audit` is the
-- full structured audit trail (one row per audit_log() call in the Python); `dba_pending` is
-- an approval waiting on a human; `dba_node_state` is the single latest snapshot per agent
-- (upserted every ingest, not a history table — the full history lives in `dba_audit`).

CREATE TABLE IF NOT EXISTS `dba_node_state` (
  `agent_id`        VARCHAR(64)   NOT NULL,
  `site_id`         VARCHAR(64)   NOT NULL,
  `node_role`       VARCHAR(32)   NOT NULL,
  `received_at`     DATETIME      NOT NULL,
  `payload_json`    JSON          NOT NULL,   -- the raw MetricsPayload this ingest received
  `anomalies_json`  JSON          NOT NULL,   -- the evaluate_rules() output for this ingest
  `queries_per_sec` DOUBLE        NULL,
  PRIMARY KEY (`agent_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS `dba_pending` (
  `action_id`     VARCHAR(36)   NOT NULL,    -- UUID
  `agent_id`      VARCHAR(64)   NOT NULL,
  `site_id`       VARCHAR(64)   NOT NULL,
  `metrics_json`  JSON          NOT NULL,    -- MetricsPayload at proposal time
  `action_json`   JSON          NOT NULL,    -- CommandSpec proposed
  `source_code`   VARCHAR(64)   NULL,        -- the Anomaly.code this addresses, or NULL for
                                              -- an action that matched no anomaly (never
                                              -- auto-cleared per-code; see spec §10 pitfall)
  `created_at`    DATETIME      NOT NULL,
  PRIMARY KEY (`action_id`),
  KEY `idx_agent` (`agent_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS `dba_audit` (
  `id`          BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `ts`          DATETIME      NOT NULL,
  `event`       VARCHAR(32)   NOT NULL,   -- SHADOW_INTENT, HITL_PENDING, HITL_EXECUTED,
                                           -- HITL_REJECTED, HITL_AUTO_CLEARED, AUTO_EXECUTED,
                                           -- GUARDRAIL_BLOCK, MAINTENANCE_HOLD, DISPATCH_FAILED,
                                           -- CONSOLE_EXECUTED, DETECTED, CLEARED, METRICS
  `site_id`     VARCHAR(64)   NULL,
  `node_role`   VARCHAR(32)   NULL,
  `agent_id`    VARCHAR(64)   NULL,
  `action_id`   VARCHAR(36)   NULL,
  `operator`    VARCHAR(128)  NULL,       -- who acted — recorded for every mutating event
  `command_type`VARCHAR(64)   NULL,
  `detail_json` JSON          NULL,       -- reason / params / result / error, event-specific
  PRIMARY KEY (`id`),
  KEY `idx_ts` (`ts`),
  KEY `idx_agent_ts` (`agent_id`, `ts`),
  KEY `idx_event_ts` (`event`, `ts`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- Grant needed when vcc-database-tool moves to a scoped writer account:
--   GRANT SELECT, INSERT, UPDATE, DELETE ON `vcc`.`dba_node_state` TO '<account>'@'%';
--   GRANT SELECT, INSERT, UPDATE, DELETE ON `vcc`.`dba_pending`    TO '<account>'@'%';
--   GRANT SELECT, INSERT              ON `vcc`.`dba_audit`      TO '<account>'@'%';
-- No DELETE grant on dba_audit by design (append-only audit trail); prune manually:
--   DELETE FROM dba_audit WHERE ts < NOW() - INTERVAL 180 DAY;
