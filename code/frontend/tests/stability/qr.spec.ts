import { randomUUID } from 'node:crypto';
import { expect, test } from '@playwright/test';
import { qaData } from '../qa/room-folio-stay';
import { settleThroughSignedWebhook } from '../qa/sepay-fixture';
import { desk, openDesk, stay, type Payment } from './settlement';

const create = '/api/payments/create';
const result = '/api/payments/result/';
type Qr = Payment & { transferContent: string; transactionReference: string; expiresAtUtc: string; qrCodeUrl: string };

test('P2-01 direct requests keep one valid intent per quote and never replay a closed QR', async ({ request }) => {
  const s = await stay(request);
  const other = await desk(request, 'staff2');
  const legacy = { bookingId: s.booking.id, purpose: 'FINAL_PAYMENT', provider: 'SEPAY' };
  const initial = s.tender(await s.balance());
  await s.fee(50000);
  expect((await s.post(create, initial)).status()).toBe(400);
  expect((await s.post('/api/payments/cash', { bookingId: s.booking.id })).status()).toBe(400);
  const current = s.tender(await s.balance());
  expect((await s.post(create, { ...current, paymentRevision: 'stale' })).status()).toBe(400);
  const wrongDesk = await request.post(process.env.E2E_QA_API + create, {
    data: current, headers: { Authorization: 'Bearer ' + s.token, 'X-Desk-Operator': 'ADMIN:0', 'Idempotency-Key': randomUUID() },
  });
  expect(wrongDesk.status()).toBe(409);
  const key = randomUUID();
  const attempts = await Promise.all([s.post(create, current, key), s.post(create, current, key),
    other.post(create, current), s.post(create, legacy)]);
  const qr = await qaData<Qr>(attempts[0]);
  for (const response of attempts) {
    expect(await qaData<Qr>(response)).toMatchObject({
      transactionId: qr.transactionId, status: 'PENDING', expectedAmount: current.expectedAmount,
    });
  }
  expect(qr.qrCodeUrl).toBeTruthy();
  expect(Date.parse(qr.expiresAtUtc)).toBeGreaterThan(Date.now());
  expect((await s.post(create, initial, key)).status()).toBe(409);
  expect((await s.post(result + qr.transactionId + '/abandon', {})).status()).toBe(204);
  const closed = await s.post(create, current, key);
  expect(closed.status()).toBe(409);
  expect(await closed.json()).toMatchObject({ code: 5085 });
  await s.fee(75000);
  expect((await s.post(create, current)).status()).toBe(400);
  const next = s.tender(await s.balance());
  const replacement = await qaData<Qr>(await s.post(create, next));
  expect(replacement.transactionId).not.toBe(qr.transactionId);
  expect(replacement.expectedAmount).toBe(initial.expectedAmount + 75000);
  await settleThroughSignedWebhook(request, replacement, 2101);
  expect((await s.balance()).acceptedAmount).toBe(next.expectedAmount);
  expect((await s.post(create, legacy)).status()).toBe(400);
  await s.close();
});

test('P2-01 late duplicate webhook for cancelled QR stays separate and pauses new collections', async ({ page, request }) => {
  const s = await stay(request);
  const before = await s.balance();
  const command = s.tender(before);
  const old = await qaData<Qr>(await s.post(create, command));
  expect((await s.post(result + old.transactionId + '/abandon', {})).status()).toBe(204);
  const key = randomUUID();
  const next = await qaData<Qr>(await s.post(create, command, key));
  expect(next.transactionId).not.toBe(old.transactionId);
  await settleThroughSignedWebhook(request, old, 2102);
  expect(await s.balance()).toMatchObject({ refundPending: true, acceptedAmount: 0 });
  expect((await s.post(create, command, key)).status()).toBe(400);
  for (const row of [old, next]) {
    const blocked = await s.read<Qr & { bankAccountNumber?: string }>(result + row.transactionId);
    expect.soft(blocked.qrCodeUrl).toBeFalsy();
    expect.soft(blocked.transferContent).toBeFalsy();
    expect.soft(blocked.bankAccountNumber).toBeFalsy();
  }
  await page.goto('/booking/payment-result?transactionId=' + next.transactionId);
  await expect(page.getByText(/Tạm dừng chuyển khoản/).last()).toBeVisible();
  await expect(page.locator('img[src*="sepay"]')).toHaveCount(0);
  expect((await s.post(result + next.transactionId + '/abandon', {})).status()).toBe(204);
  const legacy = { bookingId: s.booking.id, purpose: 'FINAL_PAYMENT' };
  expect((await s.post(create, legacy)).status()).toBe(400);
  expect((await s.post('/api/payments/cash', { ...legacy, expectedAmount: before.outstandingAmount })).status()).toBe(400);
  const pending = (await s.read<{ bookingId: number; amount: number }[]>('/api/payments/refunds/pending'))
    .filter(r => r.bookingId === s.booking.id);
  expect(pending.map(r => r.amount)).toEqual([old.expectedAmount]);
});

test('P2-01 lost QR response then explicit cancellation permits one replacement on the same tab', async ({ page, request }) => {
  const s = await stay(request);
  await openDesk(page, s.url);
  const button = (name: string) => page.getByRole('button', { name, exact: true });
  await button('Đối soát & trả phòng').click();
  const calls: { id: string; key: string }[] = [];
  await page.route('**/backend_proxy/api/payments/create', async route => {
    const response = await route.fetch();
    if (response.ok()) {
      const qr = await qaData<Qr>(response);
      calls.push({ id: qr.transactionId, key: route.request().headers()['idempotency-key'] });
      if (calls.length === 1) return route.abort('failed');
    }
    return route.fulfill({ response });
  });
  await button('Tạo QR').click();
  await expect(page.getByRole('dialog').getByRole('alert')).toBeVisible();
  expect(calls).toHaveLength(1);
  expect((await s.post(result + calls[0].id + '/abandon', {})).status()).toBe(204);
  await page.reload();
  await button('Đối soát & trả phòng').click();
  await button('Tạo QR').click();
  await page.waitForURL(/payment-result/);
  expect(calls).toHaveLength(2);
  expect(calls[1].id).not.toBe(calls[0].id);
  expect(calls[1].key).not.toBe(calls[0].key);
  expect(page.url()).toContain(calls[1].id);
  expect(await s.read<Qr>(result + calls[1].id)).toMatchObject({ status: 'PENDING' });
  expect((await s.post(result + calls[1].id + '/abandon', {})).status()).toBe(204);
  await s.cash();
  await s.close();
});
