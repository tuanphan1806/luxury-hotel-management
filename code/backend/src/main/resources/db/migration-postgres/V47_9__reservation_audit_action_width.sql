-- Store the full enum name, including automatic checkout reconciliation.
-- Keep the legacy action column aligned with action_code and preserve append-only history.
ALTER TABLE reservation_audit_logs ALTER COLUMN action TYPE varchar(80);
