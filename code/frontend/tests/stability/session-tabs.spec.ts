import { expect, test } from '@playwright/test';
import { openDesk, stay } from './settlement';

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
  await page.getByRole('button',{name:'Tạo QR',exact:true}).click();
  await issued;
  await page.waitForURL(/payment-result/);
  const second=await context.newPage();
  await openDesk(second,'/dashboard/rooms',{username:'staff2',password:'123456'});
  await expect(second.locator('#dashboard-main-content')).toBeVisible();
  await expect(page).toHaveURL(/\/login/);
  expect((await s.balance()).acceptedAmount).toBe(0);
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
  await button('Tạo QR').click();
  await expect(page.getByRole('dialog').getByRole('alert')).toBeVisible();
  expect((await s.balance()).acceptedAmount).toBe(0);
  await page.unroute(endpoint);
  await button('Tạo QR').click();
  await page.waitForURL(/payment-result/);
  const id=new URL(page.url()).searchParams.get('transactionId');
  expect(id).toBeTruthy();
  expect((await s.post('/api/payments/result/'+id+'/abandon',{})).status()).toBe(204);
  const paid=await s.cash();
  expect((await s.close()).grossPaidAmount).toBe(paid.acceptedAmount);
});
