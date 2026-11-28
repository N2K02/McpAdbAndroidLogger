/**
 * Stable HTTPS facade for the Android app's changing Cloudflare Quick Tunnel.
 * Stores per-device tunnel routes and dedicated delegated-read keys, not OAuth
 * credentials or Logcat. The pinned primary phone remains the OAuth authority.
 *
 * Configure DEVICE_TOKEN as a Wrangler secret; never commit it to Git.
 */
const MAX_REGISTER_BODY = 2048;
const MAX_MCP_BODY = 131072;
const MAX_ROUTE_AGE_MS = 240_000; // fail closed if the Android heartbeat stops
const NO_CACHE = { "Cache-Control": "no-store", "X-Content-Type-Options": "nosniff" };

export function validQuickTunnel(value) {
  try {
    const url = new URL(value);
    return url.protocol === "https:" &&
      /^[a-z0-9-]+\.trycloudflare\.com$/i.test(url.hostname) &&
      url.pathname === "/mcp" && !url.search && !url.hash &&
      !url.username && !url.password && !url.port;
  } catch { return false; }
}

export function allowedMcpPath(path) {
  return path === "/mcp" || path === "/health" ||
    /^\/\.well-known\/oauth-(?:protected-resource(?:\/mcp)?|authorization-server)$/.test(path) ||
    /^\/oauth\/(?:authorize|token|register|approve|revoke|consent\.js)$/.test(path);
}

const error = (code, message) => new Response(message, {
  status: code, headers: { ...NO_CACHE, "Content-Type": "text/plain; charset=utf-8" },
});

export default {
  async fetch(request, env) {
    const pathname = new URL(request.url).pathname;
    if (!env.DEVICE_TOKEN || env.DEVICE_TOKEN.length < 32) {
      return error(503, "Stable relay is not provisioned");
    }
    if (pathname === "/register") {
      if (request.method !== "POST") return error(405, "POST required");
      // The device's separate high-entropy credential is used only to publish
      // the current Quick Tunnel; clients never receive it.
      if (request.headers.get("Authorization") !== "Bearer " + env.DEVICE_TOKEN) {
        return error(401, "Unauthorized");
      }
      if (Number(request.headers.get("Content-Length") || 0) > MAX_REGISTER_BODY) {
        return error(413, "Registration too large");
      }
      const raw = await request.text();
      if (raw.length > MAX_REGISTER_BODY) return error(413, "Registration too large");
      let body;
      try { body = JSON.parse(raw); } catch { return error(400, "Invalid JSON"); }
      if (!body || !validQuickTunnel(body.mcpUrl)) return error(400, "Unsupported tunnel URL");
      const route = env.MCP_ROUTE.getByName("android-phone");
      return route.fetch(new Request("https://relay.internal/register", {
        method: "POST", body: JSON.stringify({ ...body, origin: body.mcpUrl }), headers: { "Content-Type": "application/json" },
      }));
    }

    if (!allowedMcpPath(pathname)) return error(404, "Not found");
    if (!["GET", "POST"].includes(request.method)) return error(405, "Unsupported method");
    if (Number(request.headers.get("Content-Length") || 0) > MAX_MCP_BODY) {
      return error(413, "Request too large");
    }
    const route = env.MCP_ROUTE.getByName("android-phone");
    return route.fetch(request);
  },
};

const DEVICE_ID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;
const RELAY_KEY = /^[0-9a-f-]{72}$/;
const online = r => !!r && validQuickTunnel(r.url) && Number.isFinite(r.expiresAt) && Date.now() < r.expiresAt;
const json = (value, status = 200) => new Response(JSON.stringify(value), {
  status, headers: { ...NO_CACHE, "Content-Type": "application/json" },
});
const rpc = (id, result) => json({ jsonrpc: "2.0", id, result });
const toolResult = value => ({ content: [{ type: "text", text: JSON.stringify(value) }], isError: false });
const toolError = (id, message) => json({ jsonrpc: "2.0", id, error: { code: -32602, message } });
const safeText = value => typeof value === "string" ? value.replace(/[\x00-\x1f\x7f]/g, "").trim().slice(0, 80) : "";
const identity = r => ({ device_id: r.device_id, device_name: r.device_name,
  manufacturer: r.manufacturer, model: r.model, android_version: r.android_version,
  connection_status: online(r) ? "online" : "offline", last_seen: r.lastSeen });
const listTool = {
  name: "list_devices", description: "List automatically enrolled phones, including offline devices. Use device_id in subsequent calls.",
  inputSchema: { type: "object", properties: {}, additionalProperties: false },
  securitySchemes: [{ type: "oauth2", scopes: ["logcat:read"] }],
};

/** One pinned OAuth authority and separate expiring routes; no diagnostic storage. */
export class McpRoute {
  constructor(ctx) { this.ctx = ctx; }

  async fetch(request) {
    const url = new URL(request.url);
    if (url.pathname === "/register" && request.method === "POST") {
      // Only the parent Worker calls this private method after token validation.
      const body = await request.json();
      if (!validQuickTunnel(body.origin)) return error(400, "Unsupported tunnel");
      const registry = await this.ctx.storage.get("devices") || { primary: null, entries: {} };
      const legacy = await this.ctx.storage.get("origin");
      if (body.device_id === undefined) {
        if (registry.primary) return error(409, "Upgrade this phone before registering");
        await this.ctx.storage.put("origin", { url: body.origin, expiresAt: Date.now() + MAX_ROUTE_AGE_MS });
        return json({ ok: true });
      }
      if (typeof body.device_id !== "string" || !DEVICE_ID.test(body.device_id) ||
          typeof body.relay_key !== "string" || !RELAY_KEY.test(body.relay_key) ||
          (body.shared !== undefined && typeof body.shared !== "boolean")) return error(400, "Invalid device identity");
      const old = registry.entries[body.device_id];
      if (old && old.relayKey !== body.relay_key) return error(403, "Device identity conflict");
      if (!old && Object.keys(registry.entries).length >= 32) return error(409, "Device registry full");
      const now = Date.now();
      registry.entries[body.device_id] = { device_id: body.device_id,
        device_name: safeText(body.device_name) || safeText(body.model) || "Android phone",
        manufacturer: safeText(body.manufacturer), model: safeText(body.model),
        android_version: safeText(body.android_version), shared: body.shared !== false, relayKey: body.relay_key,
        url: body.origin, lastSeen: now, expiresAt: now + MAX_ROUTE_AGE_MS };
      // Adopt the existing live legacy tunnel, or the first upgraded phone
      // after the legacy lease expires. Once pinned, never elect a replacement.
      if (!registry.primary && (!legacy || legacy.url === body.origin || !online(legacy)))
        registry.primary = body.device_id;
      await this.ctx.storage.put("devices", registry);
      return json({ ok: true, primary: registry.primary === body.device_id });
    }

    if (!allowedMcpPath(url.pathname)) return error(404, "Not found");
    const registry = await this.ctx.storage.get("devices") || { primary: null, entries: {} };
    const primary = registry.primary ? registry.entries[registry.primary] : await this.ctx.storage.get("origin");
    if (!online(primary)) return error(503, "Android phone is offline or route expired");
    if (url.pathname !== "/mcp" || request.method !== "POST") return this.proxy(request, primary);
    const body = await request.arrayBuffer();
    if (body.byteLength > MAX_MCP_BODY) return error(413, "Request too large");
    let msg;
    try { msg = JSON.parse(new TextDecoder().decode(body)); } catch { return this.proxy(request, primary, body); }
    if (!msg || typeof msg !== "object" || Array.isArray(msg)) return this.proxy(request, primary, body);
    const args = msg.params?.arguments;
    const selected = args?.device_id;
    const discovery = msg.method === "tools/call" && msg.params?.name === "list_devices";
    const remote = msg.method === "tools/call" && selected !== undefined && selected !== registry.primary;
    if (discovery || remote) {
      // Authenticate on the pinned phone before revealing names, availability or
      // sending ANY request to another device. Never forward primary credentials.
      const probe = await this.proxy(request, primary, JSON.stringify({ jsonrpc: "2.0", id: 0, method: "ping" }));
      if (probe.status !== 200) return probe;
      let verified;
      try { verified = await probe.json(); } catch { return error(503, "Primary authentication unavailable"); }
      if (verified?.jsonrpc !== "2.0" || verified.id !== 0 || !verified.result || verified.error)
        return error(503, "Primary authentication unavailable");
      if (discovery) return rpc(msg.id, toolResult({ devices: Object.values(registry.entries)
        .filter(r => r.device_id === registry.primary || r.shared)
        .map(r => ({ ...identity(r), primary: r.device_id === registry.primary })) }));
      if (typeof selected !== "string" || !DEVICE_ID.test(selected)) return toolError(msg.id, "Invalid device_id");
      const target = registry.entries[selected];
      if (!target || !target.shared) return toolError(msg.id, "Device not available or not authorized for shared diagnostics");
      if (!online(target)) return toolError(msg.id, "Selected device offline; no fallback");
      const reply = await this.proxy(request, target, body, target.relayKey);
      return this.decorate(reply, msg, target);
    }
    const reply = await this.proxy(request, primary, body);
    return this.decorate(reply, msg, primary);
  }

  async decorate(reply, msg, device) {
    if (reply.status !== 200) return reply;
    if (msg.method !== "tools/list" && !(msg.method === "tools/call" && msg.params?.name === "get_device_status")) return reply;
    let data;
    try { data = await reply.clone().json(); } catch { return reply; }
    if (msg.method === "tools/list" && Array.isArray(data.result?.tools)) {
      for (const tool of data.result.tools) if (tool.inputSchema?.properties) {
        tool.inputSchema.properties.device_id = { type: "string", description: "Optional device ID from list_devices; omit for the pinned primary phone." };
      }
      if (!data.result.tools.some(t => t.name === "list_devices")) data.result.tools.push(listTool);
    } else if (msg.params?.name === "get_device_status") {
      try {
        const item = data.result.content[0];
        const status = JSON.parse(item.text);
        if (device.device_id) Object.assign(status, identity(device));
        if (Array.isArray(status.mcp_tool_names) && !status.mcp_tool_names.includes("list_devices")) {
          status.mcp_tool_names.push("list_devices"); status.mcp_tool_count = status.mcp_tool_names.length;
        }
        item.text = JSON.stringify(status);
      } catch { return reply; }
    }
    return json(data);
  }

  async proxy(request, route, suppliedBody, delegatedKey) {
    const url = new URL(request.url);
    const target = new URL(route.url);
    target.pathname = url.pathname;
    target.search = url.search;

    const headers = new Headers(request.headers);
    for (const key of ["host", "connection", "content-length", "transfer-encoding",
                       "cf-connecting-ip", "x-forwarded-for", "x-forwarded-host",
                       "x-forwarded-proto", "cookie"]) headers.delete(key);
    // Forward Authorization to the phone; it independently verifies OAuth.
    // Never cache or follow redirects during OAuth registration/consent.
    try {
      if (delegatedKey) headers.set("Authorization", "Bearer " + delegatedKey);
      const body = request.method === "POST" ? (suppliedBody ?? await request.arrayBuffer()) : undefined;
      if (typeof body === "string") headers.set("Content-Type", "application/json");
      if (body?.byteLength > MAX_MCP_BODY) return error(413, "Request too large");
      const upstream = await fetch(target, {
        method: request.method, headers, body, redirect: "manual",
        signal: AbortSignal.timeout(65000),
      });
      const outgoing = new Headers(upstream.headers);
      for (const key of ["set-cookie", "transfer-encoding", "content-length", "connection"])
        outgoing.delete(key);
      for (const [key, value] of Object.entries(NO_CACHE)) outgoing.set(key, value);
      return new Response(upstream.body, { status: upstream.status, headers: outgoing });
    } catch {
      return error(503, "Android tunnel unavailable");
    }
  }
}
