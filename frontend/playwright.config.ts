import { defineConfig } from '@playwright/test'

export default defineConfig({
  testDir: './e2e',
  timeout: 90_000,
  expect: { timeout: 12_000 },
  fullyParallel: false,
  workers: 1,
  reporter: [['list']],
  use: {
    baseURL: process.env.E2E_BASE_URL || 'http://127.0.0.1:5173',
    channel: process.env.E2E_BROWSER_CHANNEL || 'chrome',
    headless: true,
    viewport: { width: 1440, height: 900 },
    actionTimeout: 12_000,
    trace: 'retain-on-failure',
  },
})