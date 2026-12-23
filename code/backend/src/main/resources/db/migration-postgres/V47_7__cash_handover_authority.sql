-- Null fields retain the historical shift association. Do not infer an off-shift payment for old rows.
ALTER TABLE payment_refunds
    ADD COLUMN cash_source varchar(16),
    ADD COLUMN cash_screen_hash varchar(64),
    ADD COLUMN cash_ready_at timestamptz,
    ADD COLUMN cash_reported_at timestamptz,
    ADD CONSTRAINT ck_cash_source CHECK (cash_source IS NULL OR
        (cash_source = 'OFF_SHIFT' AND cash_claim_shift_id IS NULL) OR
        (cash_source = 'DRAWER' AND cash_claim_shift_id IS NOT NULL));
