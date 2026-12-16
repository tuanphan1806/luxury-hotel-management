ALTER TABLE payment_refunds
    ADD COLUMN bank_payout_user_id bigint REFERENCES users(id);

-- A mutable login cannot identify the initiating account. Preserve the
-- original payout time and recipient for the existing reconciliation flow.
UPDATE payment_refunds
SET payout_reconciliation_required = true,
    version = version + 1
WHERE channel = 'MANUAL_BANK_TRANSFER'
  AND payout_started_at IS NOT NULL
  AND completion_provider_event_id IS NULL
  AND status IN ('REQUESTED', 'PROCESSING', 'READY_FOR_MANUAL_TRANSFER')
  AND NOT payout_reconciliation_required;
