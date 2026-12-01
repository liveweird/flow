// Test-only OIDC provider for the disposable SSO E2E stack. It trusts the identity typed into
// its form. Logs include only method and path, never query parameters, codes or tokens.
import { createServer } from "node:http";
import { createHash, generateKeyPairSync, randomBytes, sign, timingSafeEqual } from "node:crypto";
import { URL, URLSearchParams } from "node:url";

const PORT = Number(process.env.STUB_IDP_PORT ?? 18090);
const ISSUER = withoutTrailingSlashes(process.env.STUB_IDP_ISSUER ?? "http://stub-idp:18090");
const PUBLIC_URL = withoutTrailingSlashes(process.env.STUB_IDP_PUBLIC_URL ?? "http://localhost:18090");
const CLIENT_ID = process.env.STUB_IDP_CLIENT_ID ?? "flow-e2e";
const CLIENT_SECRET = process.env.STUB_IDP_CLIENT_SECRET ?? "e2e-only-not-a-secret";
const REDIRECT_URI = process.env.STUB_IDP_REDIRECT_URI ?? "http://localhost:18084/api/v1/login/sso/callback";
const CODE_TTL_MS = 5 * 60 * 1000;
const TOKEN_TTL_SECONDS = 300;

const { privateKey, publicKey } = generateKeyPairSync("rsa", { modulusLength: 2048 });
const KID = randomBytes(8).toString("hex");
const JWK = { kty: "RSA", use: "sig", alg: "RS256", kid: KID, ...publicKey.export({ format: "jwk" }) };
const codes = new Map();
const CARRIED = [
  "client_id", "redirect_uri", "state", "nonce", "code_challenge", "code_challenge_method", "response_type", "scope",
];

const b64url = (input) => Buffer.from(input).toString("base64url");

function withoutTrailingSlashes(value) {
  let end = value.length;
  while (end > 0 && value[end - 1] === "/") end -= 1;
  return value.slice(0, end);
}

function safeEqual(a, b) {
  const left = Buffer.from(String(a));
  const right = Buffer.from(String(b));
  return left.length === right.length && timingSafeEqual(left, right);
}

function escapeHtml(value) {
  return String(value).replace(/[&<>"']/g, (character) => ({
    "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;",
  })[character]);
}

function json(response, status, body, extra = {}) {
  response.writeHead(status, { "Content-Type": "application/json", "Cache-Control": "no-store", ...extra });
  response.end(JSON.stringify(body));
}

function html(response, status, body) {
  response.writeHead(status, { "Content-Type": "text/html; charset=utf-8", "Cache-Control": "no-store" });
  response.end(body);
}

function redirect(response, location) {
  response.writeHead(302, { Location: location, "Cache-Control": "no-store" });
  response.end();
}

function readBody(request) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let size = 0;
    request.on("data", (chunk) => {
      size += chunk.length;
      if (size > 64 * 1024) {
        reject(new Error("body too large"));
        request.destroy();
      } else {
        chunks.push(chunk);
      }
    });
    request.on("end", () => resolve(Buffer.concat(chunks).toString("utf8")));
    request.on("error", reject);
  });
}

function authorizeProblem(parameters) {
  if (parameters.get("client_id") !== CLIENT_ID) return "unknown client_id";
  if (parameters.get("redirect_uri") !== REDIRECT_URI) return "redirect_uri is not registered";
  if (parameters.get("response_type") !== "code") return "response_type must be code";
  if (parameters.get("code_challenge_method") !== "S256" || !parameters.get("code_challenge")) return "PKCE S256 is required";
  return null;
}

function authorizePage(parameters) {
  const hidden = CARRIED.map((key) =>
    `<input type="hidden" name="${key}" value="${escapeHtml(parameters.get(key) ?? "")}">`).join("\n");
  return `<!doctype html>
<html lang="en"><head><meta charset="utf-8"><title>Stub identity provider</title></head>
<body><main><h1>Stub identity provider</h1><p>Test-only sign-in.</p>
<form method="get" action="/authorize/complete">${hidden}
<p><label>Email <input type="email" name="email" value="sso-user@flow.local" required></label></p>
<p><label>Name <input type="text" name="name" value="SSO User"></label></p>
<p><button type="submit" name="action" value="continue">Continue</button>
<button type="submit" name="action" value="cancel" formnovalidate>Cancel</button></p>
</form></main></body></html>`;
}

function issueCode(parameters, email, name) {
  const target = new URL(parameters.get("redirect_uri"));
  target.searchParams.set("state", parameters.get("state") ?? "");
  const code = randomBytes(24).toString("base64url");
  codes.set(code, {
    email,
    name,
    nonce: parameters.get("nonce") ?? "",
    challenge: parameters.get("code_challenge"),
    expires: Date.now() + CODE_TTL_MS,
  });
  target.searchParams.set("code", code);
  return target.toString();
}

function handleAuthorize(response, url) {
  const problem = authorizeProblem(url.searchParams);
  if (problem) return html(response, 400, `<!doctype html><title>Bad request</title><p>${escapeHtml(problem)}</p>`);
  return html(response, 200, authorizePage(url.searchParams));
}

function handleComplete(response, url) {
  const parameters = url.searchParams;
  const problem = authorizeProblem(parameters);
  if (problem) return html(response, 400, `<!doctype html><title>Bad request</title><p>${escapeHtml(problem)}</p>`);
  if (parameters.get("action") !== "continue") {
    const target = new URL(REDIRECT_URI);
    target.searchParams.set("state", parameters.get("state") ?? "");
    target.searchParams.set("error", "access_denied");
    return redirect(response, target.toString());
  }
  return redirect(response, issueCode(parameters, (parameters.get("email") ?? "").trim(), (parameters.get("name") ?? "").trim()));
}

function basicCredentials(request) {
  const header = request.headers.authorization ?? "";
  if (!header.startsWith("Basic ")) return null;
  const decoded = Buffer.from(header.slice(6), "base64").toString("utf8");
  const colon = decoded.indexOf(":");
  if (colon < 0) return null;
  try {
    return {
      id: decodeURIComponent(decoded.slice(0, colon).replace(/\+/g, "%20")),
      secret: decodeURIComponent(decoded.slice(colon + 1).replace(/\+/g, "%20")),
    };
  } catch {
    return null;
  }
}

function signIdToken(claims) {
  const header = b64url(JSON.stringify({ alg: "RS256", kid: KID, typ: "JWT" }));
  const payload = b64url(JSON.stringify(claims));
  const signature = sign("RSA-SHA256", Buffer.from(`${header}.${payload}`), privateKey);
  return `${header}.${payload}.${b64url(signature)}`;
}

async function handleToken(request, response) {
  const credentials = basicCredentials(request);
  if (!credentials || !safeEqual(credentials.id, CLIENT_ID) || !safeEqual(credentials.secret, CLIENT_SECRET)) {
    return json(response, 401, { error: "invalid_client" }, { "WWW-Authenticate": 'Basic realm="stub-idp"' });
  }
  const form = new URLSearchParams(await readBody(request));
  const code = form.get("code") ?? "";
  const entry = codes.get(code);
  codes.delete(code);
  const challenge = createHash("sha256").update(form.get("code_verifier") ?? "").digest("base64url");
  const valid = form.get("grant_type") === "authorization_code" && entry && entry.expires > Date.now() &&
    form.get("redirect_uri") === REDIRECT_URI && safeEqual(challenge, entry.challenge);
  if (!valid) return json(response, 400, { error: "invalid_grant" });

  const now = Math.floor(Date.now() / 1000);
  const subject = createHash("sha256").update(entry.email.toLowerCase()).digest("hex");
  const idToken = signIdToken({
    iss: ISSUER, aud: CLIENT_ID, azp: CLIENT_ID, sub: `stub|${subject}`,
    email: entry.email, email_verified: true, name: entry.name, nonce: entry.nonce,
    iat: now, exp: now + TOKEN_TTL_SECONDS,
  });
  return json(response, 200, {
    access_token: randomBytes(16).toString("base64url"), token_type: "Bearer",
    expires_in: TOKEN_TTL_SECONDS, id_token: idToken,
  });
}

const server = createServer(async (request, response) => {
  const url = new URL(request.url ?? "/", PUBLIC_URL);
  console.log(`${request.method} ${url.pathname}`);
  try {
    if (request.method === "GET" && url.pathname === "/.well-known/openid-configuration") {
      return json(response, 200, {
        issuer: ISSUER,
        authorization_endpoint: `${PUBLIC_URL}/authorize`,
        token_endpoint: `${ISSUER}/token`,
        jwks_uri: `${ISSUER}/jwks`,
        response_types_supported: ["code"],
        subject_types_supported: ["public"],
        id_token_signing_alg_values_supported: ["RS256"],
        code_challenge_methods_supported: ["S256"],
        token_endpoint_auth_methods_supported: ["client_secret_basic"],
      });
    }
    if (request.method === "GET" && url.pathname === "/authorize") return handleAuthorize(response, url);
    if (request.method === "GET" && url.pathname === "/authorize/complete") return handleComplete(response, url);
    if (request.method === "POST" && url.pathname === "/token") return await handleToken(request, response);
    if (request.method === "GET" && url.pathname === "/jwks") return json(response, 200, { keys: [JWK] });
    if (request.method === "GET" && url.pathname === "/healthz") return json(response, 200, { status: "ok" });
    return json(response, 404, { error: "not_found" });
  } catch {
    return json(response, 500, { error: "server_error" });
  }
});

setInterval(() => {
  const now = Date.now();
  for (const [code, entry] of codes) if (entry.expires <= now) codes.delete(code);
}, 60_000).unref();

server.listen(PORT, "0.0.0.0", () => console.log(`stub-idp listening on ${PORT}`));
