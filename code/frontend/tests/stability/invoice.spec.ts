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

// Stress only the rendering of a large immutable snapshot. The mock never
// writes to the ledger. The group test above uses unmodified API responses.
test('P2-04 long A4 invoice preserves room, service, receipt and refund details on all widths', async ({ request, page }, info) => {
  const s = await stay(request);
  await s.cash();
  await s.close();
  const lines = (count: number) => Array.from({ length: count }, (_, i) => String(i + 1).padStart(3, '0'));
  const keys = { rooms: lines(20), services: lines(24), payments: lines(24) };
  const apiPath = '/api/reservations/' + s.booking.id + '/invoice';
  const source = await s.read<ReservationInvoice>(apiPath);
  const mock = {
    ...source, invoiceNumber: 'QA-LONG-INV', guestCount: 20,
    plannedRoomCharge: 2040000, actualRoomCharge: 2040000, roomCharge: 2040000, addOnServiceAmount: 240000,
    totalAmount: 2280000, grossPaidAmount: 2400000, netPaidAmount: 2280000,
    completedRefundAmount: 120000, refundedAmount: 120000, balanceAmount: 0,
    roomTypes: keys.rooms.map(id => ({
      roomTypeCode: 'TYPE' + id, roomTypeName: 'Phòng gia đình ROOM' + id, quantity: 1,
      plannedSubtotal: 102000, actualRoomCharge: 102000, actualSubtotal: 102000, pricePerRoomForStay: 102000,
    })),
    services: keys.services.map(id => ({
      id: Number(id), serviceName: 'Dịch vụ SERVICE' + id, status: 'FULFILLED',
      billableQuantity: 1, unitPrice: 10000, totalPrice: 10000, notes: 'Ghi chú chi tiết của dịch vụ NOTE' + id,
    })),
    payments: keys.payments.map((id, index) => ({
      ...source.payments[0], transactionId: id, transactionReference: 'PAYMENT' + id, amount: 100000, receivedAmount: 100000,
      ...(index < 12 && { refundAmount: 10000, completedRefundAmount: 10000, refundOutstandingAmount: 0,
        completedRefundByChannel: index === 0 ? { CASH_AT_COUNTER: 6000, MANUAL_BANK_TRANSFER: 4000 } : { CASH_AT_COUNTER: 10000 } }),
    })),
  };
  await openDesk(page, s.url);
  await page.route('**/backend_proxy' + apiPath, route => route.fulfill({ json: { success: true, data: mock } }));
  await page.getByRole('button', { name: 'In hóa đơn', exact: true }).click();
  const dialog = page.getByRole('dialog');
  await expect(dialog.getByText(mock.invoiceNumber)).toBeVisible();
  await expect(dialog.getByText(/Đã hoàn một phần/)).toHaveCount(12);
  await expect(dialog.getByText('Chuyển khoản ngân hàng')).toBeVisible();
  for (const width of [390, 768, 1440]) {
    await page.setViewportSize({ width, height: 960 });
    await expect(dialog.getByRole('button', { name: 'In hóa đơn', exact: true })).toBeVisible();
    const article = dialog.locator('article');
    await expect.poll(() => article.evaluate(el => el.scrollWidth - el.clientWidth)).toBeLessThanOrEqual(1);
    await page.screenshot({ path: info.outputPath('screen-' + width + '.png') });
  }
  await page.emulateMedia({ media: 'print', reducedMotion: 'reduce' });
  await page.evaluate(() => document.fonts.ready.then(() => true));
  const paper = page.locator('.invoice-print-root');
  await expect(paper.locator('table tbody tr')).toHaveCount(44);
  await expect(paper.locator('.invoice-payment')).toHaveCount(24);
  await expect(paper.locator('footer')).toBeVisible();
  await expect(paper.locator('.invoice-no-print')).toBeHidden();
  const pdf = await page.pdf({ format: 'A4', printBackground: true, path: info.outputPath('long.pdf') });
  const pages = pdf.toString('latin1').split(/\d+ 0 obj\s*<</).filter(obj => /^\s*\/Type\s*\/Page\b/.test(obj));
  expect(pages.length).toBeGreaterThan(1);
  expect(pages.every(obj => /\/(Font|XObject)\b/.test(obj.split('endobj')[0]))).toBe(true);
  console.log('long invoice pages', pages.length);
});
