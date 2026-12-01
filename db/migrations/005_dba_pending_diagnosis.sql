-- Phase 6 of docs/dba-port-spec.md — the portal's pending-approval cards need to show the
-- Tier-2 (Sarvam) advisory opinion that was attached when the card was created, not just the
-- bare action. A separate migration (not folded into 004) because 004 may already be applied
-- live; this only adds a column, it never touches existing rows' meaning.

ALTER TABLE `dba_pending`
  ADD COLUMN `diagnosis_json` JSON NULL AFTER `source_code`;
