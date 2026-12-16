import { randomUUID } from 'node:crypto';
import { expect, test, type APIRequestContext, type Page } from '@playwright/test';
import { qaData, walkInBody, type QaStay } from '../qa/room-folio-stay';
import { settleThroughSignedWebhook } from '../qa/sepay-fixture';
import { desk, openDesk, type Balance, type Invoice, type Payment, type Refund } from './settlement';

type Quote = Balance & { reservationVersion: number; deltaAmount: number; status: string };
type Qr = Payment & { transferContent: string; transactionReference: string; qrCodeUrl: string };
const cash = '/api/payments/cash';
const qr = '/api/payments/create';

async function checkIn(request: APIRequestContext, price = 900000) {
  const admin = await desk(request);
  const [room] = await admin.rooms();
  const body = {
    ...walkInBody([room], 'QA whole stay'),
    priceOverrides: [{ roomTypeId: room.roomTypeId, newUnitPrice: price, reasonCode: 'QA_RATE', note: 'Giá QA' }],
  };
  const { reservation } = await qaData<{ reservation: QaStay }>(await admin.post('/api/reservations/walk-in/v2', body));
  const path = '/api/reservations/' + reservation.id;
  const checkout = '/api/reservations/check-out/' + reservation.id;
  const balance = () => admin.read<Quote>(path + '/checkout-reconciliation');
  const command = (b: Quote, amount: number, method = cash) => {
    const due = b.requiredAmount - b.acceptedAmount;
    return {
      bookingId: reservation.id, purpose: 'FINAL_PAYMENT', paymentRevision: b.paymentRevision, expectedAmount: amount,
      ...(method === qr ? { provider: 'SEPAY' } : {}),
      wholeStay: { intent: amount > due ? 'ADVANCE' : amount === due ? 'FULL' : 'PARTIAL',
        balance: due, version: b.reservationVersion, operator: 'ADMIN:1', ...(method === cash ? { shiftId: 0 } : {}) },
    };
  };
  const fee = (additionalFee: number) => admin.patch(checkout + '/additional-fee', {
    additionalFee, reasonCode: 'QA_EXTRA_FEE', reason: 'Phụ phí kiểm thử',
  }).then(qaData);
  const url = '/dashboard/reservations?reservationCode=' + reservation.reservationCode;
  expect(await balance()).toMatchObject({ requiredAmount: price, acceptedAmount: 0 });
  return { ...admin, path, checkout, reservation, balance, command, fee, url };
}

for (const method of [cash, qr]) {
  test('whole-stay confirmation, replay and advance ' + method, async ({ request }) => {
    const s = await checkIn(request);
    let paid = 0;
    for (const [index, n] of [450000, 450000, 1, 200000].entries()) {
      const b = await s.balance();
      const data = s.command(b, n, method);
      const key = randomUUID();
      const first = await qaData<Qr>(await s.post(method, data, key));
      expect(first.expectedAmount).toBe(n);
      expect(await qaData(await s.post(method, data, key))).toMatchObject({ transactionId: first.transactionId });
      expect((await s.post(method, { ...data, expectedAmount: n + 1 }, key)).status()).toBe(409);
      if (method === qr) {
        expect(first.status).toBe('PENDING');
        expect(first.qrCodeUrl).toBeTruthy();
        expect((await s.balance()).acceptedAmount).toBe(paid);
        await settleThroughSignedWebhook(request, first, 4810 + index);
      }
      paid += n;
      expect(await qaData(await s.post(method, data, key))).toMatchObject({
        transactionId: first.transactionId, status: 'SUCCESS', acceptedAmount: n,
      });
      expect((await s.post(method, data)).status()).toBe(400);
      expect(await s.balance()).toMatchObject({ acceptedAmount: paid, outstandingAmount: Math.max(0, 900000 - paid),
        deltaAmount: paid - 900000, refundPending: false, reservedRefundAmount: 0 });
    }
    await s.fee(200001);
    expect((await s.balance()).status).toBe('MATCHED');
    await qaData(await s.patch(s.checkout, {}));
    expect(await s.read<Invoice>(s.path + '/invoice')).toMatchObject({
      grossPaidAmount: paid, netPaidAmount: paid, totalAmount: paid, completedRefundAmount: 0, balanceAmount: 0,
    });
  });
}
