import { expect, test } from '@playwright/test';

const CHAT_STORAGE_KEY = 'luxury-hotel:chat-session:v2';

test.describe('chatbot customer journey', () => {
  test.beforeEach(async ({ page }) => {
    await page.route('**/catalog_proxy/**', (route) => route.fulfill({
      status: 200, contentType: 'application/json', body: JSON.stringify({ data: route.request().url().endsWith('/room-types') ? [{
        id: 2, typeName: 'Deluxe', typeNameEn: 'Deluxe', maxGuests: 3, includedGuests: 2,
        pricingAvailable: true, overnightPrice: 300000, dailyPrice: 400000,
      }] : [] }),
    }));
  });

  const preparedBooking = {
    checkIn: '2099-08-20T14:00:00', checkOut: '2099-08-21T10:00:00',
    adults: 2, children: 0, guestCount: 2,
    context: 'Đặt 1 phòng Deluxe cho 2 người', roomTypes: [{ roomTypeId: 2, quantity: 1 }],
  };

  test('opens a long policy reply at its first line and leaves the full answer scrollable', async ({ page }) => {
    const start = 'Nghỉ theo giờ · Bạn chọn giờ đến và đi.';
    const end = 'Vui lòng theo giờ đã đặt trên đơn.';
    const answer = [start, ...Array(25).fill('Qua đêm · 21:00 → 09:00 hôm sau.'), end].join('\n');
    await page.emulateMedia({ reducedMotion: 'reduce' });
    await page.route('**/api/chat', route => route.fulfill({ json: { answer } }));
    await page.goto('/');
    await page.getByRole('button', { name: 'Mở chat hỗ trợ' }).click();
    const panel = page.getByRole('dialog');
    await panel.getByRole('button', { name: 'Mấy giờ nhận phòng và trả phòng?' }).click();
    const reply = panel.getByRole('log').getByText(start);
    await expect(reply).toContainText(end);
    await expect.poll(() => reply.evaluate(node => {
      const row = node.closest('[role="log"]')!.parentElement!;
      const message = node.getBoundingClientRect();
      const area = row.getBoundingClientRect();
      return message.top >= area.top && message.top < area.bottom && message.bottom > area.bottom;
    })).toBe(true);
    await reply.evaluate(node => {
      const row = node.closest('[role="log"]')!.parentElement!;
      row.scrollTop = row.scrollHeight;
    });
    await expect.poll(() => reply.evaluate(node => {
      const area = node.closest('[role="log"]')!.parentElement!.getBoundingClientRect();
      const bottom = node.getBoundingClientRect().bottom;
      return bottom <= area.bottom && bottom > area.top;
    })).toBe(true);
    await expect(panel.getByRole('button', { name: 'Hỏi nhanh', exact: true })).toHaveAttribute('aria-expanded', 'false');
    await expect(panel.getByRole('textbox')).toBeEnabled();
  });

  test('sends a quick question once, keeps the draft, and restores the suggestions when cleared', async ({ page }) => {
    const lookup = 'Tôi muốn xem các đơn đặt phòng của tôi';
    const draft = 'Tôi đến khách sạn lúc 18 giờ.';
    const requests: string[] = [];
    await page.route('**/backend_proxy/api/chat', (route) => {
      const { question } = route.request().postDataJSON();
      requests.push(question);
      return route.fulfill({ json: question === lookup
        ? { answer: 'Bạn có thể xem lại các đơn trong lịch sử đặt phòng.', action: 'OPEN_MY_BOOKINGS' }
        : { answer: 'Lễ tân đã ghi nhận câu hỏi của bạn.' } });
    });

    await page.goto('/');
    await page.getByRole('button', { name: 'Mở chat hỗ trợ' }).click();
    const panel = page.getByRole('dialog');
    const suggestions = panel.getByRole('group', { name: 'Hỏi nhanh' });
    const toggle = panel.getByRole('button', { name: 'Hỏi nhanh', exact: true });
    const chevron = toggle.locator('svg');
    const input = panel.getByRole('textbox');
    await expect(suggestions.getByRole('button')).toHaveText([
      lookup, 'Khách sạn còn phòng trống không?', 'Khách sạn có những loại phòng nào?',
      'Tôi muốn đặt 1 phòng cho 2 người', 'Mấy giờ nhận phòng và trả phòng?', 'Tôi cần đặt cọc bao nhiêu?',
    ]);
    await input.fill(draft);
    await suggestions.getByRole('button', { name: lookup, exact: true }).click();
    await expect(panel.getByRole('link', { name: 'Mở lịch sử đặt phòng' })).toHaveAttribute('href', '/my-bookings');
    await expect(toggle).toHaveAttribute('aria-expanded', 'false');
    await expect(suggestions).toBeHidden();
    await expect(chevron).toHaveCSS('rotate', 'none');
    await expect(input).toHaveValue(draft);

    await toggle.press('Enter');
    await expect(suggestions.getByRole('button', { name: lookup })).toBeVisible();
    await expect(toggle).toHaveAttribute('aria-expanded', 'true');
    await expect(chevron).toHaveCSS('rotate', '180deg');
    await input.press('Enter');
    await expect(panel.getByText('Lễ tân đã ghi nhận câu hỏi của bạn.')).toBeVisible();
    expect(requests).toEqual([lookup, draft]);
    await panel.getByRole('button', { name: 'Xóa cuộc trò chuyện' }).click();
    await expect(suggestions).toBeVisible();
  });

  test('sends the selected English quick question in English', async ({ page, context, baseURL }) => {
    await context.addCookies([{ name: 'hotel_locale', value: 'en', url: baseURL! }]);
    await page.route('**/backend_proxy/api/chat', (route) => route.fulfill({ json: { answer: 'You can review the deposit terms when booking.' } }));
    await page.goto('/');
    await page.getByRole('button', { name: 'Open support chat' }).click();
    const panel = page.getByRole('dialog');
    const question = 'How much is the deposit?';
    const request = page.waitForRequest((r) => r.method() === 'POST' && r.url().endsWith('/api/chat'));
    await panel.getByRole('group', { name: 'Quick questions' }).getByRole('button', { name: question, exact: true }).press('Enter');
    expect((await request).postDataJSON()).toMatchObject({ question, locale: 'en' });
    await expect(panel.getByText('You can review the deposit terms when booking.')).toBeVisible();
  });

  test('invalidates old confirmation after a correction even if the pending state still looks complete', async ({ page }) => {
    let requests = 0;
    await page.route('**/backend_proxy/api/chat', (route) => {
      requests += 1;
      return route.fulfill({
        status: 200, contentType: 'application/json',
        body: JSON.stringify(requests === 1
          ? { answer: 'Lịch đã được kiểm tra.', action: 'CREATE_RESERVATION_CONFIRM', payload: preparedBooking }
          : { answer: 'Bạn muốn sửa ngày nhận hay ngày trả?', action: 'CONTINUE_RESERVATION', payload: preparedBooking }),
      });
    });
    await page.goto('/');
    await page.getByRole('button', { name: 'Mở chat hỗ trợ' }).click();
    const input = page.getByRole('textbox', { name: 'Câu hỏi cho trợ lý khách sạn' });
    await input.fill('Đặt 1 phòng Deluxe cho 2 người');
    await page.getByRole('button', { name: 'Gửi tin nhắn' }).click();
    await expect(page.getByRole('button', { name: 'Xem giá & tiếp tục' })).toBeVisible();
    await input.fill('Đổi ngày sang 22/08/2099');
    await page.getByRole('button', { name: 'Gửi tin nhắn' }).click();
    await expect(page.getByText('Bạn muốn sửa ngày nhận hay ngày trả?')).toBeVisible();
    await expect(page.getByRole('button', { name: 'Xem giá & tiếp tục' })).toHaveCount(0);
    await input.fill('ok');
    await page.getByRole('button', { name: 'Gửi tin nhắn' }).click();
    await expect.poll(() => requests).toBe(3);
    await expect(page).not.toHaveURL(/\/booking\?/);
  });

  test('discards a declined inquiry without navigating or cancelling a real booking', async ({ page }) => {
    let requests = 0;
    await page.route('**/backend_proxy/api/chat', (route) => {
      requests++;
      return route.fulfill({ json: {
        answer: 'Lịch đã được kiểm tra.', action: 'CREATE_RESERVATION_CONFIRM', payload: preparedBooking,
      } });
    });
    await page.goto('/');
    await page.getByRole('button', { name: 'Mở chat hỗ trợ' }).click();
    const input = page.getByRole('textbox', { name: 'Câu hỏi cho trợ lý khách sạn' });
    const send = page.getByRole('button', { name: 'Gửi tin nhắn' });
    const next = page.getByRole('button', { name: 'Xem giá & tiếp tục' });
    await input.fill('Đặt 1 phòng Deluxe cho 2 người');
    await send.click();
    await expect(next).toBeVisible();
    await input.fill('Không đặt phòng nữa nhé!');
    await send.click();
    await expect(page.getByRole('log')).toContainText('đã hủy yêu cầu');
    await expect(next).toHaveCount(0);
    await expect.poll(() => page.evaluate(key => {
      const chat = JSON.parse(sessionStorage.getItem(key) || '{}');
      return Boolean(chat.messages?.length && !chat.pendingBookingState);
    }, CHAT_STORAGE_KEY)).toBe(true);
    expect(requests).toBe(1);
    await expect(page).not.toHaveURL(/\/booking\?/);
  });

  test('keeps long tokens inside a short viewport and restores keyboard focus', async ({ page }) => {
    await page.setViewportSize({ width: 568, height: 320 });
    const word = 'ABCDEF'.repeat(22);
    await page.route('**/backend_proxy/api/chat', (route) => route.fulfill({ json: { answer: word } }));
    await page.goto('/');
    const launcher = page.locator('[data-chat-launcher]');
    await launcher.click();
    const dialog = page.getByRole('dialog', { name: 'Trợ lý Luxury Hotel' });
    const input = dialog.getByRole('textbox');
    await input.fill(word);
    await dialog.getByRole('button', { name: 'Gửi tin nhắn' }).click();
    await expect(dialog.getByRole('log').locator(':scope > div').filter({ hasText: word })).toHaveCount(2);
    const area = await dialog.getByRole('log').evaluate(log => {
      const scroller = log.parentElement!;
      return { height: scroller.clientHeight, overflow: scroller.scrollWidth - scroller.clientWidth };
    });
    expect(area.height).toBeGreaterThanOrEqual(125);
    expect(area.overflow).toBe(0);
    for (const name of ['Xóa cuộc trò chuyện', 'Đóng', 'Gửi tin nhắn']) {
      const size = await dialog.getByRole('button', { name }).evaluate(button => {
        const { width, height } = button.getBoundingClientRect();
        return Math.min(width, height);
      });
      expect(size).toBeGreaterThanOrEqual(44);
    }
    await input.focus();
    await page.keyboard.press('Escape');
    await expect(launcher).toBeFocused();
    await expect(launcher).toHaveAttribute('aria-expanded', 'false');
  });

  test('accepts Vietnamese đồng ý for the current validated booking only', async ({ page }) => {
    await page.route('**/backend_proxy/api/chat', (route) => route.fulfill({
      status: 200, contentType: 'application/json', body: JSON.stringify({
        answer: 'Lịch đã được kiểm tra.', action: 'CREATE_RESERVATION_CONFIRM', payload: preparedBooking,
      }),
    }));
    await page.route('**/backend_proxy/api/add-on-services**', (route) => route.fulfill({
      status: 200, contentType: 'application/json', body: JSON.stringify({ data: [] }),
    }));
    await page.route('**/backend_proxy/api/user/me', (route) => route.fulfill({
      status: 200, contentType: 'application/json', body: JSON.stringify({ data: null }),
    }));
    await page.goto('/');
    await page.getByRole('button', { name: 'Mở chat hỗ trợ' }).click();
    const input = page.getByRole('textbox', { name: 'Câu hỏi cho trợ lý khách sạn' });
    await input.fill('Đặt 1 phòng Deluxe cho 2 người');
    await page.getByRole('button', { name: 'Gửi tin nhắn' }).click();
    await expect(page.getByRole('button', { name: 'Xem giá & tiếp tục' })).toBeVisible();
    await input.fill('đồng ý');
    await page.getByRole('button', { name: 'Gửi tin nhắn' }).click();
    await expect(page).toHaveURL(/\/booking\?.*source=chatbot/);
  });

  test('keeps the chat usable when browser session storage is blocked', async ({ page }) => {
    await page.addInitScript(() => {
      Object.defineProperty(window, 'sessionStorage', {
        configurable: true,
        get() { throw new DOMException('Storage blocked', 'SecurityError'); },
      });
    });
    await page.route('**/backend_proxy/api/chat', (route) => route.fulfill({
      status: 200, contentType: 'application/json', body: JSON.stringify({ answer: 'Tôi vẫn có thể hỗ trợ bạn.' }),
    }));
    await page.goto('/');
    await page.getByRole('button', { name: 'Mở chat hỗ trợ' }).click();
    await page.getByRole('textbox', { name: 'Câu hỏi cho trợ lý khách sạn' }).fill('Khách sạn có tiện nghi gì?');
    await page.getByRole('button', { name: 'Gửi tin nhắn' }).click();
    await expect(page.getByText('Tôi vẫn có thể hỗ trợ bạn.')).toBeVisible();
    await page.getByRole('button', { name: 'Xóa cuộc trò chuyện' }).click();
    await expect(page.getByText('Tôi vẫn có thể hỗ trợ bạn.')).toHaveCount(0);
  });

  test('keeps conversational context and hands a validated selection to the booking page', async ({ page }) => {
    const requests: Array<Record<string, unknown>> = [];
    await page.route('**/backend_proxy/api/add-on-services**', (route) => route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify({ data: [] }),
    }));
    await page.route('**/backend_proxy/api/user/me', (route) => route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify({ data: null }),
    }));
    await page.route('**/backend_proxy/api/chat', async (route) => {
      const body = route.request().postDataJSON() as Record<string, unknown>;
      requests.push(body);
      const response = requests.length === 1
        ? {
            answer: 'Bạn muốn ở thời gian nào và chọn hạng phòng nào?',
            action: 'CONTINUE_RESERVATION',
            payload: {
              adults: 2,
              children: 0,
              context: 'Đặt phòng cho 2 người',
            },
          }
        : {
            answer: 'Tôi đã kiểm tra dữ liệu. Bạn có thể xem giá chính xác trước khi xác nhận.',
            action: 'CREATE_RESERVATION_CONFIRM',
            payload: {
              checkIn: '2099-08-20T14:00:00',
              checkOut: '2099-08-21T10:00:00',
              adults: 2,
              children: 0,
              guestCount: 2,
              context: 'Đặt 1 phòng Deluxe cho 2 người',
              roomTypes: [{ roomTypeId: 2, quantity: 1 }],
            },
          };
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify(response),
      });
    });

    await page.goto('/');
    await page.getByRole('button', { name: 'Mở chat hỗ trợ' }).click();
    const input = page.getByRole('textbox', { name: 'Câu hỏi cho trợ lý khách sạn' });

    await input.fill('Tôi cần chỗ ở cho 2 người');
    await page.getByRole('button', { name: 'Gửi tin nhắn' }).click();
    await expect(page.getByText('Bạn muốn ở thời gian nào và chọn hạng phòng nào?')).toBeVisible();

    await input.fill('1 phòng Deluxe từ 20/08/2099 14:00 đến 21/08/2099 10:00');
    await page.getByRole('button', { name: 'Gửi tin nhắn' }).click();
    await expect(page.getByRole('button', { name: 'Xem giá & tiếp tục' })).toBeVisible();

    expect(requests).toHaveLength(2);
    expect(requests[1]?.history).toEqual(expect.arrayContaining([
      expect.objectContaining({ role: 'user', content: 'Tôi cần chỗ ở cho 2 người' }),
      expect.objectContaining({ role: 'assistant', content: 'Bạn muốn ở thời gian nào và chọn hạng phòng nào?' }),
    ]));
    expect(requests[1]?.bookingState).toEqual(expect.objectContaining({ adults: 2, children: 0 }));

    await page.getByRole('button', { name: 'Xem giá & tiếp tục' }).click();
    await expect(page).toHaveURL(/\/booking\?.*roomTypes=2%3A1.*source=chatbot/);
  });

  test('redacts sensitive browser persistence and lets the guest clear the conversation', async ({ page }) => {
    await page.route('**/backend_proxy/api/chat', async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ answer: 'Tôi đã nhận câu hỏi nhưng sẽ không lưu thông tin nhạy cảm trong trình duyệt.' }),
      });
    });

    await page.goto('/');
    await page.getByRole('button', { name: 'Mở chat hỗ trợ' }).click();
    const input = page.getByRole('textbox', { name: 'Câu hỏi cho trợ lý khách sạn' });
    const privateMessage = 'Email guest@example.com, điện thoại 0901234567, CCCD: 012345678901';

    await input.fill(privateMessage);
    await page.getByRole('button', { name: 'Gửi tin nhắn' }).click();
    await expect(page.getByText('Tôi đã nhận câu hỏi nhưng sẽ không lưu thông tin nhạy cảm trong trình duyệt.')).toBeVisible();

    await expect.poll(async () => page.evaluate((key) => sessionStorage.getItem(key), CHAT_STORAGE_KEY))
      .not.toContain('guest@example.com');
    const persisted = await page.evaluate((key) => sessionStorage.getItem(key) ?? '', CHAT_STORAGE_KEY);
    expect(persisted).not.toContain('0901234567');
    expect(persisted).not.toContain('012345678901');
    expect(persisted).toContain('[email]');

    await page.getByRole('button', { name: 'Xóa cuộc trò chuyện' }).click();
    await expect(page.getByText(privateMessage)).toHaveCount(0);
    await expect(page.getByText('Tôi đã nhận câu hỏi nhưng sẽ không lưu thông tin nhạy cảm trong trình duyệt.')).toHaveCount(0);
    await expect(page.getByRole('dialog').getByRole('log')).toContainText('Xin chào!');
    await expect.poll(async () => page.evaluate((key) => sessionStorage.getItem(key) ?? '', CHAT_STORAGE_KEY))
      .not.toContain('[email]');
  });

  test('does not append or unlock a stale request after the conversation is cleared', async ({ page }) => {
    let requestCount = 0;
    let markFirstRequestStarted: (() => void) | undefined;
    const firstRequestStarted = new Promise<void>((resolve) => {
      markFirstRequestStarted = resolve;
    });

    await page.route('**/backend_proxy/api/chat', async (route) => {
      requestCount += 1;
      if (requestCount === 1) {
        markFirstRequestStarted?.();
        await new Promise((resolve) => setTimeout(resolve, 700));
        try {
          await route.fulfill({
            status: 200,
            contentType: 'application/json',
            body: JSON.stringify({ answer: 'Phản hồi cũ không được xuất hiện.' }),
          });
        } catch {
          // The browser is expected to abort this request when the guest clears
          // the conversation. Playwright may reject fulfilling an aborted route.
        }
        return;
      }

      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ answer: 'Phản hồi mới thuộc phiên hiện tại.' }),
      });
    });

    await page.goto('/');
    await page.getByRole('button', { name: 'Mở chat hỗ trợ' }).click();
    const input = page.getByRole('textbox', { name: 'Câu hỏi cho trợ lý khách sạn' });

    await input.fill('Câu hỏi của phiên cũ');
    await page.getByRole('button', { name: 'Gửi tin nhắn' }).click();
    await firstRequestStarted;
    await page.getByRole('button', { name: 'Xóa cuộc trò chuyện' }).click();

    await input.fill('Câu hỏi của phiên mới');
    await page.getByRole('button', { name: 'Gửi tin nhắn' }).click();
    await expect(page.getByText('Phản hồi mới thuộc phiên hiện tại.')).toBeVisible();
    await page.waitForTimeout(900);

    await expect(page.getByText('Câu hỏi của phiên cũ')).toHaveCount(0);
    await expect(page.getByText('Phản hồi cũ không được xuất hiện.')).toHaveCount(0);
    await expect(page.getByText('Câu hỏi của phiên mới')).toBeVisible();
    await expect(input).toBeEnabled();
  });
});
