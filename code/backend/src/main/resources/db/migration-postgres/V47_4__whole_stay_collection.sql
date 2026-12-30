-- Historical payments have no advance mandate, even if the balance subsequently falls.
ALTER TABLE payment_transactions
    ADD COLUMN collection_intent varchar(12),
    ADD COLUMN confirmed_balance bigint,
    ADD COLUMN confirmed_revision varchar(36),
    ADD COLUMN confirmed_version bigint,
    ADD CONSTRAINT ck_payment_whole_stay_confirmation CHECK (
        num_nonnulls(collection_intent, confirmed_balance, confirmed_revision, confirmed_version) = 0
        OR (
            num_nonnulls(collection_intent, confirmed_balance, confirmed_revision, confirmed_version) = 4
            AND purpose = 'FINAL_PAYMENT' AND room_folio_collection_id IS NULL
            AND expected_amount IS NOT NULL AND expected_amount BETWEEN 1 AND 9999999999
            AND collection_intent = CASE
                WHEN expected_amount > confirmed_balance THEN 'ADVANCE'
                WHEN expected_amount = confirmed_balance THEN 'FULL'
                ELSE 'PARTIAL'
            END
        )
    );
