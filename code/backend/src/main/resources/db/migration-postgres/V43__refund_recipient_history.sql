-- payment_refunds.recipient_id selects the current recipient. Older, encrypted
-- recipient snapshots must keep their link to the same refund for audit.
ALTER TABLE refund_recipients DROP CONSTRAINT uk_refund_recipients_payment_refund;
