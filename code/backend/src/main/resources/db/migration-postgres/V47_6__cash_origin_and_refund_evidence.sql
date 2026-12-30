-- A counter receipt survives room moves. Leave unverified historical sources untouched.
ALTER TABLE payment_transactions ADD COLUMN cash_origin jsonb;
-- Verification belongs to a specific obligation, separate from original stay/consent data.
ALTER TABLE payment_refunds ADD COLUMN payout_evidence jsonb;
