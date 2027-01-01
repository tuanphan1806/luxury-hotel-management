import { feeQuote } from "../qa/fee-quote";
import { randomUUID } from 'node:crypto';
import { expect, type APIRequestContext, type Page } from '@playwright/test';
import { requireIsolation } from '../qa/require-isolation';
import { createFolioStay, qaData, type QaRoom } from '../qa/room-folio-stay';
import { orderedQaRooms } from '../qa/fixture-rooms';
import { createShiftStaff, openStaffShift } from '../qa/staff-shift';

export type Balance = {
  requiredAmount: number; acceptedAmount: number; outstandingAmount: number;
  reservedRefundAmount: number; refundPending: boolean; paymentRevision?: string;
};
export type Refund = { refundId: string; bookingId: number; refundVersion: number; amount: number; status: string;
  cashDrawer?: number; proposedDrawer?: number; cashClaimedBy?: string; cashSource?: string;
  mayHandOver?: boolean; mine?: boolean; screenOwner?: boolean; cashReleaseAllowed?: boolean;
  actualRefundAmount?: number; verificationRequired?: boolean; verifiedReceiver?: string;
  receiptPayerKey?: string; transactionId?: string; refundChannel?: string; reportedCash?: boolean };
export type Payment = { status: string; transactionId: string; acceptedAmount: number; expectedAmount: number };
export type Invoice = { totalAmount: number; grossPaidAmount: number; completedRefundAmount: number;
  netPaidAmount: number; balanceAmount: number };

export async function desk(request: APIRequestContext, username = 'admin', password = '123456') {
  requireIsolation();
  const api = process.env.E2E_QA_API!;
  const { accessToken: token } = await qaData<{accessToken: string}>(await request.post(api + '/auth/login',
    { data: { username, password } }));
  const headers = { Authorization: 'Bearer ' + token };
  const read = <T>(path: string) => request.get(api + path, { headers }).then(res => qaData<T>(res));
  const write = (method: string) => (path: string, data: unknown, key: string = randomUUID()) =>
    request.fetch(api + path, { method, data, headers: { ...headers, 'Idempotency-Key': key } });
  const post = write('POST');
  const patch = write('PATCH');
  // One desk is one document, even when another desk logs into the same account.
  const screen = randomUUID();
  const path = (r: Refund) => '/api/reservation-operations/refunds/' + r.refundId + '/';
  const cashStatus = (r: Refund) => post(path(r) + 'cash-status', { version: r.refundVersion, screen })
    .then(res => qaData<Refund>(res));
  const claimBody = async (r: Refund) => {
    const position = await cashStatus(r);
    return { version: r.refundVersion, screen, expectedDrawer: position.proposedDrawer ?? null };
  };
  const tryBegin = async (r: Refund) => post(path(r) + 'begin-cash', await claimBody(r));
  const begin = (r: Refund) => tryBegin(r).then(res => qaData<Refund>(res));
  const complete = (r: Refund, key?: string) => patch('/api/payments/refund/' + r.refundId + '/cash-complete',
    { confirmed: true, version: r.refundVersion, screen }, key);
  const awaitPermit = async (r: Refund) => {
    await expect.poll(async () => (await cashStatus(r)).mayHandOver, {timeout: 6500}).toBe(true);
    const current = await cashStatus(r);
    expect(current).toMatchObject({ screenOwner: true, mine: true, mayHandOver: true });
    return current;
  };
  const rooms = () => read<QaRoom[]>('/api/rooms/search?status=AVAILABLE&cleaningStatus=CLEAN').then(orderedQaRooms);
  return { token, post, patch, read, screen, cashStatus, claimBody, tryBegin, begin, awaitPermit, complete, rooms };
}

export async function cashier(request: APIRequestContext, admin: Awaited<ReturnType<typeof desk>>) {
  const user = await createShiftStaff(request, admin.token);
  const operator = await desk(request, user.username, user.password);
  const close = await openStaffShift(request, admin.token, operator.token);
  return { ...operator, close, user };
}

export async function stay(request: APIRequestContext, roomCount = 1) {
  const admin = await desk(request);
  const chosen = (await admin.rooms()).slice(0, roomCount);
  expect(chosen).toHaveLength(roomCount);
  const booking = await createFolioStay(admin.post, chosen, 'QA Settlement');
  const path = '/api/reservations/' + booking.id;
  const checkout = '/api/reservations/check-out/' + booking.id;
  const balance = () => admin.read<Balance>(path + '/checkout-reconciliation');
  const fee = async (additionalFee: number) => qaData(await admin.patch(checkout + '/additional-fee', { ...await feeQuote(admin.read, checkout),
    additionalFee, reasonCode: 'QA_EXTRA_FEE', reason: 'Điều chỉnh phụ phí kiểm thử',
  }));
  const tender = (b: Balance) => ({ bookingId: booking.id, purpose: 'FINAL_PAYMENT',
    expectedAmount: b.outstandingAmount, paymentRevision: b.paymentRevision });
  const cash = async () => qaData<Payment>(await admin.post('/api/payments/cash', tender(await balance())));
  const close = async () => {
    await qaData(await admin.patch(checkout, {}));
    const invoice = await admin.read<Invoice>(path + '/invoice');
    expect(invoice.netPaidAmount).toBe(invoice.grossPaidAmount - invoice.completedRefundAmount);
    expect(invoice.balanceAmount).toBe(0);
    expect(invoice.totalAmount).toBe(invoice.netPaidAmount);
    expect(await admin.read<Invoice>(path + '/invoice')).toEqual(invoice);
    return invoice;
  };
  const url = '/dashboard/reservations?reservationCode=' + booking.reservationCode;
  return { ...admin, booking, checkout, balance, fee, tender, cash, close, url };
}

export async function excess(request: APIRequestContext, amount = 100000) {
  const s = await stay(request);
  return prepareRefund(s, amount);
}

export async function prepareRefund(s: Awaited<ReturnType<typeof stay>>, amount: number, payer = s.post) {
  await s.fee(amount);
  const paid = (await qaData<Payment>(await payer('/api/payments/cash', s.tender(await s.balance())))).acceptedAmount;
  await s.fee(0);
  const b = await s.balance();
  expect(b.requiredAmount).toBe(paid - amount);
  await qaData(await s.patch(s.checkout + '/refund', {
    refundChannel: 'CASH_AT_COUNTER', expectedRefundAmount: amount, paymentRevision: b.paymentRevision,
  }));
  const rows = (await s.read<Refund[]>('/api/payments/refunds/pending')).filter(r => r.bookingId === s.booking.id);
  expect(rows).toHaveLength(1);
  expect(rows[0]).toMatchObject({ amount, status: 'REQUESTED' });
  return { ...s, paid, refund: rows[0] };
}

export async function openDesk(page: Page, url: string, user = { username: 'staff1', password: '123456' }) {
  requireIsolation();
  await page.goto('/login');
  await page.locator('#login-email').fill(user.username);
  await page.locator('#login-password').fill(user.password);
  await page.getByRole('button', { name: 'Đăng nhập', exact: true }).click();
  await page.waitForURL(/\/dashboard/);
  await page.goto(url);
}
