-- Phase 1 — portal metrics time-series table.
--
-- RUN AS: `vcc` (or any account with DDL on the vcc schema).
--         `vcc_portal` deliberately has NO DDL privilege, so it cannot create this itself.
-- RUN BEFORE: 002_vcc_portal_user.sql is optional-order (MariaDB allows granting on a
--             table that does not exist yet), but creating the table first is cleaner.
--
-- This table is the self-contained replacement for Prometheus, per CLAUDE.md §4.
-- It exists because several metrics have no historical source anywhere else:
--   * db.slow_queries  — information_schema.processlist is live-only, rows vanish in seconds
--   * health.*         — service up/down is not recorded by anything
--   * subscribers.*    — the shards hold current state; no column dates a STATUS change
--
-- Growth at the shipped cadences is ~6,150 rows/day (~2.2M/year, ~200 MB with the index).
-- There is intentionally NO retention job: vcc_portal has no DELETE grant. When you want
-- automatic pruning, add `GRANT DELETE ON vcc.vcc_portal_metrics TO 'vcc_portal'@...`
-- and a scheduled purge. Until then, prune manually if needed:
--   DELETE FROM vcc_portal_metrics WHERE ts < NOW() - INTERVAL 90 DAY;

CREATE TABLE IF NOT EXISTS `vcc_portal_metrics` (
  `id`     BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `metric` VARCHAR(64)     NOT NULL,
  `value`  DOUBLE          NOT NULL,
  `ts`     DATETIME        NOT NULL,
  PRIMARY KEY (`id`),
  -- Serves both access patterns: "latest value for metric X" (MAX(ts) per metric) and
  -- "metric X over the last N minutes" (range scan). Leading column must be `metric`.
  KEY `idx_metric_ts` (`metric`,`ts`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- Verify:
--   SHOW CREATE TABLE vcc_portal_metrics;
--   SELECT COUNT(*) FROM vcc_portal_metrics;          -- 0 until the sampler runs
--   SELECT metric, COUNT(*), MAX(ts) FROM vcc_portal_metrics GROUP BY metric;
