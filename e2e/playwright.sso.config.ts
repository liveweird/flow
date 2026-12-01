import { defineConfig, devices } from "@playwright/test";
import config from "./playwright.config";

// The SSO runner owns a disposable Compose project. The ordinary global hooks manage a
// different stack and must never run for this one focused journey.
export default defineConfig({
  ...config,
  globalSetup: undefined,
  globalTeardown: undefined,
  workers: 1,
  testMatch: "sso.spec.ts",
  projects: [{ name: "chromium", use: { ...devices["Desktop Chrome"] } }],
});
