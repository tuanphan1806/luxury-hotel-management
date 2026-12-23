import { randomUUID } from 'node:crypto';
import { expect, test } from '@playwright/test';
import { qaData } from '../qa/room-folio-stay';
import { cashier, desk, openDesk, stay, type Invoice } from './settlement';

test('P1-01 concurrent desks, account switch and equal balance with different receipts', async ({ request }) => {
  const s = await stay(request);
  const a = await cashier(request, s);
  const b = await cashier(request, s);
  const before = await s.balance();
  const command = s.tender(before);
  const path = '/api/payments/cash';
  for (const expectedAmount of [undefined, 0, before.outstandingAmount + 0.5, String(before.outstandingAmount)]) {
    expect((await a.post(path, { ...command, expectedAmount })).status()).toBe(400);
  }
  for (const [header, value] of [['X-Desk-Operator', 'ADMIN:0'], ['X-Cashier-Shift', String(b.close.shiftId)]]) {
    const changed = await request.post(process.env.E2E_QA_API + path, {
      data: command, headers: { Authorization: 'Bearer ' + a.token, 'Idempotency-Key': randomUUID(), [header]: value },
    });
    expect(changed.status()).toBe(409);
  }
  expect((await s.balance()).acceptedAmount).toBe(0);
  const key = randomUUID();
  const responses = await Promise.all([a.post(path, command, key), b.post(path, command, key)]);
  expect(responses.map(res => res.status()).sort()).toEqual([200, 400]);
  const winner = responses[0].ok() ? a : b;
  const other = responses[0].ok() ? b : a;
  const first = await responses.find(res => res.ok())!.json();
  await s.fee(before.outstandingAmount);
  const latest = await s.balance();
  expect(latest.outstandingAmount).toBe(command.expectedAmount);
  expect(latest.paymentRevision).not.toBe(command.paymentRevision);
  const replay = await winner.post(path, command, key);
  expect(await replay.json()).toMatchObject({ transactionId: first.transactionId, replayed: true });
  expect((await other.post(path, command, key)).status()).toBe(400);
  expect((await winner.post(path, command)).status()).toBe(400);
  // A caller that strips the stale revision must not be able to debit the same amount twice.
  for (const paymentRevision of [undefined, null, '']) {
    expect((await winner.post(path, { ...command, paymentRevision })).status()).toBe(400);
  }
  expect(await s.balance()).toMatchObject({ outstandingAmount: command.expectedAmount, paymentRevision: latest.paymentRevision });
  await s.cash();
  expect(await s.close()).toMatchObject({ grossPaidAmount: 2 * command.expectedAmount });
  for (const operator of [a, b]) {
    await operator.close();
    expect(await s.read('/api/accounting/cashier-shifts/' + operator.close.shiftId))
      .toMatchObject({ expectedCashAmount: operator === winner ? command.expectedAmount : 0 });
  }
});

test('P1-01 old tab reloads the quote and reconciles a lost cash response without charging twice', async ({ page, request }, info) => {
  const s = await stay(request);
  const operator = await cashier(request, s);
  const amount = (await s.balance()).outstandingAmount;
  await openDesk(page, s.url, operator.user);
  await page.getByRole('button', { name: 'Đối soát & trả phòng', exact: true }).click();
  const cash = page.getByRole('button', { name: 'Thu tiền mặt', exact: true });
  await expect(cash).toBeEnabled();
  const second = await page.context().newPage();
  await s.fee(25000);
  await second.goto(s.url);
  await second.getByRole('button', { name: 'Đối soát & trả phòng', exact: true }).click();
  await expect(second.getByText(/Còn thiếu tiền/).last()).toContainText((amount + 25000).toLocaleString('vi-VN'));
  await page.bringToFront();
  await expect(page.getByText(/Còn thiếu tiền/).last()).toContainText(amount.toLocaleString('vi-VN'));
  const stale = page.waitForResponse(r => r.url().endsWith('/api/payments/cash') && r.status() !== 401);
  await cash.click();
  await page.getByRole('button', { name: /^Xác nhận đã thu / }).click();
  const res = await stale;
  expect(res.request().postDataJSON().expectedAmount).toBe(amount);
  expect(res.status()).toBe(400);
  const changed = page.getByRole('dialog').getByRole('alert').filter({ hasText: 'Số cần thu đã thay đổi' });
  await expect(changed).toBeVisible();
  await expect(changed).toBeInViewport({ ratio: 1 });
  expect(await changed.evaluate(el => {
    const rect = el.getBoundingClientRect();
    return el.contains(document.elementFromPoint(rect.x + rect.width / 2, rect.y + rect.height / 2));
  })).toBe(true);
  await expect(page.getByText(/Còn thiếu tiền/).last()).toContainText((amount + 25000).toLocaleString('vi-VN'));
  await page.screenshot({ path: info.outputPath('stale.png') });
  expect((await s.balance()).acceptedAmount).toBe(0);
  let accepted = 0;
  await page.route('**/backend_proxy/api/payments/cash', async route => {
    const response = await route.fetch();
    if (response.ok()) accepted += (await response.json()).acceptedAmount;
    await route.abort('connectionreset');
  });
  await cash.click();
  await page.getByRole('button', { name: /^Xác nhận đã thu / }).click();
  await expect(page.getByRole('button', { name: 'Hoàn tất trả phòng' })).toBeVisible();
  await expect(page.getByRole('dialog').getByRole('alert')).toContainText('Hãy đối chiếu trước khi thu tiếp');
  expect(accepted).toBe(amount + 25000);
  await page.reload();
  await page.getByRole('button', { name: 'Đối soát & trả phòng', exact: true }).click();
  await expect(page.getByRole('button', { name: 'Hoàn tất trả phòng' })).toBeVisible();
  await cash.click();
  await expect(page.getByLabel('Số tiền muốn thu')).toHaveValue('');
  await expect(page.getByRole('button', { name: 'Xác nhận đã thu' })).toBeDisabled();
  await page.getByRole('button', { name: 'Hủy', exact: true }).click();
  expect((await s.balance()).acceptedAmount).toBe(accepted);
  expect(await s.close()).toMatchObject({ grossPaidAmount: accepted });
  const renewed = await desk(request, operator.user.username, operator.user.password);
  await operator.close(renewed.token);
});

test('P1-01 admin can still collect outside a cashier shift', async ({ request, page }) => {
  const s = await stay(request);
  const before = await s.balance();
  await openDesk(page, s.url, { username: 'admin', password: '123456' });
  await page.getByRole('button', { name: 'Đối soát & trả phòng', exact: true }).click();
  await page.getByRole('button', { name: 'Thu tiền mặt', exact: true }).click();
  await page.getByRole('button', { name: /^Xác nhận đã thu / }).click();
  await expect(page.getByRole('button', { name: 'Hoàn tất trả phòng' })).toBeVisible();
  const admin = await desk(request);
  await qaData(await admin.patch(s.checkout, {}));
  expect(await admin.read<Invoice>('/api/reservations/' + s.booking.id + '/invoice'))
    .toMatchObject({ grossPaidAmount: before.outstandingAmount, completedRefundAmount: 0, balanceAmount: 0 });
});

test('P1-01 staff without a shift must check in before taking cash', async ({ page, request }) => {
  const s = await stay(request);
  await openDesk(page, s.url);
  await page.getByRole('button', { name: 'Đối soát & trả phòng', exact: true }).click();
  await page.getByRole('button', { name: 'Thu tiền mặt', exact: true }).click();
  await expect(page.getByText('Bạn chưa vào ca làm việc', { exact: true })).toBeVisible();
  await expect(page.getByRole('link', { name: 'Check-in ca làm việc', exact: true }))
    .toHaveAttribute('href', '/dashboard/work-schedules');
  await expect(page.getByRole('button', { name: 'Đã mở ca · thử lại', exact: true })).toBeVisible();
  await expect(page.getByRole('dialog').getByRole('button', { name: /^(Thu tiền mặt|Thanh toán QR|Tạo QR)$/ })).toHaveCount(0);
  expect((await s.balance()).acceptedAmount).toBe(0);
  const staff = await desk(request, 'staff1');
  const blocked = await staff.post('/api/payments/cash', s.tender(await s.balance()));
  expect(blocked.status()).toBe(409);
  expect((await blocked.json()).message).toMatch(/ca thu ngân/);
  expect((await s.balance()).acceptedAmount).toBe(0);
  await s.cash();
  await s.close();
});
