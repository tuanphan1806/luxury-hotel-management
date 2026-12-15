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
