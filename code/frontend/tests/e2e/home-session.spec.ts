import { expect, test, type Page } from '@playwright/test';

const sample = { id: 555, typeName: 'Phòng mẫu QA', description: 'QA', facilities: [] };
const account = { username: 'home-test', fullName: 'Khách mẫu QA', type: 'CUSTOMER' };

async function isolate(page: Page) {
  const calls: string[] = [];
  await page.route('**/catalog_proxy/*', async route => {
    const path = new URL(route.request().url()).pathname;
    calls.push(path);
    await route.fulfill({ json: { success: true, data: path.endsWith('/room-types') ? [sample] : [] } });
  });
  await page.route('**/backend_proxy/**', async route => {
    const path = new URL(route.request().url()).pathname.replace('/backend_proxy', '');
    calls.push(path);
    const json = path === '/auth/login' || path === '/auth/oauth/exchange' ? { accessToken: 'test-session' }
      : path === '/api/user/me' ? { data: account }
      : path.endsWith('/readiness') ? { status: 'UP' } : { data: [] };
    await route.fulfill({ json });
  });
  return calls;
}

async function signIn(page: Page) {
  await page.goto('/login');
  await page.locator('#login-email').fill(account.username);
  await page.locator('#login-password').fill('only-for-mocked-test');
  await page.locator('form button[type=submit]').click();
}

async function openAccount(page: Page, mobile: boolean) {
  await page.locator(mobile ? '[aria-controls=main-mobile-navigation]' : '[aria-controls=guest-account-menu]').click();
  const menu = page.locator(mobile ? '#main-mobile-navigation' : '#guest-account-menu');
  await expect(menu).toContainText(account.fullName);
  return menu.getByRole('button', { name: /Đăng xuất/ });
}

test('successful homepage logout keeps the document and reuses fresh public rooms', async ({ page, isMobile }) => {
  const calls = await isolate(page);
  await signIn(page);
  await expect(page.getByRole('heading', { name: sample.typeName })).toBeVisible();
  const heading = await page.locator('main h1').elementHandle();
  const guests = page.locator('[data-testid=home-availability-form] select');
  await guests.selectOption('3');
  const logout = await openAccount(page, isMobile);
  const documentStart = await page.evaluate(() => performance.timeOrigin);
  await logout.click();
  await expect.poll(() => page.evaluate(() => localStorage.getItem('user'))).toBeNull();
  if (isMobile) await page.locator('[aria-controls=main-mobile-navigation]').click();
  await expect(page.locator('a[href="/login"]:visible').first()).toBeVisible();
  await expect(page.getByRole('heading', { name: sample.typeName })).toBeAttached();
  await expect(page.locator('[aria-controls=guest-account-menu]')).toHaveCount(0);
  await expect(page).toHaveURL(/\/$/);
  expect(await page.evaluate(() => performance.timeOrigin)).toBe(documentStart);
  expect(await heading?.evaluate(node => node.isConnected)).toBe(true);
  await expect(guests).toHaveValue('2');
  for (const path of ['/auth/login', '/api/user/me', '/auth/logout', '/catalog_proxy/room-types',
    '/catalog_proxy/facilities', '/catalog_proxy/galleries']) {
    expect(calls.filter(item => item === path), path).toHaveLength(1);
  }
});

test('expired room rates are requested again on sign-out', async ({ page, isMobile }) => {
  await isolate(page);
  let count = 0;
  await page.route('**/catalog_proxy/room-types', async route => {
    const room = { ...sample, typeName: 'Phòng kiểm tra ' + (++count) };
    await route.fulfill({ json: { data: [room] } });
  });
  await signIn(page);
  await expect(page.getByRole('heading', { name: 'Phòng kiểm tra 1' })).toBeVisible();
  await page.clock.setFixedTime(new Date(Date.now() + 35_000));
  await (await openAccount(page, isMobile)).click();
  await expect(page.getByRole('heading', { name: 'Phòng kiểm tra 2' })).toBeVisible();
  await expect(page.getByRole('heading', { name: 'Phòng kiểm tra 1' })).toHaveCount(0);
  expect(count).toBe(2);
});

test('room read overlaps navigation only after the login profile is verified', async ({ page }) => {
  const calls = await isolate(page);
  let release!: () => void;
  const wait = new Promise<void>(resolve => { release = resolve; });
  await page.route('**/backend_proxy/api/user/me', async route => {
    await wait;
    await route.fallback();
  });
  // Record where fetch starts in the browser, independent of how quickly
  // the navigation commits relative to delivery of a Playwright event.
  await page.addInitScript(() => {
    const send = window.fetch;
    window.fetch = function (input, init) {
      if (String(input) === '/catalog_proxy/room-types') {
        sessionStorage.setItem('room-read-start', location.pathname);
      }
      return send.call(window, input, init);
    };
  });
  const profile = page.waitForRequest('**/backend_proxy/api/user/me');
  await signIn(page);
  await profile;
  expect(calls).not.toContain('/catalog_proxy/room-types');
  expect(await page.evaluate(() => localStorage.getItem('user'))).toBeNull();
  release();
  await expect(page.getByRole('heading', { name: sample.typeName })).toBeVisible();
  expect(await page.evaluate(() => sessionStorage.getItem('room-read-start'))).toBe('/login');
  expect(calls.filter(item => item === '/catalog_proxy/room-types')).toHaveLength(1);
});

test('a rejected logout keeps the signed-in menu and never reloads the page', async ({ page, isMobile }) => {
  await isolate(page);
  await page.route('**/backend_proxy/auth/logout', route => route.fulfill({ status: 503, json: {} }));
  await signIn(page);
  await expect(page.getByRole('heading', { name: sample.typeName })).toBeVisible();
  await (await openAccount(page, isMobile)).click();
  await expect(page.getByText(/Chưa thể đăng xuất/).first()).toBeVisible();
  await openAccount(page, isMobile);
  expect(await page.evaluate(() => localStorage.getItem('user'))).toContain(account.username);
});

test('a successful logout retires chat history and booking context before the next account', async ({ page, isMobile }) => {
  await isolate(page);
  const messages: { conversationId: string; question: string; history: unknown[]; bookingContext?: string; bookingState?: unknown }[] = [];
  await page.route('**/backend_proxy/api/chat', async route => {
    const body = route.request().postDataJSON();
    messages.push(body);
    await route.fulfill({ json: { answer: 'Đã ghi nhận', action: 'CONTINUE_RESERVATION', payload: { context: body.question } } });
  });
  await signIn(page);
  const open = page.getByRole('button', { name: 'Mở chat hỗ trợ' });
  const chat = page.getByRole('dialog');
  const ask = async (text: string) => {
    await chat.getByRole('textbox').fill(text);
    await chat.getByRole('textbox').press('Enter');
    await expect(chat).toContainText('Đã ghi nhận');
  };
  await open.click();
  await ask('QA Alpha');
  await chat.getByRole('button', { name: 'Đóng chat' }).click();
  await page.evaluate(() => sessionStorage.setItem('guest_token_68', 'qa-guest'));
  await page.route('**/backend_proxy/auth/logout', route => route.fulfill({ status: 503, json: {} }), { times: 1 });
  await (await openAccount(page, isMobile)).click();
  await page.getByRole('button', { name: /Đóng thông báo/ }).click();
  await open.click();
  await expect(chat).toContainText('QA Alpha');
  await chat.getByRole('button', { name: 'Đóng chat' }).click();
  await (await openAccount(page, isMobile)).click();
  await expect.poll(() => page.evaluate(() => localStorage.getItem('user'))).toBeNull();
  await open.click();
  await expect(chat).toContainText('Hỏi nhanh');
  await expect(chat).not.toContainText('QA Alpha');
  expect(await page.evaluate(() => sessionStorage.getItem('guest_token_68'))).toBe('qa-guest');
  await page.route('**/backend_proxy/api/user/me', route => route.fulfill({
    json: { data: { ...account, username: 'qa-b', fullName: 'Khách B' } },
  }));
  await signIn(page);
  await expect.poll(() => page.evaluate(() => localStorage.getItem('user'))).toContain('qa-b');
  await open.click();
  await ask('QA Bravo');
  expect(messages).toHaveLength(2);
  expect(messages[1].conversationId).not.toBe(messages[0].conversationId);
  expect(messages[1].history).toEqual([]);
  expect(messages[1].bookingContext).toBeUndefined();
  expect(messages[1].bookingState).toBeNull();
});

test('an interrupted home profile check cannot put a logged-out user back', async ({ page, isMobile }) => {
  await isolate(page);
  let release!: () => void;
  const wait = new Promise<void>(resolve => { release = resolve; });
  await page.route('**/backend_proxy/api/user/me', async route => {
    await wait;
    await route.fulfill({ json: { data: account } });
  });
  await page.goto('/login');
  await page.evaluate(user => localStorage.setItem('user', JSON.stringify(user)), account);
  const profile = page.waitForRequest('**/backend_proxy/api/user/me');
  const completed = page.waitForEvent('requestfinished', request => request.url().endsWith('/api/user/me'));
  await page.goto('/');
  await profile;
  await (await openAccount(page, isMobile)).click();
  await expect.poll(() => page.evaluate(() => localStorage.getItem('user'))).toBeNull();
  release();
  await completed;
  if (isMobile) await page.locator('[aria-controls=main-mobile-navigation]').click();
  await expect(page.locator('a[href="/login"]:visible').first()).toBeVisible();
  await expect(page.locator('[aria-controls=guest-account-menu]')).toHaveCount(0);
  expect(await page.evaluate(() => localStorage.getItem('user'))).toBeNull();
});

test('OAuth customer reaches home while the public room read is still pending', async ({ page, isMobile }) => {
  const calls = await isolate(page);
  let release!: () => void;
  const wait = new Promise<void>(resolve => { release = resolve; });
  await page.route('**/catalog_proxy/room-types', async route => {
    await wait;
    await route.fallback();
  });
  await page.goto('/oauth/callback?status=success&ticket=test-only');
  await expect(page).toHaveURL(/\/$/);
  await openAccount(page, isMobile);
  release();
  await expect(page.getByRole('heading', { name: sample.typeName })).toBeAttached();
  expect(calls.filter(path => path === '/auth/oauth/exchange')).toHaveLength(1);
  expect(calls.filter(path => path === '/api/user/me')).toHaveLength(1);
  expect(calls.filter(path => path === '/catalog_proxy/room-types')).toHaveLength(1);
});

test('booking notice keeps its own destination without starting a home read', async ({ page }) => {
  const calls = await isolate(page);
  await page.addInitScript(() => sessionStorage.setItem('booking-notice-after-login', '62'));
  await signIn(page);
  await expect(page).toHaveURL(/\/booking\/notice\?id=62$/);
  expect(calls).not.toContain('/catalog_proxy/room-types');
});

test('sign-out also retires an open home in another tab', async ({ page, context, isMobile }) => {
  await isolate(page);
  await signIn(page);
  await expect(page.getByRole('heading', { name: sample.typeName })).toBeVisible();
  const second = await context.newPage();
  await isolate(second);
  await second.goto('/');
  await openAccount(second, isMobile);
  await page.bringToFront();
  const retired = second.waitForEvent('domcontentloaded');
  await (await openAccount(page, isMobile)).click();
  await retired;
  await second.bringToFront();
  if (isMobile) await second.locator('[aria-controls=main-mobile-navigation]').click();
  await expect(second.locator('a[href="/login"]:visible').first()).toBeVisible();
  await expect(second.locator('[aria-controls=guest-account-menu]')).toHaveCount(0);
  expect(await second.evaluate(() => localStorage.getItem('user'))).toBeNull();
});

test('home and room list keep the server content through hydration', async ({ page }) => {
  await isolate(page);
  const errors: string[] = [];
  page.on('pageerror', error => errors.push(error.message));
  for (const path of ['/', '/rooms']) {
    let release!: () => void;
    const wait = new Promise<void>(resolve => { release = resolve; });
    await page.route('**/_next/static/**/*.js*', async route => { await wait; await route.continue(); });
    await page.goto(path, { waitUntil: 'commit' });
    const header = await page.locator('header.guest-navigation').elementHandle();
    const content = page.locator('.guest-route-enter > div:not([role=status])').first();
    await expect(content).toBeVisible();
    const original = await content.elementHandle();
    release();
    await expect(page.getByRole('heading', { name: sample.typeName })).toBeAttached();
    expect(await header?.evaluate(node => node.isConnected)).toBe(true);
    expect(await original?.evaluate(node => node.isConnected)).toBe(true);
    expect(errors).toEqual([]);
    await page.unroute('**/_next/static/**/*.js*');
  }
});
