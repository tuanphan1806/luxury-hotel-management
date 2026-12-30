ALTER TABLE payment_refunds ADD COLUMN payout_reconciliation_required boolean NOT NULL DEFAULT false;
-- A legacy draft cannot establish whether the operator sent a payment instruction.
UPDATE payment_refunds SET payout_reconciliation_required = true
WHERE channel = 'MANUAL_BANK_TRANSFER' AND status IN ('REQUESTED', 'PROCESSING','READY_FOR_MANUAL_TRANSFER')
  AND (manual_fallback_opened_at_utc IS NOT NULL OR proof_asset_id IS NOT NULL OR payout_started_at IS NOT NULL
       OR (cancellation_id IS NULL AND recipient_id IS NOT NULL))
  AND completion_provider_event_id IS NULL;

ALTER TABLE reservation_restorations ADD COLUMN expires_at timestamptz;
UPDATE reservation_restorations SET expires_at = requested_at + interval '48 hours';
ALTER TABLE reservation_restorations ALTER COLUMN expires_at SET NOT NULL;
ALTER TABLE reservation_restorations DROP CONSTRAINT reservation_restorations_status_check;
ALTER TABLE reservation_restorations ADD CONSTRAINT reservation_restorations_status_check
    CHECK (status IN ('PENDING','APPROVED','REJECTED','WITHDRAWN','EXPIRED'));
CREATE INDEX idx_pending_restoration_expiry ON reservation_restorations(expires_at) WHERE status='PENDING';

-- Private receipt bytes never enter a public media bucket. Keys also identify drafts for normal cleanup.
CREATE TABLE refund_proof_content (object_key varchar(100) PRIMARY KEY, content bytea NOT NULL);
