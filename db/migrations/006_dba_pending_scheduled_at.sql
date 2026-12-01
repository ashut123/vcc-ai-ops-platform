-- Deferred/scheduled execution for an already-approved pending action (2026-11-25): the
-- operator reviews and locks in an action now (same preview/approval bar as everything else),
-- but chooses to run it at a specific off-hours time instead of immediately - e.g. a large
-- cleanup at 3 AM to avoid any live-traffic impact. This is NOT unattended auto-approval: the
-- operator identity who scheduled it is recorded and used as the approver when it fires.

ALTER TABLE `dba_pending`
  ADD COLUMN `scheduled_at` DATETIME NULL AFTER `diagnosis_json`,
  ADD COLUMN `scheduled_by` VARCHAR(128) NULL AFTER `scheduled_at`;
