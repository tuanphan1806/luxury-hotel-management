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
  const unrelated=await desk(request,'customer2');
  const guest=await reserveDeposit(request);
  const account=await reserveDeposit(request,user.token);
  for (const r of [guest,account]) {
    const url=r.path+'/abandon';
    expect.soft((await request.post(url,{headers:{Authorization:'Bearer '+unrelated.token}})).status()).toBe(403);
    expect.soft((await request.post(url)).status()).toBe(403);
    expect.soft((await request.post(url,{headers:{'X-Guest-Token':'other'}})).status()).toBe(403);
    if (r===guest) expect.soft((await request.post(url,{headers:account.headers})).status()).toBe(403);
    else expect.soft((await request.post(url,{headers:guest.headers})).status()).toBe(403);
    expect.soft((await qaData<Payment>(await request.get(r.path))).status).toBe('PENDING');
    expect((await request.post(url,{headers:r.headers})).status()).toBe(204);
    expect((await qaData<Payment>(await request.get(r.path))).status).toBe('CANCELLED');
  }
});

test('a stale desk cannot cancel a payment under a different authenticated operator', async ({request})=>{
  const s=await stay(request);
  const qr=await qaData<Payment>(await s.post('/api/payments/create',s.tender(await s.balance())));
  const path='/api/payments/result/'+qr.transactionId;
  const headers={Authorization:'Bearer '+s.token,'X-Desk-Operator':'STAFF:42'};
  expect.soft((await request.post(process.env.E2E_QA_API+path+'/abandon',{headers})).status()).toBe(409);
  expect.soft((await s.read<Payment>(path)).status).toBe('PENDING');
  expect((await s.post(path+'/abandon',{})).status()).toBe(204);
  await s.cash();
  await s.close();
});

test('simultaneous refresh attempts consume a cookie exactly once', async ({request})=>{
  await desk(request,'staff1');
  const cookie=(await request.storageState()).cookies.find(c=>c.name==='refreshToken');
  expect(Boolean(cookie)).toBe(true);
  const url=process.env.E2E_QA_API+'/auth/refresh-token';
  const rotate=()=>request.post(url,{headers:{Cookie:'refreshToken='+cookie!.value}});
  const responses=await Promise.all([rotate(),rotate()]);
  expect(responses.filter(r=>r.status()===200)).toHaveLength(1);
  const stale=responses.find(r=>r.status()===401);
  expect(stale).toBeDefined();
  // The browser applies Set-Cookie even to a late 401. Force one more stale
  // request after both replies to also cover the winner arriving first.
  for (const response of [stale!,await rotate()]) {
    expect(response.status()).toBe(401);
    expect(response.headersArray().some(h=>h.name.toLowerCase()==='set-cookie' && /^refreshToken=/i.test(h.value))).toBe(false);
  }
  const next=(await request.storageState()).cookies.find(c=>c.name==='refreshToken');
  expect(Boolean(next?.value && next.value!==cookie!.value)).toBe(true);
  expect((await request.post(url)).status()).toBe(200);
});

test('an old tab cannot log out the next employee using a different refresh cookie',async({request})=>{
  const first=await desk(request,'staff1');
  const second=await desk(request,'staff2');
  const mixed=await request.post(process.env.E2E_QA_API+'/auth/logout',{headers:{Authorization:'Bearer '+first.token}});
  expect.soft(mixed.status()).toBeGreaterThanOrEqual(400);
  expect.soft(mixed.status()).toBeLessThan(500);
  const rotated=await request.post(process.env.E2E_QA_API+'/auth/refresh-token');
  expect(rotated.status()).toBe(200);
  expect((await rotated.json()).accessToken).not.toBe(second.token);
});
