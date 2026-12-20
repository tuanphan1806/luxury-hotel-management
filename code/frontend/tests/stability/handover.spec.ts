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
  const fundingReference = randomUUID();
  await qaData(await s.post('/api/accounting/cashier-shifts/' + b.close.shiftId + '/cash-in', {
    amount: 35000, reason: 'QA safe funding', fundingReference, externalHandoverConfirmed: true,
  }));
  expect(a.screen).not.toBe(b.screen);
  const results = await Promise.all([a, b].map(op => op.tryBegin(s.refund)));
  expect(results.map(r => r.status()).sort()).toEqual([200, 409]);
  const mine = results[0].ok() ? a : b;
  const claim = await qaData<Refund>(results.find(r => r.ok())!);
  expect(claim).toMatchObject({ cashClaimedBy: mine.user.username, canCompleteCash: true });
  const release = { ...await s.claimBody(claim), reason: 'Đã kiểm quỹ QA và xác minh chưa giao tiền', confirmedUnpaid: true };
  expect((await mine.post(path + '/release-cash', { ...release, screen: mine.screen, expectedDrawer: mine.close.shiftId })).status()).toBe(403);
  for (const invalid of [{ ...release, reason: ' ' }, { ...release, confirmedUnpaid: false }]) {
    expect((await s.post(path + '/release-cash', invalid)).status()).toBe(409);
  }
  const other = mine === a ? b : a;
  const [transfer, denied] = await Promise.all([s.post(path + '/release-cash', release), other.tryBegin(claim)]);
  expect(denied.status()).toBe(409);
  const next = await qaData<Refund>(transfer);
  expect(next).toMatchObject({ cashClaimedBy: 'admin', cashSource: 'OFF_SHIFT', mayHandOver: false });
  expect(next.actualRefundAmount).toBeFalsy();
  expect((await s.post(path + '/release-cash', release)).status()).toBe(409);
  expect((await mine.tryBegin(claim)).status()).toBe(409);
  expect((await other.tryBegin(next)).status()).toBe(409);
  expect((await mine.complete(claim)).status()).toBe(409);
  expect((await b.complete(next)).status()).toBe(409);
  const changed = await request.patch(process.env.E2E_QA_API + '/api/payments/refund/' + next.refundId + '/cash-complete', {
    data: { confirmed: true, version: next.refundVersion, screen: s.screen },
    headers: { Authorization: 'Bearer ' + s.token, 'Idempotency-Key': randomUUID(), 'X-Desk-Operator': 'ADMIN:0' },
  });
  expect(changed.status()).toBe(409);
  expect((await s.balance()).reservedRefundAmount).toBe(35000);
  const authorized = await s.awaitPermit(next);
  const attempts = await Promise.all([s.complete(authorized), s.complete(authorized)]);
  for (const result of attempts) expect(await qaData<Refund>(result)).toMatchObject({ status: 'SUCCEEDED', amount: 35000 });
  expect((await s.post(path + '/release-cash', release)).status()).toBe(409);
  expect((await s.close()).completedRefundAmount).toBe(35000);
  for (const op of [a, b]) {
    await op.close();
    expect(await s.read('/api/accounting/cashier-shifts/' + op.close.shiftId))
      .toMatchObject({ expectedCashAmount: op === a ? s.paid : 35000, cashRefundAmount: 0 });
  }
  checkHandoverLedger(s.booking.id, s.refund.refundId, a.close.shiftId, s.paid, 35000, true);
});

test('P1-03 a lost payout response allows receipt recovery without another cash handover', async ({ page, request }, info) => {
  const booking = await stay(request);
  const a = await cashier(request, booking);
  const s = await prepareRefund(booking, 45000, a.post);
  await openDesk(page, s.url, a.user);
  const row = page.locator('[data-refund-id="' + s.refund.refundId + '"]').first();
  await row.getByRole('button', { name: 'Hoàn tiền mặt', exact: true }).click();
  const dialog = page.getByTestId('dashboard-confirm-modal');
  const confirm = dialog.getByRole('button', { name: 'Xác nhận đã giao tiền', exact: true });
  await expect(confirm).toBeEnabled();
  await expect(dialog).toContainText('45.000');
  const pending = (await s.read<Refund[]>('/api/payments/refunds/pending')).find(r => r.refundId === s.refund.refundId);
  expect(pending).toMatchObject({ cashClaimedBy: a.user.username, canCompleteCash: false });
  await page.reload();
  await row.getByRole('button', { name: 'Tiếp tục xử lý' }).click();
  await expect(dialog).not.toContainText('Được phép giao tiền');
  await expect(confirm).toHaveCount(0);
  await dialog.getByLabel('Căn cứ đã dừng').fill('QA quầy và khách đã đối chiếu chưa chi, thẻ cũ đã đóng');
  await dialog.getByLabel(/Đã dừng ở nơi cũ/).check();
  await dialog.getByRole('button', { name: 'Tiếp tục tại đây' }).click();
  await expect(dialog).toContainText('Được phép giao tiền', {timeout: 6500});
  await expect(confirm).toBeEnabled();
  await page.setViewportSize({ width: 390, height: 850 });
  const keys: string[] = [];
  await page.route('**/backend_proxy/api/payments/refund/*/cash-complete', async route => {
    const response = await route.fetch();
    expect(response.status()).toBe(200);
    keys.push(route.request().headers()['idempotency-key']);
    await route.abort('connectionreset');
  });
  await confirm.click();
  await expect.poll(() => keys.length).toBe(1);
  expect(keys[0]).toBeTruthy();
  await expect(dialog).not.toContainText('Được phép giao tiền');
  const posted = await s.cashStatus(s.refund);
  expect(posted).toMatchObject({ status: 'SUCCEEDED', actualRefundAmount: 45000, cashDrawer: a.close.shiftId });
  expect((await s.balance()).reservedRefundAmount).toBe(0);
  // The open dialog polls the authoritative status. A manual inspection
  // button can disappear between locating it and clicking it after commit.
  await expect(dialog).toContainText('Đã hoàn tất. Không giao lại.');
  await expect(confirm).toHaveCount(0);
  await page.screenshot({ path: info.outputPath('payout-recovery.png') });
  expect(keys).toHaveLength(1);
  await dialog.getByRole('button', { name: 'Đóng', exact: true }).click();
  await expect(dialog).toHaveCount(0);
  expect(await s.close()).toMatchObject({ grossPaidAmount: s.paid, completedRefundAmount: 45000 });
  const renewed = await desk(request, a.user.username, a.user.password);
  await a.close(renewed.token);
  expect(await s.read('/api/accounting/cashier-shifts/' + a.close.shiftId))
    .toMatchObject({ expectedCashAmount: s.paid - 45000, cashRefundAmount: 45000 });
  checkHandoverLedger(s.booking.id, s.refund.refundId, a.close.shiftId, s.paid, 45000, false);
});

test('P1-03 admin sees the current cashier, verifies non-payment and takes over directly without a queue', async ({ page, request }, info) => {
  const booking = await stay(request);
  const a = await cashier(request, booking);
  const s = await prepareRefund(booking, 25000, a.post);
  const old = await a.begin(s.refund);
  await openDesk(page, s.url, { username: 'admin', password: '123456' });
  const row = page.locator('[data-refund-id="' + old.refundId + '"]').first();
  await row.getByRole('button', { name: 'Xem khoản hoàn' }).click();
  const dialog = page.getByTestId('dashboard-confirm-modal');
  await expect(dialog).toContainText(a.user.username);
  await expect(dialog).toContainText('Không giao tiền');
  const take = dialog.getByRole('button', { name: 'Tiếp nhận và hoàn tiền' });
  await expect(take).toBeDisabled();
  await dialog.getByLabel('Căn cứ đã dừng').fill('Đã kiểm quỹ và đối chiếu khách chưa nhận tiền QA');
  await expect(take).toBeDisabled();
  await dialog.getByLabel(/Đã dừng ở nơi cũ/).check();
  await dialog.screenshot({ path: info.outputPath('handover.png') });
  const transfer = page.waitForResponse(r => r.url().endsWith('/release-cash'));
  await take.click();
  expect((await transfer).status()).toBe(200);
  const fresh = await a.cashStatus(old);
  expect(fresh.refundVersion).toBeGreaterThan(old.refundVersion);
  expect(fresh).toMatchObject({cashClaimedBy: 'admin', mine: false, cashSource: 'OFF_SHIFT', mayHandOver: false});
  expect(fresh.actualRefundAmount).toBeFalsy();
  expect((await a.tryBegin(fresh)).status()).toBe(409);
  expect((await a.complete(old)).status()).toBe(409);
  await expect(dialog).toContainText('Được phép giao tiền', {timeout: 6500});
  const receipt = page.waitForResponse(r => r.url().endsWith('/cash-complete'));
  await dialog.getByRole('button', {name: 'Xác nhận đã giao tiền'}).click();
  expect((await receipt).status()).toBe(200);
  expect(await a.cashStatus(old)).toMatchObject({status: 'SUCCEEDED', actualRefundAmount: 25000});
  await a.close();
  // The UI login replaced the setup session. Finish the stay only after the
  // current operator has read back the single completed payment.
  const admin = await desk(request);
  expect(await admin.cashStatus(old)).toMatchObject({ status: 'SUCCEEDED', actualRefundAmount: 25000 });
  await qaData(await admin.patch(s.checkout, {}));
  expect(await admin.read('/api/reservations/' + s.booking.id + '/invoice'))
    .toMatchObject({ grossPaidAmount: s.paid, completedRefundAmount: 25000, balanceAmount: 0, netPaidAmount: s.paid - 25000 });
  checkHandoverLedger(s.booking.id, s.refund.refundId, a.close.shiftId, s.paid, 25000, true);
});
