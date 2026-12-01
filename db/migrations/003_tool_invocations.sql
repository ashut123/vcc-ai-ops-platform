-- Phase 2 Batch 2 — per-@Tool-call invocation log.
--
-- RUN AS: `vcc` (or any account with DDL on the vcc schema). vcc_portal has no DDL.
--
-- WHY A CLASSIFIED `outcome` AND NOT A BOOLEAN:
--   No @Tool method in vcc-database-tool ever throws (`grep -c "throw new"` = 0). Every
--   failure path RETURNS A STRING. So an ok/fail flag derived from catching exceptions would
--   report 100% success even when the tool failed. The outcome is therefore classified from
--   the returned payload. Values:
--     OK        - anything not matching a known failure prefix
--     ERROR     - "Error:", "Query error:", "Error counting", "Error listing tables:", ...
--     REJECTED  - the read-only guard blocked it ("Only read-only SELECT queries are
--                 allowed.", "Disallowed keyword in query:", ...). THE SECURITY SIGNAL:
--                 this is the only place the guard's activity becomes visible.
--     BAD_INPUT - "Invalid table name", "Please provide a table name.", ...
--     EMPTY     - valid call, no data ("No plan found for:", "Table '...' does not exist")
--     EXCEPTION - a real throw; expected to stay at zero
--
-- `detail` IS MSISDN-REDACTED before storage. Tool output contains full subscriber numbers
-- (getServiceForMsisdn returns them verbatim), so without redaction this table would become
-- an unmasked MSISDN store. See CLAUDE.md §5.
--
-- Volume is ~1 row per question. No DELETE grant, so no purge job; prune manually:
--   DELETE FROM vcc_portal_tool_invocations WHERE ts < NOW() - INTERVAL 90 DAY;

CREATE TABLE IF NOT EXISTS `vcc_portal_tool_invocations` (
  `id`      BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `ts`      DATETIME     NOT NULL,     -- DB-stamped via NOW(); see the Phase 1 timezone note
  `tool`    VARCHAR(64)  NOT NULL,
  `outcome` VARCHAR(16)  NOT NULL,
  `ms`      INT UNSIGNED NOT NULL,
  `detail`  VARCHAR(200) NULL,
  PRIMARY KEY (`id`),
  KEY `idx_ts` (`ts`),
  KEY `idx_tool_ts` (`tool`,`ts`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- Grant needed when vcc-mcp-client moves off `vcc` to `vcc_portal`:
--   GRANT INSERT, SELECT ON `vcc`.`vcc_portal_tool_invocations`
--         TO 'vcc_portal'@'localhost', 'vcc_portal'@'192.168.1.91';
-- Without it, tool logging stops silently — the app surfaces tableAvailable:false.
