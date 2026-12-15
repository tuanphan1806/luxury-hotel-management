import { execFileSync } from 'node:child_process';
import { expect } from '@playwright/test';
import { verifiedQaPostgres } from '../qa/require-isolation';

// Each handover fixture has one cash receipt, one refund and a dedicated drawer.
// Compare the persisted amounts and actors independently of the service's DTOs.
export function checkHandoverLedger(stayId: number, refundId: string, drawer: number,
  gross: number, paidOut: number, reassigned: boolean) {
  const result = execFileSync('docker', [
    'exec', '-i', verifiedQaPostgres(), 'psql', '-XAtq', '-U', 'hotel_qa', '-d', 'hotel_qa',
    '-v', 'ON_ERROR_STOP=1', '-v', 'stay=' + stayId, '-v', 'refund=' + refundId,
  ], { encoding: 'utf8', input: `
    BEGIN READ ONLY;
    SELECT json_build_object(
      'received', p.received_amount, 'accepted', p.accepted_amount, 'returned', r.actual_refund_amount,
      'invoiceGross', i.gross_received_amount, 'invoiceRefund', i.completed_refund_amount,
      'invoiceNet', i.total_amount, 'due', i.balance_amount,
      'drawer', s.id, 'closed', s.status = 'CLOSED', 'drawerNet', s.expected_cash_amount,
      'movements', (SELECT count(*) FROM cash_movements WHERE cashier_shift_id=s.id),
      'owner', r.cash_claim_user_id=s.opened_by AND r.cash_claim_user_id=m.created_by,
      'cashOut', m.amount, 'cashIn', c.amount,
      'journals', (SELECT count(*) FROM financial_journal_entries j
        WHERE (j.source_type='PAYMENT_REFUND' AND j.source_id=r.id)
           OR (j.source_type='PAYMENT_TRANSACTION' AND j.source_id=p.id)),
      'receiptDebit', (SELECT total_debit FROM financial_journal_entries
        WHERE source_type='PAYMENT_TRANSACTION' AND source_id=p.id),
      'refundCredit', (SELECT total_credit FROM financial_journal_entries
        WHERE source_type='PAYMENT_REFUND' AND source_id=r.id),
      'auditRoles', (SELECT json_agg(a.actor_role ORDER BY a.id) FROM reservation_audit_logs a
        WHERE a.target_type='PAYMENT_REFUND' AND a.target_id=r.id AND a.action='REFUND'),
      'signedByOwner', (SELECT a.actor_user_id=r.cash_claim_user_id FROM reservation_audit_logs a
        WHERE a.target_type='PAYMENT_REFUND' AND a.target_id=r.id AND a.action='REFUND' ORDER BY a.id DESC LIMIT 1)
    )
    FROM payment_refunds r
    JOIN payment_transactions p ON p.id=r.payment_transaction_id AND p.reservation_id=:'stay'::bigint
    JOIN reservation_invoices i ON i.reservation_id=p.reservation_id
    JOIN cashier_shifts s ON s.id=r.cash_claim_shift_id
    JOIN cash_movements m ON m.refund_id=r.id AND m.cashier_shift_id=s.id AND m.direction='OUT'
    JOIN cash_movements c ON c.payment_transaction_id=p.id AND c.cashier_shift_id=s.id AND c.direction='IN'
    WHERE r.id=:'refund' AND r.status='SUCCEEDED' AND r.channel='CASH_AT_COUNTER';
    COMMIT;
  ` });
  expect(JSON.parse(result)).toEqual({
    received: gross, accepted: gross, returned: paidOut,
    invoiceGross: gross, invoiceRefund: paidOut, invoiceNet: gross - paidOut, due: 0,
    drawer, closed: true, drawerNet: gross - paidOut, movements: 2, owner: true,
    cashOut: paidOut, cashIn: gross, journals: 2, receiptDebit: gross, refundCredit: paidOut,
    auditRoles: reassigned ? ['STAFF', 'ADMIN', 'STAFF', 'STAFF'] : ['STAFF', 'STAFF'],
    signedByOwner: true,
  });
}
