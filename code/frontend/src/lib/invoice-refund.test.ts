import { describe, expect, it } from 'vitest';
import { legacyRefundsSettled, receiptRefund } from './invoice-refund';

describe('invoice refund evidence', () => {
  const cash = { status: 'SUCCESS', amount: 300000, refundAmount: 100000 };
  it('only infers a historical partial refund when every recorded amount reconciles', () => {
    const invoice = { payments: [cash, cash], settlementStatus: 'PAID', refundedAmount: 200000 };
    expect(receiptRefund(cash, legacyRefundsSettled(invoice))).toMatchObject({ completed: 100000, full: false });
    for (const total of [0, 100000, 300000]) {
      const verified = legacyRefundsSettled({ ...invoice, completedRefundAmount: total });
      expect(receiptRefund(cash, verified)).toMatchObject({ completed: 0, unverified: 100000 });
    }
    expect(legacyRefundsSettled({ ...invoice, settlementStatus: 'REFUND_PENDING' })).toBe(false);
    expect(receiptRefund({ ...cash, status: 'REFUND_PENDING' }, false)).toMatchObject({ outstanding: 100000, completed: 0 });
    expect(receiptRefund({ ...cash, status: 'REFUNDED', receivedAmount: 100000 }, false)).toMatchObject({ full: true });
  });
  it('uses the receipt outcome, separates reserves and itemizes actual channels', () => {
    const row = receiptRefund({
      ...cash, completedRefundAmount: 60000, refundOutstandingAmount: 40000,
      completedRefundByChannel: { CASH_AT_COUNTER: 10000, MANUAL_BANK_TRANSFER: 50000, OTHER: 0 },
    }, true);
    expect(row).toMatchObject({ completed: 60000, full: false, outstanding: 40000, unverified: 0 });
    expect(row.channels).toEqual([['CASH_AT_COUNTER', 10000], ['MANUAL_BANK_TRANSFER', 50000]]);
    expect(receiptRefund({ ...cash, completedRefundAmount: 0, refundOutstandingAmount: 0 }, true).completed).toBe(0);
    expect(receiptRefund({ status: 'SUCCESS', amount: 20000 }, false).full).toBe(false);
  });
});
