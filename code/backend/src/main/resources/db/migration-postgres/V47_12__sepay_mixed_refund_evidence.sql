-- A hold set alone cannot reconstruct the original RF/TK pairs.
ALTER TABLE payment_provider_events ADD COLUMN mixed_refund_hash varchar(64);

-- Earlier single-RF, conflicting-revision notices were quarantined without
-- indexing their RF. Do not alter any receipt, completed refund or journal.
INSERT INTO sepay_disputed_refunds (event_id, refund_code)
SELECT id, payment_code FROM payment_provider_events
WHERE provider = 'SEPAY' AND status = 'REVIEW_REQUIRED'
  AND last_error = 'SEPAY_RECEIPT_CONFLICT'
  AND lower(coalesce(transfer_type, '')) <> 'in'
  AND payment_code ~ '^RF[A-Z0-9]{16}$'
  AND refund_attempt IS NULL AND compact_payload_hash IS NOT NULL
  AND verified_receipt_hash IS NULL AND reviewed_at_utc IS NULL
ON CONFLICT (event_id, refund_code) DO NOTHING;
