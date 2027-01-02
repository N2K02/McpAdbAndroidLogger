import { keyGeneration, oauthConfigured, workerOAuth, oauthState } from "./server-oauth.mjs";
import androidTools from "./tools.json" with { type: "json" };

/**
 * Stable HTTPS facade for the Android app's changing Cloudflare Quick Tunnel.
 * Stores per-device tunnel routes and dedicated delegated-read keys, not OAuth
 * credentials or Logcat. Worker OAuth is opt-in; the legacy mode is kept for migration.
 *
 * Configure DEVICE_TOKEN as a Wrangler secret; never commit it to Git.
 */
const MAX_REGISTER_BODY = 2048;
const MAX_MCP_BODY = 131072;
const CONNECTOR_RECENCY_MS = 15 * 60_000;
const CONNECTORS = ["chatgpt", "claude"];
// Fail closed if the Android heartbeat stops. The phone is told this lifetime and renews well
// before it ends; older apps renew every minute. list_devices still probes the phone itself.
export const MAX_ROUTE_AGE_MS = 30 * 60_000;
const NO_CACHE = { "Cache-Control": "no-store", "X-Content-Type-Options": "nosniff" };

export function validQuickTunnel(value) {
  try {
    const url = new URL(value);
    return url.protocol === "https:" &&
      url.hostname.length <= 253 &&
      /^(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+trycloudflare\.com$/i.test(url.hostname) &&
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
  async fetch(request, env, ctx) {
    const pathname = new URL(request.url).pathname;
    const workerMode = env.MCP_AUTH_MODE === "worker";
    if (env.MCP_AUTH_MODE && !workerMode && env.MCP_AUTH_MODE !== "legacy") return error(503, "Unknown authentication mode");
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
      return route.fetch(new Request(workerMode ? "https://relay.internal/register-worker" : "https://relay.internal/register", {
        method: "POST", body: JSON.stringify({ ...body, origin: body.mcpUrl }),
        headers: { "Content-Type": "application/json", ...(workerMode && oauthConfigured(env)
          ? { "X-Logger-Key-Generation": await keyGeneration(env.MCP_OWNER_KEY) } : {}) },
      }));
    }

    if (!allowedMcpPath(pathname)) return error(404, "Not found");
    if (!["GET", "POST"].includes(request.method)) return error(405, "Unsupported method");
    if (Number(request.headers.get("Content-Length") || 0) > MAX_MCP_BODY) {
      return error(413, "Request too large");
    }
    if (workerMode) {
      if (pathname === "/health") {
        if (request.method !== "GET") return error(405, "GET required");
        return oauthConfigured(env)
          ? json({ service: "mcp-adb-logger", status: "ok", auth: "worker" })
          : error(503, "Worker OAuth is not provisioned");
      }
      return workerOAuth(request, env, ctx);
    }
    return env.MCP_ROUTE.getByName("android-phone").fetch(request);
  },
};

const DEVICE_ID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;
const RELAY_KEY = /^[0-9a-f-]{72}$/;
const online = r => !!r && validQuickTunnel(r.url) && Number.isFinite(r.expiresAt) && Date.now() < r.expiresAt;
const json = (value, status = 200) => new Response(JSON.stringify(value), {
  status, headers: { ...NO_CACHE, "Content-Type": "application/json" },
});
const rpc = (id, result) => json({ jsonrpc: "2.0", id, result });
// People read tool answers in their AI app, so the text is indented. Clients parse it the same way.
const readable = value => JSON.stringify(value, null, 2);
const toolResult = value => ({ content: [{ type: "text", text: readable(value) }], isError: false });
const rpcError = (id, code, message) => json({ jsonrpc: "2.0", id, error: { code, message } });
const toolError = (id, message) => rpcError(id, -32602, message);
const safeText = value => typeof value === "string" ? value.replace(/[\x00-\x1f\x7f]/g, "").trim().slice(0, 80) : "";
const targetedTools = androidTools.map(tool => ({
  ...tool, inputSchema: { ...tool.inputSchema, properties: { ...tool.inputSchema.properties,
    device_id: { type: "string", description: "Required exact phone ID from list_devices. Match the phone named by the user; do not guess or fall back." },
  }, required: [...new Set([...(tool.inputSchema.required ?? []), "device_id"])] },
}));
const targetedNames = new Set(targetedTools.map(tool => tool.name));
const identity = r => ({ device_id: r.device_id, device_name: r.device_name,
  manufacturer: r.manufacturer, model: r.model, android_version: r.android_version,
  connection_status: online(r) ? "online" : "offline", last_seen: r.lastSeen });
const listTool = {
  name: "list_devices", description: "First call this tool to discover phones and verify live connectivity. Select an online phone by its exact device_id before reading logs. Offline or unreachable phones must not be substituted.",
  inputSchema: { type: "object", properties: {}, additionalProperties: false },
  securitySchemes: [{ type: "oauth2", scopes: ["logcat:read"] }],
};

/** One pinned OAuth authority and separate expiring routes; no diagnostic storage. */
export class McpRoute {
  constructor(ctx, env) { this.ctx = ctx; this.env = env; }

  async fetch(request) {
    const url = new URL(request.url);
    if (this.env?.MCP_AUTH_MODE === "worker" && url.origin === this.env.MCP_PUBLIC_ORIGIN) {
      return this.ctx.blockConcurrencyWhile(() => oauthState(request, this.env, this.ctx.storage));
    }
    const workerRegistration = url.pathname === "/register-worker";
    if ((url.pathname === "/register" || workerRegistration) && request.method === "POST") {
      // Only the parent Worker calls this private method after token validation.
      const body = await request.json();
      if (!validQuickTunnel(body.origin)) return error(400, "Unsupported tunnel");
      const registry = await this.ctx.storage.get("devices") || { primary: null, entries: {} };
      const legacy = workerRegistration ? null : await this.ctx.storage.get("origin");
      if (body.device_id === undefined) {
        if (workerRegistration) return error(409, "Upgrade Android Logger for device registration");
        if (registry.primary) return error(409, "Upgrade this phone before registering");
        await this.ctx.storage.put("origin", { url: body.origin, expiresAt: Date.now() + MAX_ROUTE_AGE_MS });
        return json({ ok: true, route_ttl_ms: MAX_ROUTE_AGE_MS });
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
      if (!workerRegistration && !registry.primary && (!legacy || legacy.url === body.origin || !online(legacy)))
        registry.primary = body.device_id;
      await this.ctx.storage.put("devices", registry);
      if (!workerRegistration) return json({ ok: true, primary: registry.primary === body.device_id, route_ttl_ms: MAX_ROUTE_AGE_MS });
      const generation = request.headers.get("X-Logger-Key-Generation");
      const active = generation ? await Promise.all(CONNECTORS.map(async connector => {
        const record = await this.ctx.storage.get("connector:" + connector);
        return record?.generation === generation && record?.expiresAt > now ? connector : null;
      })) : [];
      return json({ ok: true, auth_mode: "worker", connectors: active.filter(Boolean), route_ttl_ms: MAX_ROUTE_AGE_MS });
    }

    // Reached only through the authenticated Worker-to-Durable-Object binding, never publicly.
    if (url.pathname === "/server-rpc" && request.method === "POST") return this.serverRpc(request);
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

  async serverRpc(request) {
    const body = await request.arrayBuffer();
    if (body.byteLength > MAX_MCP_BODY) return error(413, "Request too large");
    let msg;
    try { msg = JSON.parse(new TextDecoder().decode(body)); }
    catch { return rpcError(null, -32700, "Parse error"); }
    if (msg?.jsonrpc !== "2.0" || typeof msg.method !== "string" ||
        (Object.hasOwn(msg, "id") && !(typeof msg.id === "string" || Number.isFinite(msg.id)))) {
      return rpcError(null, -32600, "Invalid request");
    }
    if (!Object.hasOwn(msg, "id")) return new Response(null, { status: 202 });
    if (["initialize", "ping", "tools/list", "tools/call"].includes(msg.method)) {
      const connector = request.headers.get("X-Logger-Connector");
      const generation = request.headers.get("X-Logger-Key-Generation");
      const expiresAt = Math.min(Date.now() + CONNECTOR_RECENCY_MS,
        Number(request.headers.get("X-Logger-Token-Expiry")) * 1000);
      if (CONNECTORS.includes(connector) && generation && Number.isFinite(expiresAt) && expiresAt > Date.now()) {
        const key = "connector:" + connector;
        const prior = await this.ctx.storage.get(key);
        // Do not rewrite the marker for every call made by an already-active connector.
        if (prior?.generation !== generation || (prior?.expiresAt ?? 0) + 60_000 < expiresAt) {
          await this.ctx.storage.put(key, { generation, expiresAt });
        }
      }
    }
    if (msg.method === "initialize") return rpc(msg.id, {
      protocolVersion: ["2025-03-26", "2025-06-18", "2025-11-25"].includes(msg.params?.protocolVersion)
        ? msg.params.protocolVersion : "2025-11-25",
      capabilities: { tools: { listChanged: false } },
      serverInfo: { name: "MCP ADB Android Logger", version: "worker-oauth-1" },
    });
    if (msg.method === "ping") return rpc(msg.id, {});
    if (msg.method === "tools/list") return rpc(msg.id, { tools: [listTool, ...targetedTools] });
    if (msg.method !== "tools/call") return rpcError(msg.id, -32601, "Method not found");

    const registry = await this.ctx.storage.get("devices") || { entries: {} };
    if (msg.params?.name === "list_devices") {
      const devices = Object.values(registry.entries).filter(r => r.shared);
      const results = [];
      // Bounded concurrent probes: do not report a stale heartbeat as a live phone.
      for (let offset = 0; offset < devices.length; offset += 6) {
        results.push(...await Promise.all(devices.slice(offset, offset + 6).map(async device => {
          const data = identity(device);
          if (!online(device)) return { ...data, connection_verified: false };
          const probe = { jsonrpc: "2.0", id: "device-probe", method: "tools/call",
            params: { name: "get_device_status", arguments: { device_id: device.device_id } } };
          const status = await this.phoneRpc(device, probe, 3500);
          if (!status || !status.result || status.result.isError) return { ...data, connection_status: "unreachable", connection_verified: false };
          const payload = JSON.parse(status.result.content[0].text);
          return { ...data, connection_verified: true,
            diagnostics_ready: payload.on_demand_health_ready === true };
        })));
      }
      return rpc(msg.id, toolResult({ devices: results }));
    }
    if (!targetedNames.has(msg.params?.name)) return toolError(msg.id, "Unknown diagnostic tool");
    const selected = msg.params?.arguments?.device_id;
    if (typeof selected !== "string" || !DEVICE_ID.test(selected)) {
      return toolError(msg.id, "Select a phone from list_devices and supply its exact device_id");
    }
    const target = registry.entries[selected];
    if (!target || !target.shared) return toolError(msg.id, "Device not available or not authorized for shared diagnostics");
    if (!online(target)) return toolError(msg.id, "Selected device offline; no fallback");

    const principal = request.headers.get("X-Logger-UI-Principal");
    const result = await this.phoneRpc(target, msg, 65000, principal);
    if (!result) return toolError(msg.id, "Selected device diagnostic unavailable or identity could not be verified; no fallback");
    return this.decorate(json(result), msg, target);
  }

  async phoneRpc(target, msg, timeoutMs = 65000, principal = null) {
    const upstream = new Request("https://relay.internal/mcp", { method: "POST", headers: {
      "Content-Type": "application/json", Accept: "application/json, text/event-stream",
    } });
    try {
      const response = await this.proxy(upstream, target, new TextEncoder().encode(JSON.stringify(msg)), target.relayKey, timeoutMs, principal);
      if (response.status !== 200) return null;
      const reply = await response.json();
      if (reply?.jsonrpc !== "2.0" || reply.id !== msg.id) return null;
      // A protocol rejection is not an identity-verified result. Report only
      // fixed error codes from the authenticated selected route, never raw text.
      if (reply.error) {
        if (reply.error.code === -32602) return { jsonrpc: "2.0", id: msg.id,
          error: { code: -32602, message: "Selected phone rejected tool arguments or deployment policy; no fallback" } };
        return null;
      }
      if (!Array.isArray(reply.result?.content)) return null;
      const item = reply.result.content[0];
      if (item?.type !== "text" || typeof item.text !== "string") return null;
      const payload = JSON.parse(item.text);
      if (!payload || typeof payload !== "object" || Array.isArray(payload) ||
          payload.device_id !== target.device_id) return null;
      // Preserve the diagnostic output and error status, but bind its attribution to the verified route.
      item.text = readable({ ...payload, ...identity(target), connection_verified: true });
      return reply;
    } catch { return null; }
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
        item.text = readable(status);
      } catch { return reply; }
    }
    return json(data);
  }

  async proxy(request, route, suppliedBody, delegatedKey, timeoutMs = 65000, principal = null) {
    const url = new URL(request.url);
    const target = new URL(route.url);
    target.pathname = url.pathname;
    target.search = url.search;

    const headers = new Headers(request.headers);
    for (const key of ["host", "connection", "content-length", "transfer-encoding",
                       "cf-connecting-ip", "x-forwarded-for", "x-forwarded-host",
                       "x-forwarded-proto", "cookie", "x-logger-ui-principal"]) headers.delete(key);
    // Forward Authorization to the phone; it independently verifies OAuth.
    // Never cache or follow redirects during OAuth registration/consent.
    try {
      if (delegatedKey) headers.set("Authorization", "Bearer " + delegatedKey);
      if (delegatedKey && typeof principal === "string" && /^[0-9a-f]{64}$/.test(principal)) headers.set("X-Logger-UI-Principal",principal);
      const body = request.method === "POST" ? (suppliedBody ?? await request.arrayBuffer()) : undefined;
      if (typeof body === "string") headers.set("Content-Type", "application/json");
      if (body?.byteLength > MAX_MCP_BODY) return error(413, "Request too large");
      const upstream = await fetch(target, {
        method: request.method, headers, body, redirect: "manual",
        signal: AbortSignal.timeout(timeoutMs),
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
