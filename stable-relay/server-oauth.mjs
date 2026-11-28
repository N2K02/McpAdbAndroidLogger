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
      return new Response(`<!doctype html><html lang="en"><meta charset="utf-8">
<title>Approve Logger access</title><h1>Approve Logger access</h1>
<p><strong>${escapeHtml(details.clientName)}</strong> is requesting read-only Android diagnostics
(${SCOPE}) on enrolled devices. The authorization will be sent to
<strong>${escapeHtml(details.redirectHost)}</strong>.</p>
<p>This client supplied its own display name. Continue only if you started this connection and recognize the destination.${details.redirectIsLoopback ? " The destination is a local app." : ""}</p>
<form method="post" action="/oauth/authorize">
<input type="hidden" name="handle" value="${escapeHtml(consent.handle)}">
<label>Logger owner sign-in key <input name="owner_key" type="password" maxlength="128" autocomplete="current-password"></label>
<button name="decision" value="approve">Allow</button>
<button name="decision" value="deny">Deny</button>
</form></html>`, { headers });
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
        return new URL(req.url).pathname === "/oauth/authorize" ? authorize(req, bindings) : response(404, "Not found");
      },
    },
  });
  return provider.fetch(request, env, ctx);
}
