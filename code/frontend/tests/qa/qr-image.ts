import type { Page } from '@playwright/test';
import { requireIsolation } from './require-isolation';

// Keep the original src, amount and description available for assertions.
// No test account details should leave the isolated browser.
export async function isolateQrImage(page: Page) {
  requireIsolation();
  await page.route(url => url.origin === 'https://vietqr.app' && url.pathname === '/img', route => {
    if (route.request().resourceType() !== 'image') return route.abort();
    return route.fulfill({
      status: 200,
      contentType: 'image/svg+xml',
      body: '<svg xmlns="http://www.w3.org/2000/svg" width="80" height="80"><text x="15" y="42">QA</text></svg>',
    });
  });
}
