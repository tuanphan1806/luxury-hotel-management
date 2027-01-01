-- Negative evidence only. Do not reconstruct prior deliveries or change a signed receipt.
ALTER TABLE payment_provider_events
    ADD COLUMN supplement_amount bigint,
    ADD COLUMN supplement_reference varchar(255),
    ADD COLUMN supplement_time timestamptz,
    ADD COLUMN supplement_direction varchar(10),
    ADD COLUMN supplement_attempt varchar(48);
