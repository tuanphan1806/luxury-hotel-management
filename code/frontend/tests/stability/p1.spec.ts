import { randomUUID } from 'node:crypto';
import { test, expect } from '@playwright/test';
import { qaData } from '../qa/room-folio-stay';
import { cashier, excess, prepareRefund, stay, type Payment, type Refund } from './settlement';

test('P1-01 stale amount must never become a larger cash receipt', async ({ request }) => {
  const s = await stay(request);
  const staff = await cashier(request, s);
  const before = await s.balance();
  const command = s.tender(before);
  await s.fee(100000);
  const after = await s.balance();
  expect(after.outstandingAmount).toBe(before.outstandingAmount + 100000);
  const stale = await staff.post('/api/payments/cash', command);
  const actual = await s.balance();
  console.log({ displayed: command.expectedAmount, status: stale.status(), collected: actual.acceptedAmount });
  expect([400, 409]).toContain(stale.status());
  expect((await stale.json()).message).toMatch(/thay đổi/);
  expect(actual.acceptedAmount).toBe(0);
  const key = randomUUID();
  const submit = () => staff.post('/api/payments/cash', s.tender(after), key);
  // Ignore the first result until the retry has completed, as on a lost response.
  const lost = await submit();
  const retry = await qaData<Payment>(await submit());
  expect(retry.transactionId).toBe((await qaData<Payment>(lost)).transactionId);
  expect(retry.acceptedAmount).toBe(after.outstandingAmount);
  expect((await staff.post('/api/payments/cash', command, key)).status()).toBe(409);
  expect((await s.close()).grossPaidAmount).toBe(after.outstandingAmount);
  await staff.close();
});

test('P1-02 reserved refund cannot fund a new cash or QR collection', async ({ request }) => {
  const s = await excess(request);
  // Cash has left the drawer before the other desk adds the charge. Until
  // confirmation the claim remains reserved and cannot be spent a second time.
  const claimed = await s.begin(s.refund);
  await s.fee(s.refund.amount);
  const b = await s.balance();
  expect(b.reservedRefundAmount).toBe(s.refund.amount);
  expect(b.requiredAmount).toBe(s.paid);
  expect((await s.patch(s.checkout, {})).status()).toBe(400);
  const qr = await s.post('/api/payments/create', { ...s.tender(b), provider: 'SEPAY' });
  if (qr.ok()) {
    const payment = await qaData<Payment>(qr);
    expect((await s.post('/api/payments/result/' + payment.transactionId + '/abandon', {})).status()).toBe(204);
  }
  const cash = await s.post('/api/payments/cash', s.tender(await s.balance()));
  console.log({ received: s.paid, reserved: b.reservedRefundAmount, qr: qr.status(), cash: cash.status() });
  for (const res of [qr, cash]) {
    expect.soft([400, 409]).toContain(res.status());
    expect.soft((await res.json()).message ?? '').toMatch(/hoàn/);
  }
  expect((await s.balance()).acceptedAmount).toBe(b.acceptedAmount);
  const restart = await s.post('/api/reservation-operations/refunds/' + claimed.refundId + '/begin-cash',
    { version: claimed.refundVersion });
  expect(restart.status()).toBe(409);
  expect((await s.balance()).reservedRefundAmount).toBe(s.refund.amount);
  const settled = await qaData<Refund>(await s.complete(claimed));
  expect(settled.status).toBe('SUCCEEDED');
  expect((await s.cash()).acceptedAmount).toBe(s.refund.amount);
  expect(await s.close()).toMatchObject({ grossPaidAmount: s.paid + s.refund.amount,
    completedRefundAmount: s.refund.amount, totalAmount: s.paid });
});

test('P1-03 drawer cannot close or change hands while the cashier is paying a cash refund', async ({ request }) => {
  const booking = await stay(request);
  const cashierA = await cashier(request, booking);
  const s = await prepareRefund(booking, 20000, cashierA.post);
  const claim = await cashierA.begin(s.refund);
  const closed = await cashierA.post('/api/work-schedules/assignments/' + cashierA.close.assignmentId + '/check-out',
    { note: 'QA close during handover' });
  const takeover = await s.complete(claim);
  console.log({ close: closed.status(), otherOperator: takeover.status() });
  expect.soft([400, 409]).toContain(closed.status());
  expect([400, 403, 409]).toContain(takeover.status());
  expect((await s.balance()).reservedRefundAmount).toBe(20000);
  const key = randomUUID();
  for (let i = 0; i < 2; i++) {
    expect(await qaData<Refund>(await cashierA.complete(claim, key))).toMatchObject({ status: 'SUCCEEDED', amount: 20000 });
  }
  await cashierA.close();
  expect(await s.read('/api/accounting/cashier-shifts/' + cashierA.close.shiftId))
    .toMatchObject({ expectedCashAmount: s.paid - 20000, cashIncomeAmount: s.paid, cashRefundAmount: 20000 });
  expect(await s.close()).toMatchObject({ grossPaidAmount: s.paid, completedRefundAmount: 20000 });
});
