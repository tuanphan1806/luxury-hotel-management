-- One bank event may name several refunds. This is a hold, never an
-- allocation or a second payment. Preserve the original receipt and journal.
CREATE TABLE sepay_disputed_refunds (
    event_id varchar(255) NOT NULL REFERENCES payment_provider_events(id) ON DELETE CASCADE,
    refund_code varchar(18) NOT NULL,
    PRIMARY KEY (event_id, refund_code),
    CONSTRAINT ck_sepay_disputed_refund_code CHECK (refund_code ~ '^RF[A-Z0-9]{16}$')
);
CREATE INDEX ix_sepay_disputed_refund_code ON sepay_disputed_refunds (refund_code, event_id);
