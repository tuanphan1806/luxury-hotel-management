-- Only the authenticated intake path can attest to validated fields. Never
-- infer this from a legacy bigint, which may already have lost a fraction.
ALTER TABLE payment_provider_events
    ADD COLUMN verified_receipt_hash varchar(64),
    ADD COLUMN compact_payload_hash varchar(64);
