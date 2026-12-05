ALTER TABLE payment_refunds
    ADD COLUMN recipient_correction_requested_at timestamptz,
    ADD COLUMN recipient_qr_version bigint;
