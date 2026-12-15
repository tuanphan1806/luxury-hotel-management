import { test, expect } from '@playwright/test';
import { qaData } from '../qa/room-folio-stay';
import { openDesk, stay, type Refund } from './settlement';
import type { ReservationInvoice } from '../../src/components/reservations/ReservationInvoiceModal';

test('P2-03 multiple receipts and refunds keep actual channels and stable totals on a group invoice', async ({ request, page }, info) => {
  const s = await stay(request, 3);
  const original = (await s.balance()).outstandingAmount;
  await s.cash();
  for (const fee of [50000, 150000]) {
    await s.fee(fee);
    await s.cash();
  }
  await s.fee(0);
  const balance = await s.balance();
  await qaData(await s.patch(s.checkout + '/refund', {
    refundChannel: 'CASH_AT_COUNTER', expectedRefundAmount: 150000, paymentRevision: balance.paymentRevision,
  }));
  const refunds = (await s.read<Refund[]>('/api/payments/refunds/pending')).filter(r => r.bookingId === s.booking.id);
  expect(refunds).toHaveLength(2);
  expect(refunds.reduce((sum, row) => sum + row.amount, 0)).toBe(150000);
  for (const row of refunds) {
    expect(await qaData(await s.complete(await s.begin(row)))).toMatchObject({ status: 'SUCCEEDED' });
  }
  expect(await s.close()).toMatchObject({ grossPaidAmount: original + 150000, completedRefundAmount: 150000,
    netPaidAmount: original, totalAmount: original, balanceAmount: 0 });
  const bill = await s.read<ReservationInvoice>('/api/reservations/' + s.booking.id + '/invoice');
  expect(bill.payments).toHaveLength(3);
  const lines = bill.payments.filter(p => p.completedRefundAmount);
  expect(lines.map(p => p.completedRefundAmount).sort()).toEqual(refunds.map(r => r.amount).sort());
  for (const row of lines) {
    expect(row.completedRefundByChannel).toEqual({ CASH_AT_COUNTER: row.completedRefundAmount });
    expect(row.refundOutstandingAmount).toBe(0);
  }
  console.log('group invoice', bill.roomTypes.length, bill.payments.length, lines.length, bill.totalAmount);
  await openDesk(page, s.url);
  await page.getByRole('button', { name: 'In hóa đơn', exact: true }).click();
  const dialog = page.getByRole('dialog');
  await expect(dialog.getByText(/Đã hoàn (đủ|một phần)/)).toHaveCount(lines.length);
  await expect(dialog.getByText(/Chờ hoàn|chưa thành công|cần đối soát/i)).toHaveCount(0);
  await page.emulateMedia({ media: 'print', reducedMotion: 'reduce' });
  await page.evaluate(() => document.fonts.ready.then(() => true));
  await page.pdf({ format: 'A4', printBackground: true, path: info.outputPath('group.pdf') });
});
