type Receipt = {
  status: string;
  amount: number;
  receivedAmount?: number | null;
  refundAmount?: number | null;
  completedRefundAmount?: number | null;
  refundOutstandingAmount?: number | null;
  completedRefundByChannel?: Record<string, number> | null;
};

type Invoice = {
  payments: Receipt[];
  settlementStatus?: string;
  completedRefundAmount?: number | null;
  refundedAmount: number;
};

// Historical snapshots do not distinguish requested from paid on each receipt.
// Only attribute a total to individual lines when the complete set reconciles.
export function legacyRefundsSettled(invoice: Invoice) {
  const total = invoice.completedRefundAmount ?? invoice.refundedAmount;
  return total > 0 && invoice.settlementStatus !== 'REFUND_PENDING'
    && invoice.payments.every(p => p.status !== 'REFUND_PENDING' && !p.refundOutstandingAmount)
    && total === invoice.payments.reduce((sum, p) => sum + (p.refundAmount ?? p.completedRefundAmount ?? 0), 0);
}

export function receiptRefund(payment: Receipt, legacySettled: boolean) {
  const tracked = payment.refundAmount ?? 0;
  const received = payment.receivedAmount ?? payment.amount;
  const completed = payment.completedRefundAmount ??
    (payment.status === 'REFUNDED' || legacySettled ? tracked : 0);
  const outstanding = payment.refundOutstandingAmount ??
    (payment.status === 'REFUND_PENDING' ? Math.max(0, tracked - completed) : 0);
  const channels = Object.entries(payment.completedRefundByChannel ?? {}).filter(([, value]) => value > 0);
  return {
    completed, outstanding, channels,
    full: completed > 0 && completed === received,
    unverified: Math.max(0, tracked - completed - outstanding),
  };
}

export function invoiceRefundTotals(invoice: Invoice) {
  const legacySettled = legacyRefundsSettled(invoice);
  const lines = invoice.payments.map(p => receiptRefund(p, legacySettled));
  const outstanding = lines.reduce((sum, row) => sum + row.outstanding, 0);
  const pending = invoice.settlementStatus === 'REFUND_PENDING' || outstanding > 0;
  // Old pending snapshots used gross minus available funds as the refund
  // total. That can include a reserve, so only count payouts backed by lines.
  const completed = pending ? lines.reduce((sum, row) => sum + row.completed, 0)
    : invoice.completedRefundAmount ?? invoice.refundedAmount;
  return { legacySettled, pending, completed, outstanding };
}
