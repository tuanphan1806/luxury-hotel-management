import { spawn } from 'node:child_process';
import { once } from 'node:events';
import { expect, test, type Page } from '@playwright/test';
import { verifiedQaPostgres } from '../qa/require-isolation';
import { qaData, walkInBody } from '../qa/room-folio-stay';
import { desk, excess, openDesk, stay, type Payment } from './settlement';

// Keep the original four reproductions as release gates alongside the P1 suite.
test('P2-01 creating another QR in the same tab must return a usable intent', async ({ page, request }) => {
  test.setTimeout(125_000);
  const s = await stay(request);
  await s.cash();
  await s.fee(25000);
  await openDesk(page, s.url);
  const issue = async () => {
    await page.getByRole('button', { name: 'Đối soát & trả phòng', exact: true }).click();
    // Read the real response before navigation discards its body in Chrome.
    const issued = new Promise<Payment>((resolve, reject) => {
      void page.route('**/backend_proxy/api/payments/create', async route => {
        try {
          const response = await route.fetch();
          if (response.status() !== 401) {
            const body = await qaData<Payment>(response);
            resolve(body);
          }
          await route.fulfill({ response });
        } catch (error) { reject(error); await route.abort(); }
      });
    });
    await page.getByRole('button', { name: 'Thanh toán QR', exact: true }).click();
    await page.getByRole('button', { name: /^Tạo QR [\d.]+\s*₫$/ }).click();
    const result = await issued;
    await page.unroute('**/backend_proxy/api/payments/create');
    return result;
  };
  const first = await issue();
  expect(first).toMatchObject({ status: 'PENDING', expectedAmount: 25000 });
  await page.waitForURL(/payment-result/);
  const result = '/api/payments/result/' + first.transactionId;
  // Expiry is shared across releases. Staff cancellation endpoints differ.
  await expect.poll(async () => (await s.read<Payment>(result)).status,
    { timeout: 95_000, intervals: [2000] }).toBe('CANCELLED');
  await page.goto(s.url);
  const next = await issue();
  console.log({ status: next.status, reused: next.transactionId === first.transactionId });
  expect(next.status).toBe('PENDING');
  expect(next.transactionId).not.toBe(first.transactionId);
  const live = await s.read<Payment & {expiresAt: string; qrCodeUrl: string}>('/api/payments/result/' + next.transactionId);
  expect(live).toMatchObject({ status: 'PENDING', expectedAmount: 25000 });
  expect(live.qrCodeUrl).toBeTruthy();
  expect(Date.parse(live.expiresAt)).toBeGreaterThan(Date.now());
});

test('P2-02 simultaneous walk-ins for one physical room return one business conflict, never HTTP 500', async ({ request }) => {
  const a = await desk(request);
  const b = await desk(request, 'staff2');
  const [room] = await a.rooms();
  expect(Number.isSafeInteger(room.roomTypeId)).toBe(true);
  // Hold the inventory lock until both desks can read the initial room version.
  const barrier = spawn('docker', ['exec', '-i', verifiedQaPostgres(), 'psql', '-XAtq', '-U', 'hotel_qa', '-d', 'hotel_qa',
    '-v', 'ON_ERROR_STOP=1'], { stdio: 'pipe' });
  const ended = once(barrier, 'exit');
  try {
    barrier.stdin.write('BEGIN; SELECT id FROM room_types WHERE id=' + room.roomTypeId + ' FOR UPDATE;\n');
    const [locked] = await once(barrier.stdout, 'data');
    expect(String(locked).trim()).toBe(String(room.roomTypeId));
    const path = '/api/reservations/walk-in/v2';
    const responses = Promise.all([a.post(path, walkInBody([room], 'QA A')), b.post(path, walkInBody([room], 'QA B'))]);
    barrier.stdin.end('SELECT pg_sleep(1); ROLLBACK;\n');
    const codes = (await responses).map(r => r.status()).sort();
    console.log({ codes });
    expect(codes[0]).toBe(201);
    expect([400, 409]).toContain(codes[1]);
  } finally {
    if (!barrier.stdin.writableEnded) barrier.stdin.end('ROLLBACK;\n');
    expect((await ended)[0]).toBe(0);
  }
});

async function openInvoice(page: Page, url: string) {
  await page.setViewportSize({ width: 1440, height: 980 });
  await openDesk(page, url);
  await page.getByRole('button', { name: 'In hóa đơn', exact: true }).click();
  const invoice = page.getByRole('dialog');
  await expect(invoice.getByText('Tổng cộng', { exact: true })).toBeVisible();
  return invoice;
}

test('P2-03 successful partial refund must be described as paid on the invoice', async ({ page, request }) => {
  const s = await excess(request);
  expect(await qaData(await s.complete(await s.begin(s.refund)))).toMatchObject({ status: 'SUCCEEDED' });
  expect(await s.close()).toMatchObject({ completedRefundAmount: 100000, grossPaidAmount: s.paid });
  const snapshot = await s.read<{ payments: unknown[] }>('/api/reservations/' + s.booking.id + '/invoice');
  expect(snapshot.payments).toHaveLength(1);
  expect(snapshot.payments[0]).toMatchObject({
    status: 'SUCCESS', completedRefundAmount: 100000, refundOutstandingAmount: 0,
    completedRefundByChannel: { CASH_AT_COUNTER: 100000 },
  });
  const invoice = await openInvoice(page, s.url);
  await expect(invoice.getByText('Đã hoàn', { exact: true })).toBeVisible();
  expect(await invoice.innerText()).not.toContain('Yêu cầu hoàn chưa thành công');
  await expect(invoice.getByText(/Đã hoàn một phần.*100[.,]000/)).toBeVisible();
});

test('P2-04 one-room A4 invoice must not contain a blank page', async ({ page, request }, info) => {
  const s = await stay(request);
  await s.cash();
  await s.close();
  await openInvoice(page, s.url);
  await page.emulateMedia({ media: 'print', reducedMotion: 'reduce' });
  await page.evaluate(() => Promise.all(document.getAnimations().filter(a =>
    a.effect?.getComputedTiming().iterations === 1).map(a => a.finished.catch(() => null))));
  await page.evaluate(() => document.fonts.ready.then(() => true));
  const pdf = await page.pdf({ format: 'A4', printBackground: true, path: info.outputPath('invoice.pdf') });
  // Chrome can also wrap the invoice in a form XObject during compositing.
  const pages = pdf.toString('latin1').split(/\d+ 0 obj\s*<</).filter(obj => /^\s*\/Type\s*\/Page\b/.test(obj));
  const content = pages.map(obj => /\/(Font|XObject)\b/.test(obj.split('endobj')[0]));
  console.log({ pages: pages.length, content });
  expect(pages.length).toBeGreaterThan(0);
  expect(content[0]).toBe(true);
  expect(content, 'Every printed invoice page should have content, including the last').not.toContain(false);
  expect(pages).toHaveLength(1);
});
