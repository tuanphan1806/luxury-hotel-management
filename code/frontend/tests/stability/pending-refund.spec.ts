import { expect, test } from '@playwright/test';
import { qaData } from '../qa/room-folio-stay';
import { excess, openDesk } from './settlement';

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
    await expect(page.getByRole('button', { name: /^(Thu tiền mặt|Tạo QR|Hoàn tất trả phòng)$/ })).toHaveCount(0);
    await expect(page.getByRole('dialog').getByText(/Khách cần thanh toán thêm|Đã thanh toán đủ/)).toHaveCount(0);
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
  await expect(page.getByText(/Cần tạo khoản hoàn/)).toContainText('60.000');
  await expect(page.getByRole('button', { name: 'Thu tiền mặt' })).toHaveCount(0);
  await s.fee(100000);
  expect(await s.close()).toMatchObject({ totalAmount: s.paid, completedRefundAmount: 0 });
});
