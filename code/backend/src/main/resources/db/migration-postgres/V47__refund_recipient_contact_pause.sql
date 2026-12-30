ALTER TABLE payment_refunds
    ADD COLUMN recipient_contact_paused boolean NOT NULL DEFAULT false;
