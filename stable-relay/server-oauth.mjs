import { OAuthProvider, AuthorizationError, OAuthError, insufficientScope } from "@cloudflare/workers-oauth-provider";

const SCOPE = "logcat:read";
const SECURITY = {
  "Cache-Control": "no-store",
  "Content-Security-Policy": "default-src 'none'; form-action 'self'; frame-ancestors 'none'; base-uri 'none'",
  "Referrer-Policy": "no-referrer",
  "X-Content-Type-Options": "nosniff",
  "X-Frame-Options": "DENY",
};
const MAX_OAUTH_BODY = 16_384;
// Match the previously working Android consent page.
const CONSENT_SCRIPT = "(function () {\n  'use strict';\n  const form = document.getElementById('approval-form');\n  const key = document.getElementById('access-key');\n  const button = document.getElementById('approve-button');\n  if (!form || !key || !button) return;\n  let submitted = false;\n  function focusApprove() {\n    if (!key.value.trim()) return;\n    key.blur();\n    try { button.focus({ preventScroll: true }); }\n    catch (_) { button.focus(); }\n  }\n  key.addEventListener('paste', function () {\n    setTimeout(focusApprove, 0);\n  });\n  key.addEventListener('input', function (event) {\n    if (event.inputType === 'insertFromPaste') focusApprove();\n  });\n  form.addEventListener('submit', function (event) {\n    if (submitted) { event.preventDefault(); return; }\n    if (!form.reportValidity()) { event.preventDefault(); return; }\n    submitted = true;\n    button.disabled = true;\n    button.textContent = 'Approving…';\n  });\n})();";
const escapeHtml = value => String(value).replace(/[&<>"']/g, c => `&#${c.charCodeAt(0)};`);
const response = (status, message) => new Response(message, {
  status, headers: { ...SECURITY, "Content-Type": "text/plain; charset=utf-8" },
});

export function oauthConfigured(env) {
  if (!env.OAUTH_KV || !/^[A-Za-z0-9_-]{43,128}$/.test(env.MCP_OWNER_KEY ?? "") ||
      env.MCP_OWNER_KEY === env.DEVICE_TOKEN) return false;
  try {
    const url = new URL(env.MCP_PUBLIC_ORIGIN);
    return url.protocol === "https:" && env.MCP_PUBLIC_ORIGIN === url.origin;
  } catch { return false; }
}

export async function keyGeneration(key) {
  const bytes = new TextEncoder().encode("logger-owner-key-generation:" + key);
  return Array.from(new Uint8Array(await crypto.subtle.digest("SHA-256", bytes)), byte => byte.toString(16).padStart(2, "0")).join("");
}

export function connectorForCallback(callback) {
  try {
    const url = new URL(callback);
    if (url.protocol !== "https:" || url.username || url.password || url.port) return null;
    if (["chatgpt.com", "chat.openai.com"].includes(url.hostname) &&
        (url.pathname === "/connector_platform_oauth_redirect" || /^\/connector\/oauth\/[A-Za-z0-9_-]+$/.test(url.pathname))) return "chatgpt";
    if (url.hostname === "claude.ai" && url.pathname === "/api/mcp/auth_callback") return "claude";
    return null;
  } catch { return null; }
}

async function ownerKeyMatches(input, expected) {
  if (typeof input !== "string" || !/^[A-Za-z0-9_-]{43,128}$/.test(input)) return false;
  const hash = key => crypto.subtle.digest("SHA-256", new TextEncoder().encode(key));
  const [a, b] = await Promise.all([hash(input), hash(expected)]);
  return crypto.subtle.timingSafeEqual(a, b);
}

async function authorize(request, env) {
  const oauth = env.OAUTH_PROVIDER;
  try {
    if (request.method === "GET") {
      const auth = await oauth.parseAuthRequest(request);
      // Require S256 even for confidential clients. No client approval is remembered.
      if (auth.codeChallengeMethod !== "S256" || !auth.codeChallenge) return response(400, "S256 PKCE required");
      const details = await oauth.describeConsent(auth);
      const consent = await oauth.beginConsent(auth);
      const headers = consent.headers;
      for (const [key, value] of Object.entries(SECURITY)) headers.set(key, value);
      headers.set("Content-Type", "text/html; charset=utf-8");
      // Match the legacy Android consent page: no-referrer can cause Chrome
      // to send Origin: null even for a same-origin form POST. Keep only
      // the origin, never the OAuth query string, and retain strict POST checks.
      headers.set("Referrer-Policy", "strict-origin");
      // The same registered callback must be allowed for the browser's form redirect.
      // Only same-origin consent JS and nonce-scoped styling are allowed.
      const callback = new URL(auth.redirectUri);
      if (!["https:", "http:"].includes(callback.protocol) || callback.username || callback.password ||
          !/^[A-Za-z0-9.\[\]:-]+$/.test(callback.hostname)) return response(400, "Invalid callback");
      const nonce = crypto.randomUUID();
      headers.set("Content-Security-Policy",
        "default-src 'none'; script-src 'self'; style-src 'nonce-" + nonce + "'; form-action 'self' " +
        callback.origin + "; frame-ancestors 'none'; base-uri 'none'");
      return new Response(`<!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>MCP authorization</title><style nonce="${nonce}">body{font-family:system-ui;background:#111827;color:#f9fafb;max-width:440px;margin:5vh auto;padding:24px}input,button{font-size:1rem;padding:12px;border-radius:8px;width:100%;box-sizing:border-box;margin-top:12px}button{background:#4f46e5;color:white;border:0}button:disabled{opacity:.65}p{line-height:1.5}</style><script src="/oauth/consent.js" defer></script></head><body><h2>Authorize ${escapeHtml(details.clientName)}</h2><p>Requesting callback domain: <strong>${escapeHtml(details.redirectHost)}</strong>. Grant this agent read-only access to Android diagnostic logs. Check the callback domain before approving. The agent does not receive your existing key.</p><form id="approval-form" method="post" action="/oauth/authorize"><input type="hidden" name="handle" value="${escapeHtml(consent.handle)}"><input type="hidden" name="decision" value="approve"><input id="access-key" type="password" name="owner_key" maxlength="128" autocomplete="off" required aria-label="MCP access key"><button id="approve-button" type="submit">Approve access</button></form><p>Approval grants diagnostic reading, never shell commands.</p></body></html>`, { headers });
    }
    if (request.method !== "POST") return response(405, "GET or POST required");
    if (request.headers.get("Origin") !== env.MCP_PUBLIC_ORIGIN) return response(403, "Untrusted origin");
    if (request.headers.get("Content-Type")?.split(";", 1)[0] !== "application/x-www-form-urlencoded") {
      return response(415, "Unsupported consent form");
    }
    const form = new URLSearchParams(await request.text());
    const handle = form.get("handle");
    if (!handle) return response(400, "Restart sign-in");
    if (form.get("decision") === "deny") {
      const denied = await oauth.denyConsent(request, handle);
      return new Response(null, { status: 302, headers: denied.headers });
    }
    if (form.get("decision") !== "approve" || !await ownerKeyMatches(form.get("owner_key"), env.MCP_OWNER_KEY)) {
      return response(403, "Sign-in not approved. Restart sign-in and check the Logger owner key.");
    }
    const approved = await oauth.approveConsent(request, handle, { scope: [SCOPE] });
    const grant = await oauth.completeAuthorization({
      request: approved.request, userId: "logger-owner", metadata: {},
      scope: [SCOPE], props: { role: "logger-owner", generation: await keyGeneration(env.MCP_OWNER_KEY),
        connector: connectorForCallback(approved.request.redirectUri) },
    });
    approved.headers.set("Location", grant.redirectTo);
    return new Response(null, { status: 302, headers: approved.headers });
  } catch (err) {
    if (err instanceof AuthorizationError && err.redirectTo) return Response.redirect(err.redirectTo, 302);
    if (err instanceof AuthorizationError) return response(400, "Invalid or expired authorization request; restart sign-in");
    return response(503, "Authorization temporarily unavailable");
  }
}

export async function workerOAuth(request, env, ctx) {
  const url = new URL(request.url);
  if (!oauthConfigured(env)) return response(503, "Worker OAuth is not provisioned");
  if (url.origin !== env.MCP_PUBLIC_ORIGIN) return response(421, "Use the configured MCP server address");
  // Enforce actual bytes even on chunked bodies, before the OAuth library or the relay parses them.
  if (request.method === "POST") {
    const limit = url.pathname === "/mcp" ? 131_072 : MAX_OAUTH_BODY;
    if (Number(request.headers.get("Content-Length") || 0) > limit) return response(413, "Request too large");
    const reader = request.body?.getReader();
    const parts = [];
    let size = 0;
    if (reader) {
      for (;;) {
        const { done, value } = await reader.read();
        if (done) break;
        size += value.length;
        if (size > limit) {
          await reader.cancel();
          return response(413, "Request too large");
        }
        parts.push(value);
      }
    }
    request = new Request(request, { body: new Blob(parts) });
  }
  const provider = new OAuthProvider({
    apiRoute: "/mcp",
    resourceMetadata: { resource: env.MCP_PUBLIC_ORIGIN + "/mcp", authorization_servers: [env.MCP_PUBLIC_ORIGIN] },
    authorizeEndpoint: "/oauth/authorize", tokenEndpoint: "/oauth/token", clientRegistrationEndpoint: "/oauth/register",
    scopesSupported: [SCOPE], requiredScopes: [SCOPE],
    async tokenExchangeCallback({ props, env: bindings }) {
      if (props?.role !== "logger-owner" || props.generation !== await keyGeneration(bindings.MCP_OWNER_KEY)) {
        throw new OAuthError("invalid_grant", { description: "Logger owner key changed; reconnect" });
      }
    },
    apiHandler: {
      async fetch(req, bindings, authCtx) {
        if (!authCtx.auth?.scope?.includes(SCOPE)) return insufficientScope(authCtx.auth, [SCOPE]);
        if (authCtx.props?.role !== "logger-owner" ||
            authCtx.props.generation !== await keyGeneration(bindings.MCP_OWNER_KEY)) {
          return new Response("Reconnect the Logger connector", { status: 401, headers: {
            ...SECURITY, "WWW-Authenticate": `Bearer error="invalid_token", resource_metadata="${bindings.MCP_PUBLIC_ORIGIN}/.well-known/oauth-protected-resource/mcp", scope="${SCOPE}"`,
          } });
        }
        const origin = req.headers.get("Origin");
        if (origin && ![bindings.MCP_PUBLIC_ORIGIN, "https://chatgpt.com", "https://chat.openai.com", "https://claude.ai"].includes(origin)) {
          return response(403, "Untrusted origin");
        }
        if (req.method !== "POST") return response(405, "Use Streamable HTTP POST");
        // Strip public credentials and headers at the authenticated boundary.
        return bindings.MCP_ROUTE.getByName("android-phone").fetch(new Request("https://relay.internal/server-rpc", {
          method: "POST", body: await req.arrayBuffer(),
          headers: authCtx.props.connector ? {
            "X-Logger-Connector": authCtx.props.connector,
            "X-Logger-Key-Generation": authCtx.props.generation,
            "X-Logger-Token-Expiry": String(authCtx.auth.expiresAt ?? 0),
          } : {},
        }));
      },
    },
    defaultHandler: {
      fetch(req, bindings) {
        const path = new URL(req.url).pathname;
        if (path === "/oauth/consent.js" && req.method === "GET") {
          return new Response(CONSENT_SCRIPT, { headers: {
            ...SECURITY, "Content-Type": "application/javascript; charset=utf-8",
          } });
        }
        return path === "/oauth/authorize" ? authorize(req, bindings) : response(404, "Not found");
      },
    },
  });
  return provider.fetch(request, env, ctx);
}
