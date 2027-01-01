import { expect, test, type Page } from '@playwright/test';
import { openDesk, stay } from './settlement';
import { isolateQrImage } from '../qa/qr-image';

test.beforeEach(async ({ page }) => isolateQrImage(page));

// The current desk keeps the QR on the reservation screen. Simulate an older client
// opening the result in a new document only in the full-page recovery tests.
async function deskQr(page: Page, fullPage = false) {
  await page.waitForURL(/#desk-qr=/);
  const id = new URLSearchParams(new URL(page.url()).hash.slice(1)).get('desk-qr');
  if (!id) throw new Error('Missing payment ID in the desk QR link');
  if (fullPage) await page.goto('/booking/payment-result?transactionId=' + encodeURIComponent(id));
  return id;
}

test('S07 a full-page QR navigation does not rotate the desk cookie before leaving', async ({page, request}) => {
  const s = await stay(request);
  // Keep the API admin and browser cashier distinct. A second admin login retires the first.
  await openDesk(page, s.url);
  const click = (name: string) => page.getByRole('button', {name, exact:true}).click();
  await click('Đối soát & trả phòng');
  await page.getByRole('button', { name: 'Thanh toán QR', exact: true }).click();
  await page.getByRole('button', { name: /^Tạo QR [\d.]+\s*₫$/ }).click();
  const id = await deskQr(page, true);
  expect(id).toBeTruthy();

  // A desk with an old bundle navigates to the result as a new document.
  const probes: string[] = [];
  page.on('request', r => {
    const path = new URL(r.url()).pathname;
    if (/\/(auth\/refresh-token|api\/user\/me)$/.test(path)) probes.push(path);
  });
  await page.reload();
  await expect(page.getByRole('img', {name:/Mã QR thanh toán/})).toBeAttached();
  expect(probes).toEqual([]);
  await expect(page.getByRole('button', {name:'Tài khoản', exact:true})).toBeVisible();
  expect(probes).toEqual([]);
  expect((await s.post('/api/payments/result/' + id + '/abandon', {})).status()).toBe(204);
  const prior = await s.balance();
  await s.fee(13000);
  await page.goto(s.url);
  await click('Đối soát & trả phòng');
  await page.getByRole('button', { name: 'Thanh toán QR', exact: true }).click();
  await page.getByRole('button', { name: /^Tạo QR [\d.]+\s*₫$/ }).click();
  const fresh = await deskQr(page, true);
  expect(fresh).toBeTruthy();
  expect(fresh).not.toBe(id);
  expect(await s.read('/api/payments/result/' + fresh)).toMatchObject({
    status:'PENDING', expectedAmount:prior.outstandingAmount + 13000,
  });
  await page.reload();
  await click('Tài khoản');
  await expect(page.locator('#guest-account-menu')).toContainText('Nhân viên');
  expect((await s.post('/api/payments/result/' + fresh + '/abandon', {})).status()).toBe(204);
  expect((await s.balance()).acceptedAmount).toBe(0);
  await s.cash();
  expect((await s.close()).grossPaidAmount).toBe(prior.outstandingAmount + 13000);
});

test('two dashboard tabs survive simultaneous session restoration and a new login retires the old desk', async ({page,context})=>{
  test.setTimeout(75000);
  await openDesk(page,'/dashboard/reservations');
  await expect(page.locator('#dashboard-main-content')).toBeVisible();
  const second=await context.newPage();
  const refresh:number[]=[];
  const urls=['/dashboard/reservations','/dashboard/rooms'];
  const tabs=[page,second];
  for (const tab of tabs) {
    tab.on('response',r=>{
      if(r.url().endsWith('/auth/refresh-token')) refresh.push(r.status());
    });
  }
  for (let i=0;i<3;i++){
    await Promise.all(tabs.map(async(tab,j)=>{
      await tab.goto(urls[j]);
      await expect(tab.locator('#dashboard-main-content')).toBeVisible();
      await expect(tab).toHaveURL(new RegExp(urls[j]+'$'));
      await expect(tab.locator('#login-email')).toHaveCount(0);
    }));
  }
  expect(refresh.length).toBeGreaterThanOrEqual(6);
  expect(refresh.every(s=>s===200),refresh.join(',')).toBe(true);
  await openDesk(second,'/dashboard/rooms',{username:'admin',password:'123456'});
  await expect(second.locator('#dashboard-main-content')).toBeVisible();
  await expect(page).toHaveURL(/\/login/);
  await expect(page.locator('#login-email')).toBeVisible();
  await second.reload();
  await expect(second.locator('#dashboard-main-content')).toBeVisible();
  await expect(second).toHaveURL(/\/dashboard\/rooms/);
});

test('a QR opened by a cashier cannot keep the old desk after another tab signs in', async ({page,context,request})=>{
  const s=await stay(request);
  await openDesk(page,s.url);
  await page.getByRole('button',{name:'Đối soát & trả phòng',exact:true}).click();
  const issued=page.waitForResponse(r=>r.url().endsWith('/api/payments/create') && r.ok());
  await page.getByRole('button', { name: 'Thanh toán QR', exact: true }).click();
  await page.getByRole('button', { name: /^Tạo QR [\d.]+\s*₫$/ }).click();
  await issued;
  await deskQr(page);
  const second=await context.newPage();
  await openDesk(second,'/dashboard/rooms',{username:'staff2',password:'123456'});
  await expect(second.locator('#dashboard-main-content')).toBeVisible();
  await expect(page).toHaveURL(/\/login/);
  expect((await s.balance()).acceptedAmount).toBe(0);
});

test('S07 a cold QR retires even if another cashier signs in during the mobile account lookup', async ({page,context,request}) => {
  const s = await stay(request);
  await openDesk(page, s.url);
  await page.getByRole('button', {name:'Đối soát & trả phòng',exact:true}).click();
  await page.getByRole('button', { name: 'Thanh toán QR', exact: true }).click();
  await page.getByRole('button', { name: /^Tạo QR [\d.]+\s*₫$/ }).click();
  const id = await deskQr(page, true);
  expect(id).toBeTruthy();
  await page.setViewportSize({width:390,height:844});
  await page.reload();
  await expect(page.getByRole('img', {name:/Mã QR thanh toán/})).toBeAttached();

  let release!: () => void;
  const gate = new Promise<void>(resolve => { release = resolve; });
  await page.route('**/backend_proxy/api/user/me', async route => {
    await gate;
    await route.continue();
  });
  const lookup = page.waitForRequest('**/backend_proxy/api/user/me');
  await page.locator('button[aria-controls="main-mobile-navigation"]:visible').click();
  await lookup;
  try {
    const second = await context.newPage();
    await openDesk(second,'/dashboard/rooms',{username:'staff2',password:'123456'});
    await expect(second.locator('#dashboard-main-content')).toBeVisible();
    await expect(page).toHaveURL(/\/login/);
  } finally {
    release();
  }
  await expect(page.locator('#login-email')).toBeVisible();
  expect((await s.balance()).acceptedAmount).toBe(0);
  expect((await s.post('/api/payments/result/' + id + '/abandon', {})).status()).toBe(204);
});

test('a failed logout must not indicate that a shared workstation is signed out',async({page})=>{
  await openDesk(page,'/dashboard/rooms');
  const menu=page.locator('[data-dashboard-account-menu] button[aria-expanded]:visible');
  await menu.click();
  const signOut=page.getByRole('button',{name:'Đăng xuất'});
  const logout='**/backend_proxy/auth/logout';
  await page.route(logout,route=>route.abort('internetdisconnected'));
  await signOut.click();
  await expect(page.getByRole('alert').filter({hasText:/chưa thể đăng xuất/i})).toBeVisible();
  await expect(page).toHaveURL(/\/dashboard\/rooms/);
  await page.unroute(logout);
  if(!await signOut.isVisible()) await menu.click();
  await signOut.click();
  await expect(page).toHaveURL(/\/login/);
  await page.goto('/dashboard/rooms');
  await expect(page).toHaveURL(/\/login/);
});

test('lost connection before QR submission has no side effects and a retry settles once',async({page,request})=>{
  const s=await stay(request);
  await openDesk(page,s.url);
  const button=(name:string)=>page.getByRole('button',{name,exact:true});
  await button('Đối soát & trả phòng').click();
  const endpoint='**/backend_proxy/api/payments/create';
  await page.route(endpoint,route=>route.abort('internetdisconnected'));
  await page.getByRole('button', { name: 'Thanh toán QR', exact: true }).click();
  await page.getByRole('button', { name: /^Tạo QR [\d.]+\s*₫$/ }).click();
  await expect(page.getByRole('dialog').getByRole('alert')).toBeVisible();
  expect((await s.balance()).acceptedAmount).toBe(0);
  await page.unroute(endpoint);
  await page.getByRole('button', { name: 'Thanh toán QR', exact: true }).click();
  await page.getByRole('button', { name: /^Tạo QR [\d.]+\s*₫$/ }).click();
  const id = await deskQr(page);
  expect(id).toBeTruthy();
  expect((await s.post('/api/payments/result/'+id+'/abandon',{})).status()).toBe(204);
  const paid=await s.cash();
  expect((await s.close()).grossPaidAmount).toBe(paid.acceptedAmount);
});
