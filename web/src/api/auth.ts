// Auth flows — login and logout (transport in ./http, session state in ./session).

import { API_BASE, ApiError, refreshPairDetached, safeJson, timeoutSignal } from "./http";
import type { components, paths } from "./schema";
import { clearSession, getSessionSnapshot, isSessionCurrent, persistSession } from "./session";

type LoginBody = paths["/api/v1/login"]["post"]["requestBody"]["content"]["application/json"];
// Tokens, or (MFA-enabled accounts) a second-factor challenge — discriminate via isMfaChallenge.
type LoginOk = paths["/api/v1/login"]["post"]["responses"]["200"]["content"]["application/json"];
type LoginSuccess = components["schemas"]["LoginResponse"];
export type MfaChallenge = components["schemas"]["MfaChallengeResponse"];

export function isMfaChallenge(data: LoginOk): data is MfaChallenge {
  return "mfaRequired" in data;
}

export async function login(credentials: LoginBody): Promise<LoginOk> {
  const requestSession = getSessionSnapshot();
  const res = await fetch(`${API_BASE}/api/v1/login`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(credentials),
    signal: timeoutSignal(),
  });
  if (!res.ok) throw new ApiError(res.status, await safeJson(res));
  const data = (await res.json()) as LoginOk;
  // An MFA challenge carries no tokens — the session starts only after verifyMfa.
  if (!isMfaChallenge(data) && isSessionCurrent(requestSession)) persistSession(data);
  return data;
}

type MfaVerifyBody =
  paths["/api/v1/login/mfa"]["post"]["requestBody"]["content"]["application/json"];

/**
 * Second login step for MFA-enabled accounts: exchanges the challenge id + emailed 6-digit
 * code for the ordinary token pair (persisted like a login). Throws ApiError on 401
 * (invalid/expired code) or 429 (rate-limited).
 */
export async function verifyMfa(challengeId: string, code: string): Promise<LoginSuccess> {
  const requestSession = getSessionSnapshot();
  const body: MfaVerifyBody = { challengeId, code };
  const res = await fetch(`${API_BASE}/api/v1/login/mfa`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body),
    signal: timeoutSignal(),
  });
  if (!res.ok) throw new ApiError(res.status, await safeJson(res));
  const data = (await res.json()) as LoginSuccess;
  if (isSessionCurrent(requestSession)) persistSession(data);
  return data;
}

export type LoginOptions = components["schemas"]["LoginOptionsResponse"];

export async function loginOptions(): Promise<LoginOptions> {
  const res = await fetch(`${API_BASE}/api/v1/login/options`, { signal: timeoutSignal() });
  if (!res.ok) throw new ApiError(res.status, await safeJson(res));
  return (await res.json()) as LoginOptions;
}

/** An authentication response lost ownership of the browser session while it was in flight. */
export class SessionChangedError extends Error {
  constructor() {
    super("The browser session changed while sign-in was pending");
    this.name = "SessionChangedError";
  }
}

export async function exchangeSsoCode(code: string): Promise<LoginSuccess> {
  const requestSession = getSessionSnapshot();
  // The user may have finished a different sign-in in this tab or another tab while the
  // browser was at the provider. That established session wins without spending the hand-off.
  if (requestSession.token !== null) throw new SessionChangedError();
  const body: components["schemas"]["SsoExchangeRequest"] = { code };
  const res = await fetch(`${API_BASE}/api/v1/login/sso/exchange`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body),
    signal: timeoutSignal(),
  });
  if (!res.ok) throw new ApiError(res.status, await safeJson(res));
  const data = (await res.json()) as LoginSuccess;
  // Check after reading the response body too. Another tab can finish sign-in while it is streaming.
  if (!isSessionCurrent(requestSession)) throw new SessionChangedError();
  persistSession(data);
  return data;
}

const SSO_RETURN_KEY = "flow.sso.returnTo";

/** Accept a root-relative app path only. Browser URL parsing closes encoded/normalization edge cases. */
function safeAppLocation(value: unknown): string {
  if (typeof value !== "string" || !value.startsWith("/") || value.startsWith("//") || value.includes("\\")) {
    return "/";
  }
  try {
    const parsed = new URL(value, window.location.origin);
    return parsed.origin === window.location.origin ? `${parsed.pathname}${parsed.search}${parsed.hash}` : "/";
  } catch {
    return "/";
  }
}

function locationFrom(from: { pathname?: unknown; search?: unknown; hash?: unknown } | null | undefined): string {
  if (!from || typeof from.pathname !== "string") return "/";
  const search = typeof from.search === "string" && (from.search === "" || from.search.startsWith("?")) ? from.search : "";
  const hash = typeof from.hash === "string" && (from.hash === "" || from.hash.startsWith("#")) ? from.hash : "";
  return safeAppLocation(`${from.pathname}${search}${hash}`);
}

export function startSsoLogin(from?: { pathname?: unknown; search?: unknown; hash?: unknown } | null): void {
  try {
    sessionStorage.setItem(SSO_RETURN_KEY, locationFrom(from));
  } catch {
    // Blocked storage only loses the post-login return location.
  }
  window.location.assign(`${API_BASE}/api/v1/login/sso/start`);
}

export function ssoReturnLocation(consume: boolean): string {
  try {
    const saved = safeAppLocation(sessionStorage.getItem(SSO_RETURN_KEY));
    if (consume) sessionStorage.removeItem(SSO_RETURN_KEY);
    return saved;
  } catch {
    return "/";
  }
}

type PasswordResetBody =
  paths["/api/v1/password-reset"]["post"]["requestBody"]["content"]["application/json"];

/**
 * Self-service password reset REQUEST: emails a single-use link and changes nothing. Always 202 for a well-formed
 * request (no account enumeration); throws ApiError on 429 (one request per minute per address) or 503 (the
 * deployment has no outbound email or no configured reset origin, MAIL_APP_URL).
 */
export async function requestPasswordReset(email: string): Promise<void> {
  const body: PasswordResetBody = { email };
  const res = await fetch(`${API_BASE}/api/v1/password-reset`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body),
    signal: timeoutSignal(),
  });
  if (!res.ok) throw new ApiError(res.status, await safeJson(res));
}

/**
 * Completes a reset: the emailed single-use token plus the owner's chosen password. A public credential exchange, so
 * a plain fetch - never authedFetch, which would refresh or retry a session. The token goes nowhere else. Throws
 * ApiError on 401 (link invalid, expired or used), 400 (password policy) or 429.
 */
export async function confirmPasswordReset(token: string, password: string): Promise<void> {
  const body: components["schemas"]["PasswordResetConfirmRequest"] = { token, password };
  const res = await fetch(`${API_BASE}/api/v1/password-reset/confirm`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body),
    signal: timeoutSignal(),
  });
  if (!res.ok) throw new ApiError(res.status, await safeJson(res));
}

export async function logout(): Promise<void> {
  const { token, refreshToken } = getSessionSnapshot();
  // Invalidate the captured session before waiting for the best-effort server revocation. A
  // subsequent login owns a new generation and cannot be erased when this delayed call settles.
  clearSession();
  if (!token) return;
  const sendLogout = (accessToken: string, refreshBody: string | null) =>
    fetch(`${API_BASE}/api/v1/logout`, {
      method: "POST",
      headers: { Authorization: `Bearer ${accessToken}`, "Content-Type": "application/json" },
      // Include the refresh token so an explicit logout revokes it too, not just the access token.
      body: JSON.stringify({ refreshToken: refreshBody }),
      signal: timeoutSignal(),
    });
  try {
    const res = await sendLogout(token, refreshToken);
    // /logout needs a valid access token, and after idle (or a lost refresh response) the stored one has
    // expired: without this the 401 would leave the refresh token alive. Renew the pair - detached from the
    // already-cleared session - and revoke the NEW pair, whose refresh token is the live one.
    if (res.status === 401 && refreshToken) {
      const renewed = await refreshPairDetached(refreshToken);
      if (renewed) await sendLogout(renewed.token, renewed.refreshToken);
    }
  } catch {
    // Best-effort revoke: offline/timeout must not block the LOCAL sign-out — a rejected
    // fetch skipping clearSession would leave the user apparently signed in.
  }
}
