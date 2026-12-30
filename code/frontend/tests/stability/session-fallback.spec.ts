import { expect, test } from '@playwright/test';
import { openDesk } from './settlement';

test('a second tab without Web Locks waits for the rotated cookie before restoring the desk', async ({context,page}) => {
  await context.addInitScript(() => Object.defineProperty(navigator,'locks',{value:undefined}));
  await openDesk(page,'/dashboard/rooms');
  await expect(page.locator('#dashboard-main-content')).toBeVisible();
  const second=await context.newPage();
  const responses:number[]=[];
  const rejected:string[]=[];
  let held=false;
  const initialReads=['/api/rooms','/api/reservations'].map(path=>page.waitForResponse(r=>
    held && new URL(r.url()).pathname.endsWith(path) && r.request().method()==='GET' && r.status()===200));
  context.on('response',r=>{
    if (r.status()===401 && r.request().headers().authorization) rejected.push(new URL(r.url()).pathname);
  });
  let started=0;
  let reveal!:()=>void;
  const hold=new Promise<void>(resolve=>{reveal=resolve;});
  await context.route('**/backend_proxy/auth/refresh-token',async route=>{
    const ordinal=++started;
    if (ordinal===1) { held=true; await hold; }
    const result=await route.fetch();
    responses.push(result.status());
    await route.fulfill({response:result});
  });
  await page.reload();
  await expect.poll(()=>started).toBe(1);
  try {
    await second.goto('/dashboard/reservations');
    await second.waitForLoadState('networkidle');
    expect.soft(started).toBe(1);
  } finally { reveal(); }
  for(const tab of [page,second]) await expect(tab.locator('#dashboard-main-content')).toBeVisible();
  await Promise.all(initialReads);
  expect(rejected).toEqual([]);
  expect(responses).toEqual([200,200]);
  await second.reload();
  await expect(second.locator('#dashboard-main-content')).toBeVisible();
});

test('blocked storage cannot crash login or keep an obsolete cashier after another tab signs in',async ({context,page})=>{
  const errors:string[]=[];
  page.on('pageerror',error=>errors.push(error.name));
  await context.addInitScript(()=>{
    for (const key of ['localStorage','sessionStorage']) Object.defineProperty(window,key,{
      configurable:true,get(){ throw new DOMException('Storage disabled by QA','SecurityError'); }
    });
  });
  await page.goto('/login');
  await page.waitForLoadState('networkidle');
  expect(errors).toEqual([]);
  await openDesk(page,'/dashboard/rooms');
  await expect(page.locator('#dashboard-main-content')).toBeVisible();
  const other=await context.newPage();
  await openDesk(other,'/dashboard/reservations',{username:'admin',password:'123456'});
  await expect(other.locator('#dashboard-main-content')).toBeVisible();
  await expect(page).toHaveURL(/\/login/);
  expect(errors).toEqual([]);
});

test('anonymous booking probes never signal logout or reload this page or another tab', async ({context,page})=>{
  const other = await context.newPage();
  const tabs = [page, other];
  const visits = [0,0];
  const probes = [0,0];
  for (const [i,tab] of tabs.entries()) {
    // Count actual document requests. Next also emits history-only frame events on hydration.
    tab.on('request', r=>{if(r.isNavigationRequest() && r.frame()===tab.mainFrame() && r.url().endsWith('/my-bookings')) visits[i]++;});
    tab.on('response', r=>{if(r.url().endsWith('/auth/refresh-token')) probes[i]++;});
  }
  try {
    await Promise.all(tabs.map(tab=>tab.goto('/my-bookings',{waitUntil:'commit'})));
    await expect.poll(()=>probes.every(n=>n>0)).toBe(true);
    for (const tab of tabs) {
      // The public page can keep media requests open. Wait for the signed-out result
      // and a complete message round trip, not for unrelated network activity.
      await expect(tab.getByRole('heading',{name:'Đăng nhập để xem các đơn đặt phòng'})).toBeVisible();
      await tab.evaluate(()=>new Promise<void>(resolve=>{
        const receiver = new BroadcastChannel('hotel:account-change');
        const sender = new BroadcastChannel('hotel:account-change');
        receiver.onmessage = event=>{
          if(event.data==='qa-barrier'){ sender.close();receiver.close();resolve(); }
        };
        sender.postMessage('qa-barrier');
      }));
    }
    expect(visits).toEqual([1,1]);
    expect(probes).toEqual([1,1]);
  } finally {
    console.log('anonymous visits',visits,'refreshes',probes);
  }
});

test('a missing Web Lock and an orphaned rotation do not sign the next tab out', async ({page,context})=>{
  await context.addInitScript(()=>Object.defineProperty(navigator,'locks',{value:undefined}));
  await openDesk(page,'/dashboard/rooms');
  await expect(page.locator('#dashboard-main-content')).toBeVisible();
  await page.evaluate(()=>new Promise<void>((resolve,reject)=>{
    const open = indexedDB.open('hotel-session-lock',1);
    open.onerror=()=>reject(open.error);
    open.onsuccess=()=>{
      const db = open.result;
      const tx = db.transaction('leases','readwrite');
      tx.objectStore('leases').put({owner:'closed-tab',expires:Date.now()+11500},'rotation');
      tx.oncomplete=()=>{db.close();resolve();};
    };
  }));
  await page.reload();
  await expect(page.locator('#dashboard-main-content')).toBeVisible({timeout:16000});
  await expect(page).toHaveURL(/dashboard\/rooms/);
});

test('a guest can still cancel the deposit QR if storage is blocked', async ({page})=>{
  await page.addInitScript(()=>Object.defineProperty(window,'sessionStorage',{
    configurable:true,get(){ throw new DOMException('Blocked','SecurityError'); }
  }));
  const tomorrow = new Date(Date.now()+86400000).toISOString().slice(0,10);
  const number = String(Date.now()).slice(-8);
  await page.goto('/booking?roomTypes=1%3A1&checkIn='+tomorrow+'T12:00&checkOut='+tomorrow+'T14:00&adults=1');
  await page.getByPlaceholder('Nguyễn Văn A').fill('QA Khách lưu trú');
  await page.getByPlaceholder('email@example.com').fill('qa-'+number+'@example.invalid');
  await page.getByPlaceholder('Ví dụ: 0387736436').fill('09'+number);
  await page.locator('input[type=checkbox]').check();
  await page.getByRole('button',{name:'Đặt phòng',exact:true}).click();
  await page.getByRole('button',{name:'Xác nhận đặt phòng',exact:true}).click();
  await page.waitForURL(/booking\/payment-result/);
  const id = new URL(page.url()).searchParams.get('transactionId');
  expect(id).toBeTruthy();
  const cancelled = page.waitForResponse(r=>r.url().endsWith('/'+id+'/abandon'));
  await page.getByRole('button',{name:'Hủy thanh toán và chọn lại'}).click();
  const response = await cancelled;
  expect(Boolean(response.request().headers()['x-guest-token'])).toBe(true);
  expect(response.status()).toBe(204);
  await expect(page).toHaveURL(/\/rooms$/);
});

test('login cannot switch operators invisibly without storage or a messaging channel', async ({page})=>{
  await page.addInitScript(()=>{
    Object.defineProperty(window,'BroadcastChannel',{value:undefined});
    Object.defineProperty(window,'localStorage',{get(){throw new DOMException('denied','SecurityError');}});
  });
  let logins=0;
  page.on('request',r=>{if(r.url().endsWith('/auth/login')) logins++;});
  await page.goto('/login');
  await page.locator('#login-email').fill('staff1');
  await page.locator('#login-password').fill('123456');
  await page.getByRole('button',{name:'Đăng nhập',exact:true}).click();
  await expect(page.getByText(/không thể đồng bộ thay đổi tài khoản/i)).toBeVisible();
  expect(logins).toBe(0);
});
