import { defineConfig } from '@playwright/test';
import qa from './playwright.qa.config';

// Dedicated local Compose database only. The test stops its verified QA backend.
export default defineConfig({
  ...qa,
  testDir: './tests/crash',
  testMatch: /webhook-restart\.spec\.ts$/,
  webServer: undefined,
  retries: 0,
});
