// Own a disposable SSO-enabled stack. An occupied port or an existing project is refused so
// this command cannot reconfigure a developer's shared Flow stack.
import { spawnSync } from "node:child_process";
import { dirname, resolve } from "node:path";
import { fileURLToPath } from "node:url";

const here = dirname(fileURLToPath(import.meta.url));
const e2eRoot = resolve(here, "..");
const repoRoot = resolve(e2eRoot, "..");
const appPort = process.env.SSO_E2E_APP_PORT ?? "18084";
const stubPort = process.env.SSO_E2E_STUB_PORT ?? "28090";
const baseUrl = `http://localhost:${appPort}`;
const stubUrl = `http://localhost:${stubPort}`;
const compose = [
  "compose", "-p", "flow-sso",
  "-f", "docker-compose.yaml",
  "-f", "e2e/compose.sso.yaml",
];

async function responds(url, requireSuccess = false) {
  try {
    const response = await fetch(url, { redirect: "manual", signal: AbortSignal.timeout(3_000) });
    return requireSuccess ? response.ok : response.status > 0;
  } catch {
    return false;
  }
}

async function waitFor(url, timeoutMs) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    if (await responds(url, true)) return;
    await new Promise((resolveWait) => setTimeout(resolveWait, 2_000));
  }
  throw new Error(`Timed out waiting for ${url}`);
}

function run(command, args, options = {}) {
  const result = spawnSync(command, args, { stdio: "inherit", ...options });
  if (result.error) throw result.error;
  if (result.status !== 0) throw new Error(`${command} exited with ${result.status ?? "no status"}`);
}

if (await responds(baseUrl)) {
  throw new Error(`${baseUrl} is already in use. Choose another SSO_E2E_APP_PORT.`);
}
const existing = spawnSync("docker", [...compose, "ps", "-aq"], { cwd: repoRoot, encoding: "utf8" });
if (existing.error || existing.status !== 0) {
  throw existing.error ?? new Error(existing.stderr.trim() || "Could not inspect the SSO Compose project");
}
if (existing.stdout.trim()) {
  throw new Error("The flow-sso Compose project already has containers. Stop that run before starting a new one.");
}

let started = false;
try {
  started = true;
  run("docker", [...compose, "up", "-d", "--build"], { cwd: repoRoot });
  await Promise.all([
    waitFor(`${baseUrl}/api/v1/ready`, 240_000),
    waitFor(`${stubUrl}/healthz`, 60_000),
  ]);
  run("npx", ["playwright", "test", "--config", "playwright.sso.config.ts"], {
    cwd: e2eRoot,
    env: { ...process.env, E2E_SSO: "1", E2E_BASE_URL: baseUrl },
  });
} finally {
  if (started) run("docker", [...compose, "down", "-v", "--remove-orphans"], { cwd: repoRoot });
}
