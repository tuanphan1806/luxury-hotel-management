import { randomUUID } from 'node:crypto';
import { expect, test } from '@playwright/test';
import { checkHandoverLedger } from './cash-ledger';
import { qaData } from '../qa/room-folio-stay';
import { cashier, desk, openDesk, prepareRefund, stay, type Refund } from './settlement';

test('P1-03 only one cashier can claim, release requires verified non-payment, old confirmations expire', async ({ request }) => {
  const booking = await stay(request);
  const a = await cashier(request, booking);
  const b = await cashier(request, booking);
  const s = await prepareRefund(booking, 35000, a.post);
  const path = '/api/reservation-operations/refunds/' + s.refund.refundId;
  expect((await a.complete(s.refund)).status()).toBe(400);
  const results = await Promise.all([a, b].map(op => op.post(path + '/begin-cash', { version: s.refund.refundVersion })));
  expect(results.map(r => r.status()).sort()).toEqual([200, 409]);
  const mine = results[0].ok() ? a : b;
  const claim = await qaData<Refund>(results.find(r => r.ok())!);
  expect(claim).toMatchObject({ cashClaimedBy: mine.user.username, canCompleteCash: true });
  const release = { version: claim.refundVersion, reason: 'Đã kiểm quỹ QA và xác minh chưa giao tiền', confirmedUnpaid: true };
  expect((await mine.post(path + '/release-cash', release)).status()).toBe(403);
  for (const invalid of [{ ...release, reason: ' ' }, { ...release, confirmedUnpaid: false }]) {
    expect((await s.post(path + '/release-cash', invalid)).status()).toBe(400);
  }
  const queued = await qaData<Refund>(await s.post(path + '/release-cash', release));
  expect((await s.post(path + '/release-cash', release)).status()).toBe(409);
  expect((await mine.post(path + '/begin-cash', { version: claim.refundVersion })).status()).toBe(409);
  const next = await a.begin(queued);
  expect((await mine.complete(claim)).status()).toBe(409);
  expect((await b.complete(next)).status()).toBe(409);
  const changed = await request.patch(process.env.E2E_QA_API + '/api/payments/refund/' + next.refundId + '/cash-complete', {
    data: { confirmed: true, version: next.refundVersion },
    headers: { Authorization: 'Bearer ' + a.token, 'Idempotency-Key': randomUUID(), 'X-Desk-Operator': 'ADMIN:0' },
  });
  expect(changed.status()).toBe(409);
  expect((await s.balance()).reservedRefundAmount).toBe(35000);
  const attempts = await Promise.all([a.complete(next), a.complete(next)]);
  for (const result of attempts) expect(await qaData<Refund>(result)).toMatchObject({ status: 'SUCCEEDED', amount: 35000 });
  expect((await s.post(path + '/release-cash', release)).status()).toBe(409);
  expect((await s.close()).completedRefundAmount).toBe(35000);
  for (const op of [a, b]) {
    await op.close();
    expect(await s.read('/api/accounting/cashier-shifts/' + op.close.shiftId))
      .toMatchObject({ expectedCashAmount: op === a ? s.paid - 35000 : 0, cashRefundAmount: op === a ? 35000 : 0 });
  }
  checkHandoverLedger(s.booking.id, s.refund.refundId, a.close.shiftId, s.paid, 35000, true);
});

test('P1-03 a lost payout response allows receipt recovery without another cash handover', async ({ page, request }, info) => {
  const booking = await stay(request);
  const a = await cashier(request, booking);
  const s = await prepareRefund(booking, 45000, a.post);
  await openDesk(page, s.url, a.user);
  const row = page.locator('article').filter({ hasText: s.booking.reservationCode });
  await row.getByRole('button', { name: 'Nhận xử lý hoàn tiền' }).click();
  const dialog = page.getByRole('dialog');
  const confirm = dialog.getByRole('button', { name: 'Xác nhận đã giao tiền mặt', exact: true });
  await expect(confirm).toBeEnabled();
  await expect(dialog).toContainText('45.000');
  const pending = (await s.read<Refund[]>('/api/payments/refunds/pending')).find(r => r.refundId === s.refund.refundId);
  expect(pending).toMatchObject({ cashClaimedBy: a.user.username, canCompleteCash: false });
  await page.reload();
  await row.getByRole('button', { name: 'Tiếp tục xử lý' }).click();
  await expect(confirm).toBeEnabled();
  await page.setViewportSize({ width: 390, height: 850 });
  let key: string | undefined;
  await page.route('**/backend_proxy/api/payments/refund/*/cash-complete', async route => {
    key = route.request().headers()['idempotency-key'];
    const response = await route.fetch();
    expect(response.status()).toBe(200);
    await route.abort('connectionreset');
  }, { times: 1 });
  await confirm.click();
  await expect(dialog.getByRole('alert')).toContainText('Không giao tiền lần nữa');
  expect(key).toBeTruthy();
  expect((await s.balance()).reservedRefundAmount).toBe(0);
  await page.screenshot({ path: info.outputPath('payout-recovery.png') });
  const replay = page.waitForResponse(r => r.url().endsWith('/cash-complete'));
  await confirm.click();
  const receipt = await replay;
  expect(receipt.status()).toBe(200);
  expect(receipt.request().headers()['idempotency-key']).toBe(key);
  await expect(dialog).toHaveCount(0);
  expect(await s.close()).toMatchObject({ grossPaidAmount: s.paid, completedRefundAmount: 45000 });
  const renewed = await desk(request, a.user.username, a.user.password);
  await a.close(renewed.token);
  expect(await s.read('/api/accounting/cashier-shifts/' + a.close.shiftId))
    .toMatchObject({ expectedCashAmount: s.paid - 45000, cashRefundAmount: 45000 });
  checkHandoverLedger(s.booking.id, s.refund.refundId, a.close.shiftId, s.paid, 45000, false);
});

test('P1-03 admin sees the current cashier, verifies non-payment and returns a claim to the queue', async ({ page, request }, info) => {
  const booking = await stay(request);
  const a = await cashier(request, booking);
  const s = await prepareRefund(booking, 25000, a.post);
  const old = await a.begin(s.refund);
  await openDesk(page, s.url, { username: 'admin', password: '123456' });
  const row = page.getByRole('article').filter({ hasText: s.booking.reservationCode })
    .filter({ has: page.getByRole('button', { name: /^(Đã có người xử lý|Nhận xử lý hoàn tiền)$/ }) });
  await expect(row.getByRole('button', { name: 'Đã có người xử lý' })).toBeDisabled();
  await expect(row).toContainText(a.user.username);
  await row.getByText('Bàn giao khoản hoàn', { exact: true }).click();
  await expect(row).toContainText('Nếu chưa rõ khách đã nhận tiền hay chưa, hãy dừng tại đây');
  const queue = row.getByRole('button', { name: 'Đưa về hàng chờ hoàn tiền' });
  await queue.click();
  await expect(row.locator('textarea:invalid')).toHaveCount(1);
  await row.getByLabel('Căn cứ bàn giao').fill('Đã kiểm quỹ và đối chiếu khách chưa nhận tiền QA');
  await row.getByRole('checkbox').check();
  await row.screenshot({ path: info.outputPath('handover.png') });
  await queue.click();
  await expect(row.getByRole('button', { name: 'Nhận xử lý hoàn tiền' })).toBeEnabled();
  const fresh = (await a.read<Refund[]>('/api/payments/refunds/pending')).find(r => r.refundId === old.refundId)!;
  expect(fresh.refundVersion).toBeGreaterThan(old.refundVersion);
  const newer = await a.begin(fresh);
  expect((await a.complete(old)).status()).toBe(409);
  expect(await qaData<Refund>(await a.complete(newer))).toMatchObject({ status: 'SUCCEEDED', amount: 25000 });
  await a.close();
  const admin = await desk(request);
  await qaData(await admin.patch(s.checkout, {}));
  expect(await admin.read('/api/reservations/' + s.booking.id + '/invoice'))
    .toMatchObject({ grossPaidAmount: s.paid, completedRefundAmount: 25000, balanceAmount: 0, netPaidAmount: s.paid - 25000 });
  checkHandoverLedger(s.booking.id, s.refund.refundId, a.close.shiftId, s.paid, 25000, true);
});
