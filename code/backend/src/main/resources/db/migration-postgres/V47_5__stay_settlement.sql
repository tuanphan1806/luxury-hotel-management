-- Existing transactions and stays have no inferred payer, transfer or credit assignment.
ALTER TABLE reservation_rooms ADD COLUMN settlement_terms jsonb;
ALTER TABLE payment_transactions
    ADD COLUMN stay_tender jsonb,
    ADD CONSTRAINT ck_payment_stay_tender CHECK (
        stay_tender IS NULL OR (
            purpose = 'FINAL_PAYMENT' AND room_folio_collection_id IS NULL
            AND collection_intent IS NULL AND expected_amount IS NOT NULL
            AND expected_amount BETWEEN 1 AND 9999999999
            AND jsonb_typeof(stay_tender) = 'object'
            AND stay_tender ?& ARRAY['payerId','operatorId','shiftId','before','requested']
        )
    );
