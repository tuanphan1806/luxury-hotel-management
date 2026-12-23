import { expect, test } from '@playwright/test';
import { qaData } from '../qa/room-folio-stay';
import { desk, excess, openDesk, type Balance, type Invoice } from './settlement';

test('U01 admin review uses the saved refund amounts and leaves the obligation untouched', async ({page, request}, info) => {
  const s = await excess(request);
  const before = await s.balance();
  const created = await qaData<{status:string}>(await s.post(
    '/api/reservations/' + s.booking.id + '/checkout-reconciliation-requests',
    { reasonCode:'LEDGER_DATA_INCONSISTENCY', note:'QA kiểm tra bản lưu đối soát và khoản hoàn tại quầy.' },
  ));
  expect(created.status).toBe('PENDING');
  await openDesk(page, '/dashboard/reconciliation-requests', {username:'admin',password:'123456'});
  const card = page.getByRole('article').filter({hasText:s.booking.reservationCode});
  await expect(card.getByRole('heading')).toHaveText('Số liệu sổ kế toán chưa khớp');
  await expect(card).toContainText('Tạm tính sau hoàn');
  await expect(card).toContainText('Chờ kiểm tra');
  await expect(card).not.toContainText(/PENDING|LEDGER_DATA|100000 VND/);
  await expect(card.getByRole('listitem').filter({hasText:/chờ hoàn tiền/i})).toContainText(/100\.000\s*₫/);
  for (const width of [1440,768,390]) {
    await page.setViewportSize({width,height:900});
    expect(await card.evaluate(el => el.scrollWidth <= el.clientWidth)).toBe(true);
    await card.screenshot({path:info.outputPath('review-' + width + '.png')});
  }
  // The admin UI login retired the original API session.
  const admin = await desk(request);
  const path = '/api/reservations/' + s.booking.id;
  expect(await admin.read<Balance>(path + '/checkout-reconciliation')).toMatchObject({
    reservedRefundAmount:100000, refundPending:true, acceptedAmount:before.acceptedAmount,
  });
  await qaData(await admin.patch('/api/payments/refund/' + s.refund.refundId + '/cancel', {reason:'QA restore charge'}));
  await qaData(await admin.patch(s.checkout + '/additional-fee', {
    additionalFee:100000, reasonCode:'QA_EXTRA_FEE', reason:'Khôi phục phụ phí kiểm thử',
  }));
  await qaData(await admin.patch(s.checkout, {}));
  expect(await admin.read<Invoice>(path + '/invoice')).toMatchObject({
    grossPaidAmount:s.paid, netPaidAmount:s.paid, balanceAmount:0, completedRefundAmount:0,
  });
});

test('P1-02 desktop, tablet and mobile keep collection paused until the refund is resolved', async ({ page, request }, info) => {
  const s = await excess(request);
  await s.fee(40000);
  const pending = await s.balance();
  expect(pending).toMatchObject({ reservedRefundAmount: 100000, refundPending: true });
  await openDesk(page, s.url);
  await page.getByRole('button', { name: 'Đối soát & trả phòng', exact: true }).click();
  for (const width of [1440, 768, 390]) {
    await page.setViewportSize({ width, height: 900 });
    await expect(page.getByText(/Tạm dừng thu thêm/)).toBeVisible();
    await expect(page.getByText(/Đang chờ hoàn tiền ·/)).toContainText('100.000');
    const dialog = page.getByRole('dialog');
    await expect(dialog).not.toContainText(/\b(?:MISMATCH|MATCHED|PENDING)\b|100000 VND/);
    await expect(dialog.getByRole('listitem').filter({hasText:/chờ hoàn tiền/i})).toContainText(/100\.000\s*₫/);
    await expect(page.getByRole('button', { name: /^(Thu tiền mặt|Thanh toán QR|Tạo QR|Hoàn tất trả phòng)$/ })).toHaveCount(0);
    await expect(page.getByRole('dialog').getByText(/Khách cần thanh toán thêm|Còn phải thu|Khách đã trả trước dư|Đã thanh toán đủ/)).toHaveCount(0);
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
    await page.screenshot({ path: info.outputPath('pending-' + width + '.png') });
  }
  await page.getByRole('button', { name: 'Thêm phụ phí', exact: true }).click();
  const fee = page.getByTestId('refund-fee-modal');
  await expect(fee.getByText('Chờ xử lý khoản hoàn')).toBeVisible();
  await expect(fee.getByText(/Thu thêm|Đã cân bằng/)).toHaveCount(0);
  await fee.getByRole('button', { name: 'Hủy', exact: true }).click();
  await page.getByRole('button', { name: /Vẫn lệch do lỗi kỹ thuật/ }).click();
  const review = page.getByTestId('checkout-escalation-modal');
  await expect(review.getByText('Tạm tính sau hoàn')).toBeVisible();
  await expect(review.getByText('Tổng hóa đơn')).toBeVisible();
  await review.getByRole('button', { name: 'Quay lại đối soát' }).click();
  const stale = s.tender(pending);
  const path = '/api/payments/cash';
  expect((await s.post(path, stale)).status()).toBe(400);
  expect(await qaData(await s.patch('/api/payments/refund/' + s.refund.refundId + '/cancel',
    { reason: 'QA fee changed before payout' }))).toMatchObject({ status: 'CANCELLED' });
  const current = await s.balance();
  expect(current).toMatchObject({ acceptedAmount: s.paid, outstandingAmount: 0, reservedRefundAmount: 0, deltaAmount: 60000 });
  expect((await s.post(path, stale)).status()).toBe(400);
  await page.getByRole('button', { name: 'Kiểm tra lại trạng thái', exact: true }).click();
  await expect(page.getByText(/Khi trả phòng · Cần hoàn lại/)).toContainText('60.000');
  // Cancellation releases the reserve. Further credit requires a new explicit confirmation.
  await expect(page.getByRole('button', { name: 'Thu tiền mặt' })).toBeEnabled();
  await expect(page.getByRole('button', { name: 'Thanh toán QR' })).toBeEnabled();
  await expect(page.getByLabel('Số tiền muốn thu')).toHaveCount(0);
  expect((await s.balance()).acceptedAmount).toBe(s.paid);
  await s.fee(100000);
  expect(await s.close()).toMatchObject({ totalAmount: s.paid, completedRefundAmount: 0 });
});
