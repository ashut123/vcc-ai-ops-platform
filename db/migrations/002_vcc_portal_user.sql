-- Phase 1 — database accounts.
--
-- RUN AS: an account with GRANT rights (the existing `vcc`).
-- CHANGE THE PASSWORDS before running. Do not reuse `vcc`.
--
-- Two accounts, by design:
--   vcc_ro      -> vcc-database-tool (8091). The LLM-facing service. ZERO write ability.
--   vcc_portal  -> vcc-mcp-client   (8083). Reads everything, writes ONLY the metrics table.
--
-- Why two host rows per user: connecting via `localhost` and via `192.168.1.91` match
-- DIFFERENT account entries on this server (the existing `vcc@%` has no SUPER, while
-- `vcc@192.168.1.91` does). Both services currently use 192.168.1.91; vcc-action-tool
-- uses localhost. Creating both rows avoids a surprise later.
--
-- `incidents` is NOT created or granted here — deferred to Phase 5 (Option 2).

-- ---------------------------------------------------------------- read-only account
CREATE USER IF NOT EXISTS 'vcc_ro'@'localhost'      IDENTIFIED BY 'CHANGE_ME_STRONG';
CREATE USER IF NOT EXISTS 'vcc_ro'@'192.168.1.91'   IDENTIFIED BY 'CHANGE_ME_STRONG';

GRANT SELECT ON `vcc`.* TO 'vcc_ro'@'localhost', 'vcc_ro'@'192.168.1.91';

-- REQUIRED, not optional. Without PROCESS a user sees ONLY ITS OWN threads in
-- information_schema.processlist — and it does NOT raise an error. The Database Health
-- tile would render a confident "no slow queries" while structurally blind to every other
-- session. PROCESS is global-only; it cannot be scoped to one schema.
GRANT PROCESS ON *.* TO 'vcc_ro'@'localhost', 'vcc_ro'@'192.168.1.91';

-- ---------------------------------------------------------------- portal writer account
CREATE USER IF NOT EXISTS 'vcc_portal'@'localhost'    IDENTIFIED BY 'CHANGE_ME_PORTAL';
CREATE USER IF NOT EXISTS 'vcc_portal'@'192.168.1.91' IDENTIFIED BY 'CHANGE_ME_PORTAL';

GRANT SELECT  ON `vcc`.* TO 'vcc_portal'@'localhost', 'vcc_portal'@'192.168.1.91';
GRANT PROCESS ON *.*     TO 'vcc_portal'@'localhost', 'vcc_portal'@'192.168.1.91';

-- Write scope: the portal-owned metrics table only. No UPDATE (samples are append-only),
-- no DELETE (see 001 for the retention note), no DDL.
GRANT INSERT, SELECT ON `vcc`.`vcc_portal_metrics`
      TO 'vcc_portal'@'localhost', 'vcc_portal'@'192.168.1.91';

FLUSH PRIVILEGES;

-- ---------------------------------------------------------------- verification
--   SHOW GRANTS FOR 'vcc_ro'@'192.168.1.91';
--     expect exactly: GRANT PROCESS ON *.*  +  GRANT SELECT ON `vcc`.*
--   SHOW GRANTS FOR 'vcc_portal'@'192.168.1.91';
--     expect the two above PLUS: GRANT INSERT, SELECT ON `vcc`.`vcc_portal_metrics`
--
-- Prove vcc_ro cannot write (expect ERROR 1142):
--   mysql -h 192.168.1.91 -u vcc_ro -p -e \
--     "UPDATE vcc_subscription_master_0 SET STATUS='I' WHERE MSISDN='x';" vcc
--
-- Prove vcc_portal can write metrics but not business tables:
--   mysql -h 192.168.1.91 -u vcc_portal -p -e \
--     "INSERT INTO vcc_portal_metrics(metric,\`value\`,ts) VALUES('probe',1,NOW());" vcc   -- ok
--   mysql -h 192.168.1.91 -u vcc_portal -p -e \
--     "UPDATE vcc_subscription_master_0 SET STATUS='I' WHERE MSISDN='x';" vcc              -- 1142
--
-- Prove PROCESS works (should list threads from other users, not just your own):
--   mysql -h 192.168.1.91 -u vcc_portal -p -e \
--     "SELECT USER, COUNT(*) FROM information_schema.processlist GROUP BY USER;" vcc
--
-- ---------------------------------------------------------------- then switch the services
-- vcc-database-tool/src/main/resources/application.properties -> vcc_ro
-- vcc-mcp-client/src/main/resources/application.properties    -> vcc_portal
-- Both are packaged INSIDE the jar, so a rebuild is required, not just a restart:
--   ./scripts/backend.sh build && ./scripts/backend.sh restart
