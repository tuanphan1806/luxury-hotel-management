-- Automatic closure records net cash flows, not a physical till count.
-- A different cashier may have received the original payment.
ALTER TABLE cashier_shifts
    DROP CONSTRAINT chk_cashier_shift_expected_cash,
    ADD CONSTRAINT chk_cashier_shift_expected_cash CHECK (
        expected_cash_amount IS NULL OR expected_cash_amount >= 0
        OR (status = 'CLOSED' AND counted_cash_amount IS NULL AND variance_amount IS NULL)
    );
