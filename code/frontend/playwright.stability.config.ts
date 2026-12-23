import { defineConfig } from '@playwright/test';
import qa from './playwright.qa.config';

// Run against a fresh compose.qa.yml volume. Keep the network/database checks from QA.
export default defineConfig({
  ...qa,
  testDir: './tests/stability',
  testMatch: /\.spec\.ts$/,
  outputDir: '../../output/playwright/stability',
  use: {
    ...qa.use,
    launchOptions: { args: ['--host-resolver-rules=MAP * ~NOTFOUND, EXCLUDE localhost, EXCLUDE 127.0.0.1'] },
  },
  webServer: {
    command: 'node node_modules/next/dist/bin/next start --hostname 127.0.0.1 --port 13000',
    url: 'http://127.0.0.1:13000',
    reuseExistingServer: false,
    env: {
      BACKEND_INTERNAL_URL: 'http://127.0.0.1:19080',
      NEXT_PUBLIC_BACKEND_URL: 'http://localhost:19080',
      NEXT_TELEMETRY_DISABLED: '1',
    },
  },
});
