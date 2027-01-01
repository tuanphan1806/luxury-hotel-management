import { feeQuote } from "../qa/fee-quote";
import { randomUUID } from 'node:crypto';
import { expect, test, type APIRequestContext, type Page } from '@playwright/test';
import { qaData, walkInBody, type QaStay } from '../qa/room-folio-stay';
import { settleThroughSignedWebhook } from '../qa/sepay-fixture';
import { cashier, desk, openDesk, type Balance, type Invoice, type Payment, type Refund } from './settlement';
import { isolateQrImage } from '../qa/qr-image';

test.beforeEach(async ({ page }) => isolateQrImage(page));

type Quote = Balance & { reservationVersion: number; deltaAmount: number; status: string };
type Qr = Payment & { transferContent: string; transactionReference: string; qrCodeUrl: string };
const cash = '/api/payments/cash';
const qr = '/api/payments/create';

async function checkIn(request: APIRequestContext, price = 900000, session?: Awaited<ReturnType<typeof desk>>) {
  const admin = session ?? await desk(request);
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
  const fee = async (additionalFee: number) => admin.patch(checkout + '/additional-fee', { ...await feeQuote(admin.read, checkout),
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

test('whole-stay confirmation belongs to one stay and survives a lost response', async ({ request }) => {
  const session = await desk(request);
  const first = await checkIn(request, 900000, session);
  const other = await checkIn(request, 900000, session);
  const quote = await first.balance();
  const otherQuote = await other.balance();
  expect(otherQuote.reservationVersion).toBe(quote.reservationVersion);
  expect(otherQuote.requiredAmount).toBe(quote.requiredAmount);
  for (const method of [cash, qr]) {
    const stale = { ...first.command(quote, 450000, method), bookingId: other.reservation.id };
    expect((await other.post(method, stale)).status()).toBe(400);
    await activeStay(other, 0, 900000);
    expect(await other.balance()).toMatchObject({ paymentPending: false, status: 'MISMATCH' });
  }
  expect(otherQuote.paymentRevision).not.toBe(quote.paymentRevision);
  const data = first.command(quote, 450000);
  const key = randomUUID();
  await first.post(cash, data, key); // Caller loses the response after commit.
  await activeStay(first, 450000, 450000);
  expect((await first.balance()).paymentRevision).not.toBe(quote.paymentRevision);
  const original = await qaData<Payment>(await first.post(cash, data, key));
  expect(original.acceptedAmount).toBe(450000);
  await first.fee(50000);
  expect(await qaData(await first.post(cash, data, key))).toMatchObject({
    transactionId: original.transactionId, acceptedAmount: 450000,
  });
  expect((await first.post(cash, { ...data, expectedAmount: 1 }, key)).status()).toBe(409);
  expect((await first.post(cash, data)).status()).toBe(400);
  await activeStay(first, 450000, 500000);
  await activeStay(other, 0, 900000);
});

test('whole-stay confirmation rechecks the proposed refund after a fee change', async ({ request }) => {
  const s = await checkIn(request);
  await qaData(await s.post(cash, s.command(await s.balance(), 1000000)));
  const quote = await s.balance();
  await s.fee(50000);
  const body = { refundChannel: 'CASH_AT_COUNTER', paymentRevision: quote.paymentRevision };
  expect((await s.patch(s.checkout + '/refund', { ...body, expectedRefundAmount: 100000 })).status()).toBe(409);
  await activeStay(s, 1000000, -50000);
  const current = await s.balance();
  await qaData(await s.patch(s.checkout + '/refund', { ...body, expectedRefundAmount: 50000,
    paymentRevision: current.paymentRevision, reservationVersion: current.reservationVersion }));
  expect(await s.balance()).toMatchObject({ refundPending: true, reservedRefundAmount: 50000 });
});

test('whole-stay confirmation rechecks a cash handover when charges change', async ({ request, page }) => {
  const s = await checkIn(request);
  await qaData(await s.post(cash, s.command(await s.balance(), 1000000)));
  await qaData(await s.patch(s.checkout + '/refund', { refundChannel: 'CASH_AT_COUNTER' }));
  const pending = (await s.read<Refund[]>('/api/payments/refunds/pending'))
    .filter(row => row.bookingId === s.reservation.id);
  expect(pending).toHaveLength(1);
  const refund = pending[0];
  await s.fee(50000);
  expect((await s.tryBegin(refund)).status()).toBe(409);
  await openDesk(page, s.url);
  await deskButton(page, 'Đối soát & trả phòng').click();
  await deskButton(page, 'Hủy đề nghị chưa chi và tính lại').click();
  const modal = page.getByTestId('checkout-modal');
  await expect(modal.getByText('Khi trả phòng · Cần hoàn lại: 50.000 ₫', { exact: true })).toBeVisible();
  await expect(deskButton(page, 'Hủy đề nghị chưa chi và tính lại')).toHaveCount(0);
  await activeStay(s, 1000000, -50000);
  await qaData(await s.patch(s.checkout + '/refund', { refundChannel: 'CASH_AT_COUNTER' }));
  const [next] = (await s.read<Refund[]>('/api/payments/refunds/pending'))
    .filter(row => row.bookingId === s.reservation.id);
  expect(next.refundId).not.toBe(refund.refundId);
  expect(next.amount).toBe(50000);
  const claimed = await s.begin(next);
  await s.fee(100000);
  expect((await s.tryBegin(claimed)).status()).toBe(409);
  expect(await s.balance()).toMatchObject({ reservedRefundAmount: 50000, checkoutPayoutNeedsReview: true });
});

test('only an exact, timely receipt matches a whole-stay QR, even at one dong variance', async ({ request }) => {
  for (const [index, received] of [900000, 999999, 1000000, 1000001].entries()) {
    const s = await checkIn(request);
    const data = s.command(await s.balance(), 1000000, qr);
    const key = randomUUID();
    const code = await qaData<Qr>(await s.post(qr, data, key));
    expect(new URL(code.qrCodeUrl).searchParams.get('amount')).toBe('1000000');
    expect((await s.balance()).outstandingAmount).toBe(900000);
    await settleThroughSignedWebhook(request, code, 4820 + index, received);
    const acceptedAmount = received < 1000000 ? 0 : 1000000;
    const refundRequiredAmount = received - acceptedAmount;
    const observation = { expectedAmount: 1000000, receivedAmount: received, acceptedAmount,
      refundRequiredAmount, orderMatched: received === 1000000 };
    expect(await s.read('/api/payments/result/' + code.transactionId)).toMatchObject({
      ...observation, status: received === 1000000 ? 'SUCCESS' : 'REFUND_PENDING',
    });
    expect(await qaData(await s.post(qr, data, key))).toMatchObject(observation);
    expect(await s.balance()).toMatchObject({ acceptedAmount, reservedRefundAmount: refundRequiredAmount,
      refundPending: received !== 1000000, qrMismatch: received !== 1000000 });
    const refunds = (await s.read<Refund[]>('/api/payments/refunds/pending'))
      .filter(r => r.bookingId === s.reservation.id);
    expect(refunds.map(r => r.amount)).toEqual(refundRequiredAmount ? [refundRequiredAmount] : []);
    if (refundRequiredAmount) {
      for (const method of [cash, qr]) {
        expect((await s.post(method, s.command(await s.balance(), 1, method))).status()).toBe(400);
      }
    }
  }
});

test('only an exact receipt clears the QR notice, separate from in-stay credit', async ({ request, page }) => {
  const s = await checkIn(request);
  const order = await qaData<Qr>(await s.post(qr, s.command(await s.balance(), 1000000, qr)));
  await settleThroughSignedWebhook(request, order, 4951, 1000001);
  await openDesk(page, s.url);
  await deskButton(page, 'Đối soát & trả phòng').click();
  const modal = page.getByTestId('checkout-modal');
  await expect(modal).toContainText('Chờ đối soát');
  await expect(modal.locator('dl').filter({ hasText: 'Khách đã trả trước dư' })).toContainText('100.000 ₫');
  await expect(modal.getByText(/Đang chờ hoàn tiền ·/)).toContainText('1 ₫');
  await expect(modal).not.toContainText('Cần hoàn lại 100.000');
  await expect(deskButton(page, 'Xử lý hoàn tiền')).toHaveCount(0);
  await expect(deskButton(page, 'Hoàn tất trả phòng')).toHaveCount(0);
  expect(await s.balance()).toMatchObject({ acceptedAmount: 1000000, reservedRefundAmount: 1, deltaAmount: 100000 });
});

test('late credit after cancelling a custom QR cannot settle a new cash order', async ({ request }) => {
  const s = await checkIn(request);
  const b = await s.balance();
  const first = await qaData<Qr>(await s.post(qr, s.command(b, 427531, qr)));
  const active = await s.balance();
  expect(active).toMatchObject({ pendingWholeStayAmount: 427531, acceptedAmount: 0 });
  expect((await s.post(qr, s.command(active, 900000, qr))).status()).toBe(400);
  expect((await s.post(cash, s.command(active, 427531))).status()).toBe(400);
  const abandon = (code: Qr) => s.post('/api/payments/result/' + code.transactionId + '/abandon', {});
  expect((await abandon(first)).status()).toBe(204);
  const next = await qaData<Qr>(await s.post(qr, s.command(await s.balance(), 900000, qr)));
  expect(next.transactionId).not.toBe(first.transactionId);
  expect((await abandon(next)).status()).toBe(204);
  await qaData(await s.post(cash, s.command(await s.balance(), 900000)));
  await settleThroughSignedWebhook(request, first, 4830);
  expect(await s.read('/api/payments/result/' + first.transactionId)).toMatchObject({
    expectedAmount: 427531, receivedAmount: 427531, orderMatched: false, acceptedAmount: 0,
  });
  expect(await s.balance()).toMatchObject({
    qrMismatch: true, acceptedAmount: 900000, reservedRefundAmount: 427531, refundPending: true,
  });
});

test('stale, invalid and competing whole-stay confirmations cannot create unintended credit', async ({ request }) => {
  const s = await checkIn(request);
  const first = await s.balance();
  for (const method of [cash, qr]) {
    const valid = s.command(first, 427531, method);
    for (const expectedAmount of [null, '', 0, -1, 1.01, 10000000000, '100']) {
      const data = s.command(first, typeof expectedAmount === 'number' ? expectedAmount : 1, method);
      expect((await s.post(method, { ...data, expectedAmount })).status()).toBe(400);
    }
    for (const patch of [{ version: -1 }, { balance: 899999 }, { intent: 'ADVANCE' }]) {
      expect((await s.post(method, { ...valid, wholeStay: { ...valid.wholeStay, ...patch } })).status()).toBe(400);
    }
    expect((await s.post(method, { ...valid, paymentRevision: 'old' })).status()).toBe(400);
    const wrong = { ...valid, wholeStay: { ...valid.wholeStay, operator: 'ADMIN:0' } };
    expect([403, 409]).toContain((await s.post(method, wrong)).status());
    if (method === cash) {
      expect((await s.post(cash, { ...valid, wholeStay: { ...valid.wholeStay, shiftId: 999 } })).status()).toBe(409);
    }
  }
  await s.fee(50000);
  for (const method of [cash, qr]) {
    expect((await s.post(method, s.command(first, 427531, method))).status()).toBe(400);
  }
  await s.fee(0);
  expect(await s.balance()).toMatchObject({ acceptedAmount: 0, outstandingAmount: 900000 });
  const cmd = s.command(await s.balance(), 427531);
  const both = await Promise.all([s.post(cash, cmd), s.post(cash, cmd)]);
  expect(both.map(r => r.status()).sort()).toEqual([200, 400]);
  expect(await s.balance()).toMatchObject({ acceptedAmount: 427531, outstandingAmount: 472469 });
});

type Stay = Awaited<ReturnType<typeof checkIn>>;
const vnd = (n: number) => n.toLocaleString('vi-VN') + ' ₫';
const cashName = 'Thu tiền mặt';
const qrName = 'Thanh toán QR';
const deskButton = (page: Page, name: string) => page.getByRole('button', { name, exact: true });

async function openCounter(page: Page, request: APIRequestContext, s: Stay) {
  const op = await cashier(request, s);
  await openDesk(page, s.url, op.user);
  await deskButton(page, 'Đối soát & trả phòng').click();
  await expect(page.getByText('Chọn phương thức để thu tiền hoặc nhận thêm tiền trả trước.')).toBeVisible();
  await expect(page.getByLabel('Số tiền muốn thu')).toHaveCount(0);
  return async (amount: number) => {
    const renewed = await desk(request, op.user.username, op.user.password);
    await op.close(renewed.token);
    expect(await s.read('/api/accounting/cashier-shifts/' + op.close.shiftId)).toMatchObject({ expectedCashAmount: amount });
  };
}

async function reopen(page: Page, s: Pick<Stay, 'url'>) {
  // Reload a settled document. Navigating twice while a refresh token is rotating
  // aborts the first response and tests session interruption instead of persistence.
  if (!page.url().endsWith(s.url)) {
    await page.goto(s.url);
    await expect(deskButton(page, 'Đối soát & trả phòng')).toBeVisible();
  }
  await page.reload();
  await deskButton(page, 'Đối soát & trả phòng').click();
  await expect(page.getByTestId('checkout-modal')).toBeVisible();
}

async function activeStay(s: Pick<Stay, 'read' | 'path' | 'balance'>, paid: number, due: number) {
  expect(await s.read(s.path)).toMatchObject({ status: 'CHECKED_IN' });
  expect(await s.balance()).toMatchObject({ acceptedAmount: paid, outstandingAmount: Math.max(0, due),
    deltaAmount: -due || 0, refundPending: false, reservedRefundAmount: 0 });
}

async function confirm(page: Page, method: string, n: number) {
  const send = page.waitForResponse(r => r.url().endsWith(method) && r.request().method() === 'POST' && r.status() !== 401);
  await deskButton(page, (method === cash ? 'Xác nhận đã thu ' : 'Tạo QR ') + vnd(n)).click();
  const response = await send;
  expect(response.request().postDataJSON().expectedAmount).toBe(n);
  expect(response.status()).toBe(200);
  const receipt = await response.json() as Qr;
  expect(receipt).toMatchObject({ amount: n, expectedAmount: n, status: method === qr ? 'PENDING' : 'SUCCESS' });
  if (method === qr) {
    await page.waitForURL(/#desk-qr=/);
    const image = page.getByRole('img', { name: /Mã QR thanh toán/ });
    await expect(image).toBeAttached();
    const src = new URL((await image.getAttribute('src'))!);
    expect(src.searchParams.get('amount')).toBe(String(n));
    expect(src.searchParams.get('des')).toBe(receipt.transferContent || receipt.transactionReference);
    expect(src.href).toBe(receipt.qrCodeUrl);
    await expect(page.getByText(vnd(n), { exact: true }).filter({ visible: true }).first()).toBeVisible();
  } else {
    expect(receipt.acceptedAmount).toBe(n);
    await expect(page.getByText('Đã ghi nhận thanh toán tiền mặt')).toBeVisible();
  }
  return receipt;
}

for (const width of [1440, 768, 390]) {
  test('@counter preview and cancellation at ' + width, async ({ request, page }, info) => {
    await page.setViewportSize({ width, height: width === 390 ? 780 : 920 });
    const s = await checkIn(request);
    const close = await openCounter(page, request, s);
    const writes: string[] = [];
    page.on('request', r => {
      if (r.method() === 'POST' && [cash, qr].some(url => r.url().endsWith(url))) writes.push(r.url());
    });
    const modal = page.getByTestId('whole-stay-tender');
    for (const name of [cashName, qrName]) {
      const prefix = name === cashName ? 'Xác nhận đã thu' : 'Tạo QR';
      await deskButton(page, name).click();
      const input = page.getByLabel('Số tiền muốn thu');
      await expect(input).toHaveValue('900000');
      await deskButton(page, '50%').click();
      await expect(input).toHaveValue('450000');
      await expect(modal).toContainText('Còn phải thu sau lần này 450.000 ₫');
      await expect(deskButton(page, prefix + ' ' + vnd(450000))).toBeEnabled();
      await deskButton(page, '100%').click();
      await expect(input).toHaveValue('900000');
      await expect(modal).toContainText('Sau lần này, khách đã thanh toán đủ');
      for (const invalid of ['', '0', '-1', '1.5', '2,5', '3e3', '10000000000']) {
        await input.fill(invalid);
        await expect(deskButton(page, prefix)).toBeDisabled();
      }
      await input.fill('1000000');
      await expect(modal).toContainText('Khách sẽ trả trước dư 100.000 ₫. Khoản này được trừ vào chi phí phát sinh và đối soát khi trả phòng.');
      await expect(deskButton(page, prefix + ' ' + vnd(1000000))).toBeInViewport({ ratio: 1 });
      expect(await modal.evaluate(el => el.scrollWidth <= el.clientWidth)).toBe(true);
      await page.screenshot({ path: info.outputPath(name === cashName ? 'cash.png' : 'qr.png') });
      await deskButton(page, 'Hủy').click();
      await deskButton(page, name).click();
      await expect(input).toHaveValue('900000');
      await deskButton(page, 'Đóng').click();
      await expect(modal).toHaveCount(0);
    }
    expect(writes).toEqual([]);
    await activeStay(s, 0, 900000);
    await close(0);
  });
}

for (const method of [cash, qr]) {
  for (const [index, n] of [450000, 427531, 900000, 1000000].entries()) {
    test('@counter exact confirmation ' + method + ' ' + n, async ({ page, request }) => {
      const s = await checkIn(request);
      const close = await openCounter(page, request, s);
      await deskButton(page, method === cash ? cashName : qrName).click();
      const input = page.getByLabel('Số tiền muốn thu');
      await deskButton(page, n < 900000 ? '50%' : '100%').click();
      if (n === 427531 || n === 1000000) await input.fill(String(n));
      await expect(input).toHaveValue(String(n));
      if (n === 427531) await expect(page.getByTestId('whole-stay-tender')).toContainText('Còn phải thu sau lần này 472.469 ₫');
      const receipt = await confirm(page, method, n);
      if (method === qr) {
        await activeStay(s, 0, 900000);
        await settleThroughSignedWebhook(request, receipt, 4900 + index);
        await page.waitForURL(url => url.pathname.endsWith('/dashboard/reservations') && !url.hash.includes('desk-qr='));
      }
      await activeStay(s, n, 900000 - n);
      expect(await s.read('/api/payments/result/' + receipt.transactionId)).toMatchObject({
        expectedAmount: n, receivedAmount: n, acceptedAmount: n, refundRequiredAmount: 0,
        ...(method === qr ? { orderMatched: true } : {}),
      });
      await reopen(page, s);
      const card = page.getByTestId('checkout-modal');
      await expect(card).toContainText(vnd(n));
      await expect(card).toContainText(n === 900000 ? 'Đã thanh toán đủ' : n > 900000 ? 'Khách đã trả trước dư' : 'Còn phải thu');
      await expect(card).toContainText(vnd(Math.abs(900000 - n)));
      await expect(deskButton(page, 'Hoàn tất trả phòng')).toHaveCount(n === 900000 ? 1 : 0);
      if (n >= 900000) {
        await deskButton(page, method === cash ? cashName : qrName).click();
        await expect(input).toHaveValue('');
        await expect(deskButton(page, '50%')).toHaveCount(0);
        await expect(deskButton(page, '100%')).toHaveCount(0);
        await input.fill('200000');
        await expect(page.getByTestId('whole-stay-tender')).toContainText('Khách sẽ trả trước dư ' + vnd(n - 700000));
        await deskButton(page, 'Hủy').click();
      }
      await close(method === cash ? n : 0);
    });
  }
}

test('@counter mixed tenders settle only on explicit checkout', async ({ request, page }) => {
  test.setTimeout(120000);
  const s = await checkIn(request, 800000);
  const close = await openCounter(page, request, s);
  const finish = deskButton(page, 'Hoàn tất trả phòng');
  const check = async (paid: number, due: number) => {
    await reopen(page, s);
    await activeStay(s, paid, due);
    await expect(page.getByTestId('checkout-modal')).toContainText(vnd(due));
    await expect(finish).toHaveCount(due === 0 ? 1 : 0);
  };
  await deskButton(page, cashName).click();
  await deskButton(page, '50%').click();
  await confirm(page, cash, 400000);
  await check(400000, 400000);
  await deskButton(page, qrName).click();
  await page.getByLabel('Số tiền muốn thu').fill('150000');
  const code = await confirm(page, qr, 150000);
  await activeStay(s, 400000, 400000);
  await page.reload();
  await expect(page.getByRole('img', { name: /Mã QR thanh toán/ }))
    .toHaveAttribute('src', code.qrCodeUrl, { timeout: 20000 });
  await settleThroughSignedWebhook(request, code, 5000);
  await page.waitForURL(url => url.pathname.endsWith('/dashboard/reservations') && !url.hash.includes('desk-qr='));
  await check(550000, 250000);
  await deskButton(page, cashName).click();
  await deskButton(page, '100%').click();
  await confirm(page, cash, 250000);
  await check(800000, 0);
  await s.fee(50000);
  await check(800000, 50000);
  await deskButton(page, cashName).click();
  await confirm(page, cash, 50000);
  await check(850000, 0);
  const done = page.waitForResponse(r => r.url().endsWith(s.checkout) && r.request().method() === 'PATCH');
  await finish.click();
  expect((await done).ok()).toBeTruthy();
  expect(await s.read(s.path)).toMatchObject({ status: 'CHECKED_OUT' });
  const invoice = await s.read<Invoice>(s.path + '/invoice');
  expect(invoice).toMatchObject({ grossPaidAmount: 850000, netPaidAmount: 850000, completedRefundAmount: 0,
    totalAmount: 850000, balanceAmount: 0 });
  expect(await s.read(s.path + '/invoice')).toEqual(invoice);
  await close(700000);
});

test('@counter odd balance and updated charge while entering cash or QR', async ({ request, page }) => {
  const s = await checkIn(request, 100001);
  const close = await openCounter(page, request, s);
  for (const [index, method] of [cash, qr].entries()) {
    await deskButton(page, method === cash ? cashName : qrName).click();
    await deskButton(page, '50%').click();
    await expect(page.getByLabel('Số tiền muốn thu')).toHaveValue(String(50001 + index));
    await s.fee(2 + index * 2);
    const rejected = page.waitForResponse(r => r.url().endsWith(method) && r.request().method() === 'POST');
    await page.getByRole('button', { name: /^(Xác nhận đã thu|Tạo QR) / }).click();
    const res = await rejected;
    expect(res.request().postDataJSON().expectedAmount).toBe(50001 + index);
    expect(res.status()).toBe(400);
    await expect(page.getByTestId('checkout-modal').getByRole('alert')).toContainText('Số cần thu đã thay đổi');
    await activeStay(s, 0, 100003 + index * 2);
  }
  await close(0);
});

for (const method of [cash, qr]) {
  for (const [index, extra] of [0, 50000, 100000, 150000, 300000].entries()) {
    test('@credit advance settled against fees ' + extra + ' ' + method, async ({ request, page }) => {
      const s = await checkIn(request);
      const order = s.command(await s.balance(), 1000000, method);
      const payment = await qaData<Qr>(await s.post(method, order));
      if (method === qr) await settleThroughSignedWebhook(request, payment, 5100 + index);
      await activeStay(s, 1000000, -100000);
      await openDesk(page, s.url);
      // Finish the first authenticated dashboard load before exercising reload.
      await expect(deskButton(page, 'Đối soát & trả phòng')).toBeVisible();
      await reopen(page, s);
      const modal = page.getByTestId('checkout-modal');
      await expect(modal).toContainText('Khách đã trả trước dư');
      await expect(modal).toContainText('100.000 ₫');
      const pending = async () => (await s.read<Refund[]>('/api/payments/refunds/pending'))
        .filter(r => r.bookingId === s.reservation.id);
      expect(await pending()).toHaveLength(0);
      if (extra) await s.fee(extra);
      await reopen(page, s);
      const due = extra - 100000;
      await activeStay(s, 1000000, due);
      await expect(deskButton(page, 'Hoàn tất trả phòng')).toHaveCount(due === 0 ? 1 : 0);
      expect(await pending()).toHaveLength(0);
      const balance = await s.balance();
      if (due < 0) {
        await expect(modal.getByText(/Khi trả phòng · Cần hoàn lại/)).toContainText(vnd(-due));
        const refund = { refundChannel: 'CASH_AT_COUNTER', expectedRefundAmount: -due,
          paymentRevision: balance.paymentRevision };
        const key = randomUUID();
        await qaData(await s.patch(s.checkout + '/refund', refund, key));
        await qaData(await s.patch(s.checkout + '/refund', refund, key));
        const rows = await pending();
        expect(rows).toHaveLength(1);
        expect(rows[0]).toMatchObject({ amount: -due, status: 'REQUESTED' });
        // Both receipts matched their orders exactly. This refund uses the accepted
        // advance, never a QR amount above the order or an inferred proxy.
        expect(rows[0]).toMatchObject({ transactionId: payment.transactionId,
          sourceType: 'ACCEPTED_ALLOCATION', verificationRequired: false });
        const claim = await s.begin(rows[0]);
        expect(claim).toMatchObject({ cashSource: 'OFF_SHIFT', mayHandOver: true });
        const payoutKey = randomUUID();
        for (let j = 0; j < 2; j++) {
          expect(await qaData(await s.complete(claim, payoutKey))).toMatchObject({ status: 'SUCCEEDED', amount: -due });
        }
        expect(await pending()).toHaveLength(0);
      } else if (due > 0) {
        await expect(modal).toContainText('Còn phải thu');
        await expect(modal).toContainText(vnd(due));
        await qaData(await s.post(cash, s.command(balance, due)));
      }
      const total = extra + 900000;
      await activeStay(s, total, 0);
      expect((await s.balance()).status).toBe('MATCHED');
      const key = randomUUID();
      await qaData(await s.patch(s.checkout, {}, key));
      await qaData(await s.patch(s.checkout, {}, key));
      expect(await s.read<Invoice>(s.path + '/invoice')).toMatchObject({ grossPaidAmount: Math.max(total, 1000000),
        netPaidAmount: total, totalAmount: total, completedRefundAmount: Math.max(0, -due), balanceAmount: 0 });
    });
  }
}

test('@recovery a lost partial QR response reopens the same amount and transaction after reload', async ({ page, request }) => {
  const s = await checkIn(request);
  await openDesk(page, s.url);
  await deskButton(page, 'Đối soát & trả phòng').click();
  const endpoint = '**/backend_proxy/api/payments/create';
  let issued = '';
  await page.route(endpoint, async route => {
    const first = await qaData<Qr>(await route.fetch());
    issued = first.transactionId;
    await route.abort('connectionreset');
  });
  await deskButton(page, qrName).click();
  await page.getByLabel('Số tiền muốn thu').fill('427531');
  await deskButton(page, 'Tạo QR ' + vnd(427531)).click();
  await expect(page.getByTestId('checkout-modal').getByRole('alert')).toBeVisible();
  await page.unroute(endpoint);
  expect(issued).toBeTruthy();
  await reopen(page, s);
  await expect(deskButton(page, cashName)).toBeDisabled();
  await deskButton(page, qrName).click();
  const input = page.getByLabel('Số tiền muốn thu');
  await expect(input).toHaveValue('427531');
  await expect(input).not.toBeEditable();
  await deskButton(page, 'Mở lại QR ' + vnd(427531)).click();
  await page.waitForURL(/#desk-qr=/);
  expect(new URLSearchParams(new URL(page.url()).hash.slice(1)).get('desk-qr')).toBe(issued);
  const code = await s.read<Qr>('/api/payments/result/' + issued);
  expect(code.expectedAmount).toBe(427531);
  await settleThroughSignedWebhook(request, code, 5200);
  await page.waitForURL(url => url.pathname.endsWith('/dashboard/reservations') && !url.hash.includes('desk-qr='));
  await activeStay(s, 427531, 472469);
});

for (const received of [999999, 1000001]) {
  test('@recovery one dong difference requires reconciliation ' + received, async ({ request, page }) => {
    const s = await checkIn(request);
    await openDesk(page, s.url);
    await deskButton(page, 'Đối soát & trả phòng').click();
    await deskButton(page, qrName).click();
    await page.getByLabel('Số tiền muốn thu').fill('1000000');
    const issued = await confirm(page, qr, 1000000);
    await settleThroughSignedWebhook(request, issued, 5300 + received, received);
    await expect.poll(async () => (await s.read<{ receivedAmount: number }>(
      '/api/payments/result/' + issued.transactionId)).receivedAmount).toBe(received);
    if (new URL(page.url()).hash.includes('desk-qr=')) {
      await page.getByRole('button', { name: 'Quay lại Thanh toán', exact: true }).click();
    }
    await page.waitForURL(url => url.pathname.endsWith('/dashboard/reservations') && !url.hash.includes('desk-qr='));
    await reopen(page, s);
    const card = page.getByTestId('checkout-modal');
    await expect(card).toContainText('Chờ đối soát');
    await expect(card.getByRole('button', { name: /^(Hoàn tất trả phòng|Thanh toán QR|Thu tiền mặt)$/ })).toHaveCount(0);
    await page.goto('/booking/payment-result?transactionId=' + issued.transactionId);
    await expect(page.getByText('CHỜ ĐỐI SOÁT', { exact: true })).toBeVisible();
    await expect(page.getByText(received < 1000000 ? 'Chuyển thiếu 1 ₫' : 'Chuyển dư 1 ₫')).toBeVisible();
    await expect(page.getByText(vnd(received), { exact: true }).first()).toBeVisible();
    await expect(page.getByText('Thanh toán thành công', { exact: true })).toHaveCount(0);
  });
}

test('D01 mixed tenders after deposit include breakfast once and only close on request', async ({ request, page }, info) => {
  test.setTimeout(155000);
  const admin = await desk(request);
  const guest = await desk(request, 'customer1');
  const [room] = await admin.rooms();
  const localTime = (minutes: number) => new Intl.DateTimeFormat('sv-SE', {
    timeZone: 'Asia/Ho_Chi_Minh', year: 'numeric', month: '2-digit', day: '2-digit',
    hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23',
  }).format(Date.now() + minutes * 60000).replace(' ', 'T');
  const dates = { checkIn: localTime(25), checkOut: localTime(145), guestCount: 1 };
  const rooms = [{ roomTypeId: room.roomTypeId, quantity: 1, lineGuestCount: 1 }];
  const quote = await qaData<{ quoteId: string; quoteHash: string }>(
    await guest.post('/api/pricing/quote', { ...dates, rooms }));
  const stay = await qaData<QaStay & { requiredInitialPayment: number; totalAmount: number }>(
    await guest.post('/api/reservations', { ...dates, roomTypes: rooms, paymentPlan: 'DEPOSIT_50',
      quoteId: quote.quoteId, quoteHash: quote.quoteHash }));
  const path = '/api/reservations/' + stay.id;
  const checkout = '/api/reservations/check-out/' + stay.id;
  const deposit = await qaData<Qr>(await guest.post(qr, { bookingId: stay.id, provider: 'SEPAY', purpose: 'DEPOSIT' }));
  const paid = deposit.expectedAmount;
  expect(paid).toBe(stay.requiredInitialPayment);
  expect(paid * 2).toBe(stay.totalAmount);
  await settleThroughSignedWebhook(request, deposit, 6420);
  await qaData(await admin.patch('/api/reservations/confirm/' + stay.id, {}));
  const confirmed = await admin.read<{ rooms: { id: number }[] }>(path);
  expect(confirmed.rooms).toHaveLength(1);
  await qaData(await admin.patch('/api/reservations/check-in/' + stay.id, [{
    reservationRoomId: confirmed.rooms[0].id, roomId: room.id, guests: [walkInBody([room], 'QA Deposit').customer],
  }]));
  const balance = () => admin.read<Quote>(path + '/checkout-reconciliation');
  const fee = 800000 + paid - (await balance()).requiredAmount;
  expect(fee).toBeGreaterThan(0);
  await qaData(await admin.patch(checkout + '/additional-fee', { ...await feeQuote(admin.read, checkout),
    additionalFee: fee, reasonCode: 'QA_EXTRA_FEE', reason: 'Chi phí kiểm thử tiền cọc',
  }));
  const op = await cashier(request, admin);
  const url = '/dashboard/reservations?reservationCode=' + stay.reservationCode;
  const check = async (added: number, left: number) => {
    await reopen(page, { url });
    await activeStay({ read: admin.read, path, balance }, paid + added, left);
    await expect(deskButton(page, 'Hoàn tất trả phòng')).toHaveCount(left === 0 ? 1 : 0);
  };
  await openDesk(page, url, op.user);
  await expect(deskButton(page, 'Đối soát & trả phòng')).toBeVisible();
  await check(0, 800000);
  await deskButton(page, cashName).click();
  await deskButton(page, '50%').click();
  await confirm(page, cash, 400000);
  await check(400000, 400000);
  await deskButton(page, qrName).click();
  await page.getByLabel('Số tiền muốn thu').fill('150000');
  const order = await confirm(page, qr, 150000);
  expect(await balance()).toMatchObject({ acceptedAmount: paid + 400000, outstandingAmount: 400000 });
  await page.reload();
  await expect(page.getByRole('img', { name: /Mã QR thanh toán/ }))
    .toHaveAttribute('src', order.qrCodeUrl, { timeout: 20000 });
  await settleThroughSignedWebhook(request, order, 6421);
  await page.waitForURL(url => url.pathname.endsWith('/dashboard/reservations') && !url.hash.includes('desk-qr='));
  await check(550000, 250000);
  await deskButton(page, cashName).click();
  await deskButton(page, '100%').click();
  await confirm(page, cash, 250000);
  await check(800000, 0);
  const services = await admin.read<{ id: number; code: string }[]>('/api/add-on-services?flow=IN_STAY');
  const serviceId = services.find(item => item.code === 'IN_ROOM_BREAKFAST')!.id;
  const row = await qaData<{ id: number }>(await admin.post(path + '/services', { serviceId, quantity: 1 }));
  for (const status of ['CONFIRMED', 'FULFILLED']) {
    await qaData(await admin.patch(path + '/services/' + row.id + '/status', { status }));
  }
  await check(800000, 50000);
  await page.screenshot({ path: info.outputPath('breakfast.png') });
  await deskButton(page, cashName).click();
  await confirm(page, cash, 50000);
  await check(850000, 0);
  const result = page.waitForResponse(r => r.url().endsWith(checkout) && r.request().method() === 'PATCH');
  await deskButton(page, 'Hoàn tất trả phòng').click();
  expect((await result).status()).toBe(200);
  const invoice = await admin.read<Invoice>(path + '/invoice');
  expect(invoice).toMatchObject({ totalAmount: paid + 850000, grossPaidAmount: paid + 850000,
    completedRefundAmount: 0, netPaidAmount: paid + 850000, balanceAmount: 0 });
  expect(await admin.read(path + '/invoice')).toEqual(invoice);
  const renewed = await desk(request, op.user.username, op.user.password);
  await op.close(renewed.token);
  expect(await admin.read('/api/accounting/cashier-shifts/' + op.close.shiftId)).toMatchObject({ expectedCashAmount: 700000 });
});

for (const method of [cash, qr]) {
  test('X01 one dong on either side of credit and a fee reduction ' + method, async ({ request, page }) => {
    const s = await checkIn(request);
    const receipt = await qaData<Qr>(await s.post(method, s.command(await s.balance(), 1000000, method)));
    if (method === qr) await settleThroughSignedWebhook(request, receipt, 6510);
    await openDesk(page, s.url);
    await expect(deskButton(page, 'Đối soát & trả phòng')).toBeVisible();
    for (const amount of [99999, 100000, 100001, 99999, 100000]) {
      await s.fee(amount);
      await reopen(page, s);
      await activeStay(s, 1000000, amount - 100000);
      await expect(deskButton(page, 'Hoàn tất trả phòng')).toHaveCount(amount === 100000 ? 1 : 0);
    }
    await qaData(await s.patch(s.checkout, {}));
    expect(await s.read(s.path + '/invoice')).toMatchObject({
      grossPaidAmount: 1000000, totalAmount: 1000000, completedRefundAmount: 0, balanceAmount: 0,
    });
  });
}

test('R05 record a prior cash handover after a fee change and reload without paying twice', async ({ request, page }, info) => {
  const s = await checkIn(request);
  const close = await openCounter(page, request, s);
  const pending = async () => (await s.read<Refund[]>('/api/payments/refunds/pending'))
    .filter(row => row.bookingId === s.reservation.id);
  const button = (text: string) => deskButton(page, text);
  await button(cashName).click();
  await page.getByLabel('Số tiền muốn thu').fill('1000000');
  await confirm(page, cash, 1000000);
  await button('Xử lý hoàn tiền').click();
  await page.getByTestId('refund-method-modal').getByText('Tiền mặt tại quầy', { exact: true }).click();
  await button('Xác nhận tạo hoàn tiền').click();
  await expect(page.getByTestId('checkout-modal')).toContainText('Đang chờ hoàn tiền');
  await page.reload();
  const [proposal] = await pending();
  const row = page.locator('[data-refund-id="' + proposal.refundId + '"]').first();
  await row.getByRole('button', { name: 'Hoàn tiền mặt', exact: true }).click();
  const pay = button('Xác nhận đã giao tiền');
  await expect(pay).toBeEnabled();
  const [claim] = await pending();
  expect(claim.amount).toBe(100000);
  const dialog = page.getByTestId('dashboard-confirm-modal');
  await expect(dialog).toContainText('Được phép giao tiền');
  // The simulated receipt is timestamped while this screen still has the permit.
  const delivered = await page.evaluate(() => {
    const local = new Date();
    return new Date(local.getTime() - local.getTimezoneOffset() * 60000).toISOString().slice(0, 19);
  });
  await s.fee(50000);
  await page.reload();
  await row.getByRole('button', { name: 'Tiếp tục xử lý' }).click();
  await expect(dialog).not.toContainText('Được phép giao tiền');
  await expect(button('Bắt đầu giao tiền')).toHaveCount(0);
  await expect(pay).toHaveCount(0);
  expect((await pending()).map(r => r.refundId)).toEqual([claim.refundId]);
  for (const action of ['REPORT', 'RECORD']) {
    await dialog.getByText('Đối soát lần giao trước', {exact:true}).click();
    await expect(dialog).toContainText('Không giao thêm tiền.');
    await dialog.locator('[name=action]').selectOption(action);
    if (action === 'RECORD') await dialog.locator('[name=deliveredAt]').fill(delivered);
    await dialog.locator('[name=evidence]').fill('QA chứng từ giao đủ 100000 trước khi đổi phí');
    await dialog.locator('[name=verified]').check();
    await page.screenshot({ path: info.outputPath('prior-handover-' + action + '.png') });
    const save = page.waitForResponse(r => r.url().endsWith('/review-cash'));
    await button('Ghi kết quả đối soát').click();
    expect((await save).status()).toBe(200);
    await expect(dialog.locator('[name=action]')).toHaveCount(0);
  }
  await expect(pay).toHaveCount(0);
  await activeStay(s, 900000, 50000);
  expect(await pending()).toHaveLength(0);
  await button('Đối soát & trả phòng').click();
  await button(cashName).click();
  await confirm(page, cash, 50000);
  await activeStay(s, 950000, 0);
  const done = page.waitForResponse(r => r.url().endsWith(s.checkout) && r.request().method() === 'PATCH');
  await button('Hoàn tất trả phòng').click();
  expect((await done).ok()).toBe(true);
  expect(await s.read<Invoice>(s.path + '/invoice')).toMatchObject({
    totalAmount: 950000, grossPaidAmount: 1050000, completedRefundAmount: 100000, netPaidAmount: 950000, balanceAmount: 0,
  });
  await close(950000);
});

for (const width of [1440, 768, 390]) {
  test('R06 display the changed refund inside reconciliation at ' + width, async ({ request, page }, info) => {
    await page.setViewportSize({ width, height: width === 390 ? 844 : 900 });
    const s = await checkIn(request);
    const close = await openCounter(page, request, s);
    const button = (name: string) => deskButton(page, name);
    await button(cashName).click();
    await page.getByLabel('Số tiền muốn thu').fill('1000000');
    await confirm(page, cash, 1000000);
    const modal = page.getByTestId('checkout-modal');
    await button('Xử lý hoàn tiền').click();
    await expect(page.getByTestId('refund-method-modal')).toContainText('100.000 ₫');
    await s.fee(50000);
    const response = page.waitForResponse(r => r.url().endsWith(s.checkout + '/refund') && r.request().method() === 'PATCH');
    await button('Xác nhận tạo hoàn tiền').click();
    const rejected = await response;
    expect(rejected.request().postDataJSON().expectedRefundAmount).toBe(100000);
    expect(rejected.status()).toBe(409);
    await expect(page.getByTestId('refund-method-modal')).toHaveCount(0);
    await expect(modal.getByText('Khi trả phòng · Cần hoàn lại: 50.000 ₫', { exact: true })).toBeVisible();
    await activeStay(s, 1000000, -50000);
    await page.screenshot({ path: info.outputPath('review-refund-' + width + '.png') });
    const alert = modal.getByRole('alert').filter({ hasText: 'Số tiền hoàn đã thay đổi' });
    await expect(alert).toContainText('xác nhận số tiền mới');
    await expect(alert).toBeInViewport({ ratio: 1 });
    expect(await alert.evaluate(el => {
      const r = el.getBoundingClientRect();
      return el.scrollWidth <= el.clientWidth && el.contains(document.elementFromPoint(r.x + r.width / 2, r.y + r.height / 2));
    })).toBe(true);
    await button('Xử lý hoàn tiền').click();
    await expect(page.getByTestId('refund-method-modal')).toContainText('50.000 ₫');
    await close(1000000);
  });
}

test('R06 show a withdrawal conflict without cancelling a valid refund', async ({ request, page }, info) => {
  const s = await checkIn(request);
  await qaData(await s.post(cash, s.command(await s.balance(), 1000000)));
  await qaData(await s.patch(s.checkout + '/refund', { refundChannel: 'CASH_AT_COUNTER' }));
  const pending = async () => (await s.read<Refund[]>('/api/payments/refunds/pending'))
    .filter(row => row.bookingId === s.reservation.id);
  const [proposal] = await pending();
  await s.fee(50000);
  await openDesk(page, s.url);
  await deskButton(page, 'Đối soát & trả phòng').click();
  const withdraw = deskButton(page, 'Hủy đề nghị chưa chi và tính lại');
  await expect(withdraw).toBeVisible();
  // Another desk removes the surcharge before this cashier attempts to withdraw the proposal.
  await s.fee(0);
  const rejected = page.waitForResponse(r => r.url().endsWith('/refunds/' + proposal.refundId + '/cancel'));
  await withdraw.click();
  expect((await rejected).status()).toBe(409);
  await expect(withdraw).toHaveCount(0);
  expect((await pending()).map(row => row.refundId)).toEqual([proposal.refundId]);
  expect(await s.balance()).toMatchObject({ refundPending: true, reservedRefundAmount: 100000 });
  await page.screenshot({ path: info.outputPath('withdraw-conflict.png') });
  const alert = page.getByTestId('checkout-modal').getByRole('alert');
  await expect(alert).toContainText('Khoản hoàn đã thay đổi');
  await expect(alert).toBeInViewport({ ratio: 1 });
  const payout = await s.begin((await pending())[0]);
  expect(await qaData(await s.complete(payout))).toMatchObject({ status: 'SUCCEEDED' });
  await activeStay(s, 900000, 0);
});

test('R07 closing reconciliation cannot offer a withdrawn refund, including when the queue refresh fails', async ({ request, page }, info) => {
  test.setTimeout(150000);
  const observed: { mode: string; rows: number; badges: number; missedRefresh: boolean }[] = [];
  for (const mode of ['credit', 'even', 'offline', 'other-counter'] as const) {
    const s = await checkIn(request);
    await qaData(await s.post(cash, s.command(await s.balance(), 1000000)));
    const channel = mode === 'even' ? 'MANUAL_BANK_TRANSFER' : 'CASH_AT_COUNTER';
    await qaData(await s.patch(s.checkout + '/refund', { refundChannel: channel }));
    const pending = async () => (await s.read<Refund[]>('/api/payments/refunds/pending'))
      .filter(row => row.bookingId === s.reservation.id);
    const [proposal] = await pending();
    expect(proposal.amount).toBe(100000);
    const fee = mode === 'credit' ? 50000 : 100000;
    await s.fee(fee);
    if (mode === 'credit') await openDesk(page, s.url);
    else await page.goto(s.url);
    const row = page.locator('section[aria-labelledby="pending-refunds-title"] article').filter({ hasText: s.reservation.reservationCode });
    await expect(row).toHaveCount(1);
    await expect(row).toBeVisible();
    const counter = deskButton(page, 'Đối soát & trả phòng');
    await counter.click();
    const withdraw = deskButton(page, 'Hủy đề nghị chưa chi và tính lại');
    await expect(withdraw).toBeVisible();
    const path = '/api/payments/refunds/' + proposal.refundId + '/cancel';
    if (mode === 'other-counter') {
      await qaData(await s.patch(path, { reason: 'Kiểm tra lại sau đổi phí', recheckCheckout: true }));
    }
    let failed = false;
    const queue = '**/api/payments/refunds/pending';
    if (mode === 'offline') {
      await page.route(queue, route => { failed = true; return route.abort(); }, { times: 1 });
    }
    const cancellation = page.waitForResponse(r => r.url().endsWith(path));
    await withdraw.click();
    const response = await cancellation;
    expect(response.status()).toBe(200);
    const cancellationBody = await response.json();
    expect(cancellationBody.data ?? cancellationBody).toMatchObject({ refundId: proposal.refundId, status: 'CANCELLED' });
    await expect(withdraw).toHaveCount(0);
    await activeStay(s, 1000000, fee - 100000);
    await expect(page.getByTestId('checkout-modal')).toBeVisible();
    await page.keyboard.press('Escape');
    await expect(page.getByTestId('checkout-modal')).toHaveCount(0);
    expect(await pending()).toHaveLength(0);
    await page.screenshot({ path: info.outputPath('withdraw-' + mode + '.png') });
    observed.push({ mode, rows: await row.count(), badges: await deskButton(page, 'Xử lý hoàn tiền (1)').count(),
      missedRefresh: mode === 'offline' && !failed });
    if (mode === 'offline') {
      await page.unroute(queue);
      if (failed) {
        await deskButton(page, 'Thử lại').click();
        await expect(page.getByText('Chưa tải được danh sách hoàn tiền.')).toHaveCount(0);
      }
    }
    if (mode === 'credit') {
      await counter.click();
      await expect(page.getByTestId('checkout-modal').getByText('Khi trả phòng · Cần hoàn lại: 50.000 ₫', { exact: true })).toBeVisible();
      await page.keyboard.press('Escape');
      await qaData(await s.patch(s.checkout + '/refund', { refundChannel: 'CASH_AT_COUNTER' }));
      const [fresh] = await pending();
      expect(fresh.refundId).not.toBe(proposal.refundId);
      expect(fresh.amount).toBe(50000);
      expect(await qaData(await s.complete(await s.begin(fresh)))).toMatchObject({ status: 'SUCCEEDED' });
    }
    await qaData(await s.patch(s.checkout, {}));
    expect(await s.read<Invoice>(s.path + '/invoice')).toMatchObject({
      totalAmount: 900000 + fee, balanceAmount: 0, completedRefundAmount: 100000 - fee,
    });
  }
  expect(observed).toEqual(['credit', 'even', 'offline', 'other-counter'].map(mode => ({
    mode, rows: 0, badges: 0, missedRefresh: false,
  })));
});

for (const [mode, width] of [['split', 1440], ['single', 390], ['not-sent', 768]] as const) {
  test('R08 refresh paid total after interrupted refund withdrawal ' + mode, async ({ page, request }, info) => {
    await page.setViewportSize({ width, height: 960 });
    const s = await checkIn(request);
    if (mode === 'split') {
      const intent = await qaData<Qr>(await s.post(qr, s.command(await s.balance(), 960000, qr)));
      await settleThroughSignedWebhook(request, intent, 9718);
    }
    const amount = mode === 'split' ? 40000 : 1000000;
    await qaData(await s.post(cash, s.command(await s.balance(), amount)));
    const propose = async () => qaData(await s.patch(s.checkout + '/refund', { refundChannel: 'CASH_AT_COUNTER' }));
    const pending = async () => (await s.read<Refund[]>('/api/payments/refunds/pending'))
      .filter(r => r.bookingId === s.reservation.id);
    await propose();
    const original = await pending();
    expect(original.map(r => r.amount).sort((a, b) => a - b)).toEqual(mode === 'split' ? [40000, 60000] : [100000]);
    const fee = mode === 'split' ? 99999 : 100000;
    await s.fee(fee);
    await openDesk(page, s.url);
    const counter = deskButton(page, 'Đối soát & trả phòng');
    const paid = page.locator('tr:visible p').filter({ hasText: /^Đã trả:/ })
      .or(page.locator('article:visible dt').filter({ hasText: /^Đã thanh toán$/ }).locator('+ dd'));
    await expect(paid).toContainText(vnd(900000));
    await counter.click();
    const withdraw = deskButton(page, 'Hủy đề nghị chưa chi và tính lại');
    let cancelled = 0;
    await page.route('**/api/payments/refunds/*/cancel', async route => {
      if (mode !== 'not-sent') {
        const response = await qaData<Refund>(await route.fetch());
        expect(response.status).toBe('CANCELLED');
        cancelled = response.amount;
      }
      await route.abort('connectionreset');
    }, { times: 1 });
    const reload = page.waitForResponse(r => r.url().endsWith(s.path + '/checkout-reconciliation'));
    await withdraw.click();
    expect((await reload).status()).toBe(200);
    const modal = page.getByTestId('checkout-modal');
    await expect(modal).toContainText('Hãy kiểm tra lại khoản hoàn');
    await page.keyboard.press('Escape');
    await expect(modal).toHaveCount(0);
    const remaining = await pending();
    expect(remaining).toHaveLength(original.length - Number(mode !== 'not-sent'));
    const net = 900000 + cancelled;
    expect((await s.read<{ paidAmount: number }>(s.path)).paidAmount).toBe(net);
    await page.screenshot({ path: info.outputPath('withdrawal-' + mode + '.png') });
    await expect.soft(paid).toContainText(vnd(net));
    for (const r of remaining) {
      await qaData(await s.patch('/api/payments/refunds/' + r.refundId + '/cancel', {
        reason: 'Kiểm tra lại khoản chưa giao', recheckCheckout: true,
      }));
    }
    if (fee === 99999) {
      await propose();
      const [last] = await pending();
      expect(last.amount).toBe(1);
      await qaData(await s.complete(await s.begin(last)));
    }
    await activeStay(s, 900000 + fee, 0);
    await qaData(await s.patch(s.checkout, {}));
    expect(await s.read<Invoice>(s.path + '/invoice')).toMatchObject({
      totalAmount: 900000 + fee, completedRefundAmount: 100000 - fee, balanceAmount: 0,
    });
  });
}

for (const interrupted of [false, true]) {
  test('R09 keep the list and payment filters in sync after cash, interrupted=' + interrupted, async ({ page, request }, info) => {
    const s = await checkIn(request);
    const close = await openCounter(page, request, s);
    const amount = 427531;
    const modal = page.getByTestId('checkout-modal');
    const row = page.locator('article:visible').filter({ hasText: s.reservation.reservationCode });
    const filter = page.locator('#reservation-payment');
    await deskButton(page, cashName).click();
    await deskButton(page, '50%').click();
    await page.getByLabel('Số tiền muốn thu').fill(String(amount));
    if (interrupted) {
      await page.route('**/api/payments/cash', async route => {
        const posted = await qaData<Payment>(await route.fetch());
        expect(posted).toMatchObject({ status: 'SUCCESS', acceptedAmount: amount });
        await route.abort('connectionreset');
      }, { times: 1 });
      await deskButton(page, 'Xác nhận đã thu ' + vnd(amount)).click();
      await expect(modal).toContainText('Hãy đối chiếu trước khi thu tiếp.');
    } else {
      await confirm(page, cash, amount);
    }
    await expect(modal).toContainText(vnd(amount));
    await page.keyboard.press('Escape');
    await expect(modal).toHaveCount(0);
    await page.screenshot({ path: info.outputPath('cash-list.png') });
    await expect.soft(row.locator('dt').filter({ hasText: /^Đã thanh toán$/ }).locator('+ dd')).toContainText(vnd(amount));
    await filter.selectOption('PARTIAL');
    await expect.soft(row).toHaveCount(1);
    await filter.selectOption('UNPAID');
    await expect.soft(row).toHaveCount(0);
    await filter.selectOption('ALL');
    await page.evaluate(() => window.dispatchEvent(new Event('focus')));
    await expect(row).toBeVisible();
    await expect.soft(row).toContainText(vnd(amount));
    await activeStay(s, amount, 900000 - amount);
    await close(amount);
  });
}
