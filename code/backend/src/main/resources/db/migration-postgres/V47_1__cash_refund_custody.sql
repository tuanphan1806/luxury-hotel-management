ALTER TABLE payment_refunds
    ADD COLUMN cash_claim_user_id bigint REFERENCES users(id),
    ADD COLUMN cash_claim_shift_id bigint REFERENCES cashier_shifts(id);

-- Keep a hold on an identifiable open drawer during upgrade. A historical
-- login alone is not proof of identity, so only an admin can release it.
UPDATE payment_refunds r SET cash_claim_shift_id = s.id
FROM cashier_shifts s JOIN users u ON u.id = s.opened_by
WHERE r.channel = 'CASH_AT_COUNTER' AND r.status = 'REQUESTED'
  AND r.payout_started_at IS NOT NULL AND r.payout_started_by = u.username
  AND s.status IN ('OPEN', 'CLOSING') AND s.opened_at_utc <= r.payout_started_at;

CREATE INDEX ix_refund_cash_custody ON payment_refunds (cash_claim_shift_id, cash_claim_user_id)
    WHERE channel = 'CASH_AT_COUNTER' AND status = 'REQUESTED' AND payout_started_at IS NOT NULL;
