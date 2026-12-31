import AxeBuilder from '@axe-core/playwright';
import { expect, test } from '@playwright/test';

const PUBLIC_ROUTES = ['/', '/rooms', '/facilities', '/login', '/signup'];

// The CI browser job starts Next.js alone. Render real cards with local images
// and enough rows to scroll at both phone and tablet breakpoints.
test.beforeEach(async ({ page }) => {
  await page.route('**/catalog_proxy/facilities', route => route.fulfill({
    json: {
      success: true,
      data: [
        { id: 1, facilityName: 'Spa', description: 'Thư giãn sau hành trình.', imageUrl: '/media/heroes/g-1.webp' },
        { id: 2, facilityName: 'Hồ bơi', description: 'Hồ bơi ngoài trời cho khách lưu trú.', imageUrl: '/media/heroes/g-3.webp' },
        { id: 3, facilityName: 'Nhà hàng', description: 'Phục vụ bữa sáng hằng ngày.', imageUrl: '/media/heroes/g-5.webp' },
        { id: 4, facilityName: 'Sân vườn', description: 'Không gian nghỉ ngơi ngoài trời.', imageUrl: '/media/heroes/g-6.webp' },
      ],
    },
  }));
});

test.describe('public accessibility smoke', () => {
  for (const route of PUBLIC_ROUTES) {
    test(`${route} has no serious or critical WCAG violations`, async ({ page }) => {
      const response = await page.goto(route, { waitUntil: 'domcontentloaded' });
      expect(response, `No navigation response for ${route}`).not.toBeNull();
      expect(response!.status(), `Unexpected HTTP status for ${route}`).toBeLessThan(500);
      await expect(page.locator('body')).toBeVisible();
      // The catalog arrives after hydration. Scan the cards, not the loading skeleton.
      if (route === '/' || route === '/facilities') {
        const spa = page.getByRole('button').filter({ has: page.getByRole('heading', { name: 'Spa', exact: true }) });
        await expect(spa).toBeVisible();
        await expect(spa).toHaveAccessibleName(/Spa\s+Thư giãn sau hành trình\./i);
      }

      // Measure rendered colors after entry fades settle, not midway through
      // their temporary opacity. Infinite loading shimmers need not finish.
      await expect.poll(() => page.evaluate(() => document.getAnimations()
        .filter((animation) => animation.effect?.getTiming().iterations !== Infinity
          && animation.playState !== 'finished').length)).toBe(0);

      const results = await new AxeBuilder({ page })
        .withTags(['wcag2a', 'wcag2aa', 'wcag21a', 'wcag21aa'])
        .analyze();
      const blockingViolations = results.violations.filter(
        (violation) => violation.impact === 'critical' || violation.impact === 'serious',
      );
      const diagnostics = blockingViolations.map((violation) => ({
        id: violation.id,
        impact: violation.impact,
        help: violation.help,
        nodes: violation.nodes.map((node) => node.target),
      }));

      expect(blockingViolations, JSON.stringify(diagnostics, null, 2)).toEqual([]);
    });
  }
});

test('accessible names follow the language and selected check-in time', async ({ page }) => {
  await page.goto('/');
  const footer = page.getByRole('contentinfo');
  await footer.getByRole('button', { name: /^EN\s+Chuyển sang tiếng Anh$/i }).click();
  await expect(footer.getByRole('button', { name: /^VI\s+Switch to Vietnamese$/i })).toBeVisible();
  await expect(page.getByRole('banner').getByRole('link', { name: /Luxury Hotel\s+Direct Booking\s+Home/i })).toBeVisible();

  const checkIn = page.getByRole('button', { name: /^Check in.*time/i });
  await expect(checkIn).toHaveAccessibleName(/\d{2}:\d{2} (AM|PM)$/i);
  await checkIn.click();
  const minutes = page.getByRole('listbox', { name: 'Minute' });
  const nextMinute = minutes.getByRole('option', { selected: false }).first();
  const value = await nextMinute.innerText();
  await nextMinute.click();
  await page.keyboard.press('Escape');
  await expect(checkIn).toBeFocused();
  await expect(checkIn).toHaveAccessibleName(new RegExp(':' + value + ' (AM|PM)$', 'i'));
});

test('facilities labels and descriptions remain legible on the beige cards', async ({ page }) => {
  await page.goto('/facilities');
  const cards = page.locator('button.guest-media-lift').filter({ has: page.locator('p.text-sm') });
  await expect(cards.nth(1)).toBeVisible({ timeout: 15000 });
  const index = await cards.evaluateAll(nodes =>
    nodes.findIndex(card => getComputedStyle(card).backgroundColor === 'rgb(234, 226, 210)'));
  expect(index).toBeGreaterThanOrEqual(0);
  const target = cards.nth(index);
  await target.locator('p').last().scrollIntoViewIfNeeded();
  const ratios = await target.evaluate(card => {
    function luminance(rgb: string) {
      return rgb.match(/[0-9]+/g)!.slice(0, 3).reduce((sum, v, i) => {
        const c = Number(v) / 255;
        return sum + [0.2126, 0.7152, 0.0722][i] * (c <= 0.04045 ? c / 12.92 : ((c + 0.055) / 1.055) ** 2.4);
      }, 0);
    }
    const background = luminance(getComputedStyle(card).backgroundColor);
    return Array.from(card.querySelectorAll('p')).map(p =>
      (background + 0.05) / (luminance(getComputedStyle(p).color) + 0.05));
  });
  console.log('facilities contrast', ratios);
  expect(ratios.length).toBeGreaterThanOrEqual(2);
  for (const ratio of ratios) expect(ratio).toBeGreaterThanOrEqual(4.5);
});

test('back to top stays clear of the booking action on phones and tablets', async ({page},info)=>{
  await page.goto('/facilities');
  for(const width of [390,640,768,820,1024]) {
    await page.setViewportSize({width,height:1024});
    await page.locator('button.guest-media-lift').nth(1).scrollIntoViewIfNeeded();
    const top=page.getByRole('button',{name:/Lên đầu trang/});
    await expect(top).toBeVisible();
    const chat=page.getByRole('button',{name:'Mở chat hỗ trợ'});
    await expect(chat).toBeVisible();
    const visible=[top,chat];
    if(width<1024) visible.push(page.locator('.mobile-booking-safe-area a'));
    for (const button of visible) {
      await button.click({trial:true});
      const hit=await button.evaluate(el=>{
        const r=el.getBoundingClientRect();
        return el.contains(document.elementFromPoint(r.x+r.width/2,r.y+r.height/2));
      });
      expect.soft(hit,'hit target '+width+' '+await button.getAttribute('aria-label')).toBe(true);
    }
    await page.screenshot({path:info.outputPath('facilities-'+width+'.png'),animations:'disabled'});
    const booking=page.locator('.mobile-booking-safe-area a');
    if(width>=1024) await expect(booking).toBeHidden();
    else {
      await expect(booking).toBeVisible();
      const a=(await top.boundingBox())!;
      const b=(await booking.boundingBox())!;
      expect.soft(a.y+a.height<=b.y || a.x+a.width<=b.x || a.x>=b.x+b.width, 'width '+width).toBe(true);
    }
  }
});
