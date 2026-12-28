import { defineConfig } from '@playwright/test';

export default defineConfig({
  workers: 1,
  timeout: 120_000,
  expect: { timeout: 20_000 },
  reporter: [['list'], ['html', { open: 'never' }], ['junit', { outputFile: 'test-results/admin.xml' }]],
  use: {
    browserName: 'chromium',
    locale: 'zh-CN',
    viewport: { width: 1240, height: 790 },
    colorScheme: 'light',
    serviceWorkers: 'block',
    actionTimeout: 20_000,
    screenshot: 'only-on-failure',
    launchOptions: { args: ['--force-renderer-accessibility=complete', '--enable-unsafe-swiftshader'] },
  },
});
