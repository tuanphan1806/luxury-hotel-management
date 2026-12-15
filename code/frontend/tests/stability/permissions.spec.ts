import { test, expect } from '@playwright/test';
import { reserveDeposit } from './deposit';
import { desk, stay, type Payment } from './settlement';
import { qaData } from '../qa/room-folio-stay';

test('only a desk operator can abandon checkout instructions, including on retry', async ({ request }) => {
  const s = await stay(request);
  const staff = await desk(request, 'staff2');
  const customer = await desk(request, 'customer1');
  const qr = await qaData<Payment>(await s.post('/api/payments/create', s.tender(await s.balance())));
  const path = '/api/payments/result/' + qr.transactionId;
  const cancel = path + '/abandon';
  expect.soft((await request.post(process.env.E2E_QA_API + cancel)).status()).toBe(403);
  expect.soft((await customer.post(cancel, {})).status()).toBe(403);
  expect.soft((await s.read<Payment>(path)).status).toBe('PENDING');
  expect((await staff.post(cancel, {})).status()).toBe(204);
  expect((await s.read<Payment>(path)).status).toBe('CANCELLED');
  expect((await s.post(cancel, {})).status()).toBe(204);
  expect((await s.balance()).acceptedAmount).toBe(0);
  await s.cash();
  await s.close();
});

test('deposit cancellation requires the correct guest proof or owner, and preserves the hold on denial', async ({request})=>{
  const user=await desk(request,'customer1');
  const guest=await reserveDeposit(request);
  const account=await reserveDeposit(request,user.token);
  for (const r of [guest,account]) {
    const url=r.path+'/abandon';
    expect.soft((await request.post(url)).status()).toBe(403);
    expect.soft((await request.post(url,{headers:{'X-Guest-Token':'other'}})).status()).toBe(403);
    if (r===guest) expect.soft((await request.post(url,{headers:account.headers})).status()).toBe(403);
    else expect.soft((await request.post(url,{headers:guest.headers})).status()).toBe(403);
    expect.soft((await qaData<Payment>(await request.get(r.path))).status).toBe('PENDING');
    expect((await request.post(url,{headers:r.headers})).status()).toBe(204);
    expect((await qaData<Payment>(await request.get(r.path))).status).toBe('CANCELLED');
  }
});
