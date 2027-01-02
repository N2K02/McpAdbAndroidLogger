import test from "node:test";
import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import relay, { McpRoute } from "./worker.mjs";

const origin = "https://logger-preview.example.com";
const callback = "https://connector.example.com/oauth/callback";
const ownerKey = "a".repeat(43);
const deviceKey = "b".repeat(43);
const verifier = "v".repeat(64);
const challenge = createHash("sha256").update(verifier).digest("base64url");
const idA = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa";
const idB = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb";
const formHeaders = { "Content-Type": "application/x-www-form-urlencoded", Origin: origin };
const fetchContext = { waitUntil() {}, passThroughOnException() {} };

function makeKV() {
  const records = new Map();
  return {
    async get(key, options) {
      const value = records.get(key)?.value ?? null;
      return value && options?.type === "json" ? JSON.parse(value) : value;
    },
    async put(key, value, options = {}) { records.set(key, { value, ...options }); },
    async delete(key) { records.delete(key); },
    async list({ prefix = "" } = {}) {
      return { list_complete: true, keys: [...records].filter(([key]) => key.startsWith(prefix))
        .map(([name, item]) => ({ name, metadata: item.metadata })) };
    },
  };
}

function fixture() {
  const states = new Map();
  const env = { MCP_AUTH_MODE: "worker", DEVICE_TOKEN: deviceKey, MCP_OWNER_KEY: ownerKey, MCP_PUBLIC_ORIGIN: origin };
  let serial = Promise.resolve();
  const obj = new McpRoute({ blockConcurrencyWhile: fn => {
    const next = serial.then(fn); serial = next.catch(() => {}); return next;
  }, storage: {
    get: async key => structuredClone(states.get(key)),
    put: async (key, value) => { states.set(key, structuredClone(value)); },
  } }, env);
  env.MCP_ROUTE = { getByName: () => obj };
  const call = (path, init) => relay.fetch(new Request(origin + path, init), env, fetchContext);
  const json = (path, body, token) => call(path, {
    method: "POST", headers: { "Content-Type": "application/json", ...(token ? { Authorization: "Bearer " + token } : {}) },
    body: JSON.stringify(body),
  });
  const register = (device_id, model, host, relay_key) =>
    json("/register", { device_id, model, relay_key, mcpUrl: "https://" + host + ".trycloudflare.com/mcp" }, deviceKey);
  const rpc = (method, token, params) => json("/mcp", { jsonrpc: "2.0", id: 1, method, params }, token);
  const tool = (name, args, token) => rpc("tools/call", token, { name, arguments: args });
  return { states, env, call, json, register, rpc, tool };
}

async function begin(f, redirectUri = callback) {
  const registered = await f.json("/oauth/register", {
    client_name: '<img src=x onerror=alert(1)>',
    redirect_uris: [redirectUri],
    token_endpoint_auth_method: "none",
    grant_types: ["authorization_code", "refresh_token"],
    response_types: ["code"],
  });
  assert.equal(registered.status, 201);
  const client = await registered.json();
  const query = new URLSearchParams({
    client_id: client.client_id, response_type: "code", redirect_uri: redirectUri,
    code_challenge: challenge, code_challenge_method: "S256", scope: "logcat:read",
    resource: origin + "/mcp", state: "connector-state",
  });
  const page = await f.call("/oauth/authorize?" + query);
  assert.equal(page.status, 200);
  const html = await page.text();
  assert.doesNotMatch(html, /<img/);
  assert.ok(html.includes("<b>" + new URL(redirectUri).hostname + "</b>"));
  const csp = page.headers.get("Content-Security-Policy");
  assert.match(csp, /frame-ancestors 'none'/);
  assert.ok(csp.includes("form-action 'self' " + new URL(redirectUri).origin + ";"));
  assert.doesNotMatch(csp, /unsafe-inline/);
  assert.match(csp, /script-src 'self'/);
  const nonce = csp.match(/style-src 'nonce-([^']+)'/)?.[1];
  assert.ok(nonce && html.includes('<style nonce="' + nonce + '">'));
  assert.match(html, /name="viewport"/);
  assert.match(html, /background:#111827/);
  assert.match(html, /background:#4f46e5/);
  assert.match(html, /<title>MCP authorization<\/title>/);
  assert.match(html, /type="password" name="key"/);
  assert.match(html, /id="approve-button" type="submit">Approve access/);
  assert.match(html, /autocomplete="off"/);
  assert.doesNotMatch(html, /Deny access|value="deny"/);
  assert.equal(page.headers.get("Referrer-Policy"), "strict-origin");
  assert.match(html, /never shell commands/);
  assert.match(html, /<script src="\/oauth\/consent\.js" defer><\/script>/);
  const js = await f.call("/oauth/consent.js");
  assert.equal(js.status, 200);
  assert.match(js.headers.get("Content-Type"), /application\/javascript/);
  assert.equal(js.headers.get("Referrer-Policy"), "no-referrer");
  const source = await js.text();
  assert.match(source, /key\.addEventListener\('paste'/);
  assert.match(source, /button\.disabled = true/);
  assert.match(source, /button\.textContent = 'Approving…'/);
  assert.doesNotMatch(source, /fetch\(|\.submit\(/);
  const handle = html.match(/name="ticket" value="([^"]+)"/)?.[1];
  assert.ok(handle);
  const cookie = "";
  return { handle, cookie, clientId: client.client_id, query, redirectUri };
}

async function approve(f, pending, key, headers = {}) {
  return f.call("/oauth/approve", {
    method: "POST", headers: { ...formHeaders, ...headers },
    body: new URLSearchParams({ ticket: pending.handle, key }),
  });
}

async function exchange(f, pending, code, proof = verifier, resource = origin + "/mcp") {
  return f.call("/oauth/token", {
    method: "POST", headers: formHeaders,
    body: new URLSearchParams({ grant_type: "authorization_code", code, client_id: pending.clientId,
      redirect_uri: pending.redirectUri, code_verifier: proof, resource }),
  });
}

test("real OAuth consent and PKCE work with no phone; authenticated catalog requires a target", async () => {
  const f = fixture();
  assert.equal((await f.call("/health")).status, 200);
  const meta = await f.call("/.well-known/oauth-protected-resource/mcp");
  assert.equal(meta.status, 200);
  assert.equal((await meta.json()).resource, origin + "/mcp");
  const unauth = await f.rpc("initialize");
  assert.equal(unauth.status, 401);
  assert.match(unauth.headers.get("WWW-Authenticate"), /resource_metadata/);
  assert.equal((await f.tool("list_devices", {}, deviceKey)).status, 401);
  const pending = await begin(f);
  const noPkce = new URLSearchParams(pending.query);
  noPkce.delete("code_challenge");
  noPkce.delete("code_challenge_method");
  assert.notEqual((await f.call("/oauth/authorize?" + noPkce)).status, 200);
  assert.equal((await approve(f, pending, deviceKey)).status, 403);
  assert.equal((await approve(f, pending, ownerKey, { Origin: "https://wrong.example.com" })).status, 403);
  assert.equal((await approve(f, pending, ownerKey, { Origin: "null" })).status, 403);
  const accepted = await approve(f, pending, ownerKey);
  assert.equal(accepted.status, 302);
  assert.match(await (await approve(f, pending, ownerKey)).text(), /Approval already submitted/);
  const redirect = new URL(accepted.headers.get("Location"));
  assert.equal(redirect.origin + redirect.pathname, callback);
  assert.equal(redirect.searchParams.get("state"), "connector-state");
  const code = redirect.searchParams.get("code");
  assert.equal((await exchange(f, pending, code, verifier, "https://wrong.example.com/mcp")).status, 400);
  const tokenReply = await exchange(f, pending, code);
  assert.equal(tokenReply.status, 200);
  const { access_token: token } = await tokenReply.json();
  assert.equal((await f.rpc("initialize", token)).status, 200);
  const catalog = await (await f.rpc("tools/list", token)).json();
  assert.equal(catalog.result.tools.length, 44);
  for (const name of ["queue_ui_session", "get_ui_session_status", "end_ui_session", "observe_ui", "perform_ui_action", "launch_ui_app", "capture_ui_image", "run_ui_test"]) {
    assert.equal(catalog.result.tools.filter(t => t.name === name).length, 1);
  }
  assert.ok(catalog.result.tools.slice(1).every(t => t.inputSchema.required.includes("device_id")));
  const list = await (await f.tool("list_devices", {}, token)).json();
  assert.deepEqual(JSON.parse(list.result.content[0].text), { devices: [] });
  const missing = await (await f.tool("get_device_status", {}, token)).json();
  assert.match(missing.error.message, /Select a phone/);
  assert.equal((await exchange(f, pending, code)).status, 400);
  assert.equal((await f.rpc("initialize", token)).status, 200);
});

test("same OAuth token reaches only the named phone and is not sent to either phone", async t => {
  const f = fixture();
  const pending = await begin(f);
  const approved = await approve(f, pending, ownerKey);
  const code = new URL(approved.headers.get("Location")).searchParams.get("code");
  const { access_token: token } = await (await exchange(f, pending, code)).json();
  const a = "a".repeat(72), b = "b".repeat(72);
  assert.deepEqual(await (await f.register(idA, "Pixel", "pixel", a)).json(), { ok: true, auth_mode: "worker", connectors: [], route_ttl_ms: 1_800_000 });
  assert.deepEqual(await (await f.register(idB, "Huawei P80", "huawei", b)).json(), { ok: true, auth_mode: "worker", connectors: [], route_ttl_ms: 1_800_000 });
  assert.equal(f.states.get("devices").primary, null);
  const hits = [];
  t.mock.method(globalThis, "fetch", async (url, options) => {
    hits.push([url.hostname, options.headers.get("Authorization")]);
    assert.match(options.headers.get("X-Logger-UI-Principal") || "", /^[0-9a-f]{64}$/);
    const msg = JSON.parse(new TextDecoder().decode(options.body));
    assert.equal(msg.params.arguments.device_id, url.hostname.startsWith("pixel") ? idA : idB);
    return Response.json({ jsonrpc: "2.0", id: msg.id, result: { content: [{ type: "text", text: JSON.stringify({device_id: msg.params.arguments.device_id}) }] } });
  });
  for (const [id, device] of [[idA, "Pixel"], [idB, "Huawei P80"]]) {
    const result = await (await f.tool("get_device_status", { device_id: id }, token)).json();
    assert.equal(JSON.parse(result.result.content[0].text).device_name, device);
  }
  const saved = await (await f.tool("read_incident_report", {device_id:idA, report_id:"a".repeat(64)},token)).json();
  assert.equal(JSON.parse(saved.result.content[0].text).device_id,idA);
  const missingReview = await (await f.tool("ack_incident_review",{report_id:"a".repeat(64),review_receipt:"x".repeat(40)},token)).json();
  assert.match(missingReview.error.message,/Select a phone/);
  assert.equal((await f.tool("get_device_status", { device_id: idB }, "invalid-token")).status, 401);
  f.states.get("devices").entries[idB].expiresAt = 1;
  const offline = await (await f.tool("get_device_status", { device_id: idB }, token)).json();
  assert.match(offline.error.message, /offline; no fallback/);
  assert.deepEqual(hits, [["pixel.trycloudflare.com", "Bearer " + a], ["huawei.trycloudflare.com", "Bearer " + b], ["pixel.trycloudflare.com", "Bearer " + a]]);
  assert.equal((await f.json("/server-rpc", { method: "tools/list" }, token)).status, 404);
  assert.equal((await f.json("/register-worker", {}, deviceKey)).status, 404);
});

test("worker mode with missing or reused owner secrets fails closed without using the phone", async () => {
  const f = fixture();
  const route = f.env.MCP_ROUTE;
  delete f.env.MCP_ROUTE;
  assert.equal((await f.rpc("initialize")).status, 503);
  f.env.MCP_ROUTE = route;
  f.env.MCP_OWNER_KEY = deviceKey;
  assert.equal((await f.call("/oauth/authorize")).status, 503);
  assert.equal((await f.json("/register", { mcpUrl: "https://old.trycloudflare.com/mcp" }, deviceKey)).status, 409);
});

test("refresh and revocation stay in the Worker without a phone", async () => {
  const f = fixture();
  const pending = await begin(f);
  const approved = await approve(f, pending, ownerKey);
  const code = new URL(approved.headers.get("Location")).searchParams.get("code");
  const { refresh_token } = await (await exchange(f, pending, code)).json();
  const rotated = await f.call("/oauth/token", { method: "POST", headers: formHeaders,
    body: new URLSearchParams({ grant_type: "refresh_token", refresh_token, client_id: pending.clientId }) });
  assert.equal(rotated.status, 200);
  const { access_token, refresh_token: nextRefresh } = await rotated.json();
  assert.equal((await f.rpc("ping", access_token)).status, 200);
  const revoked = await f.call("/oauth/revoke", { method: "POST", headers: formHeaders,
    body: new URLSearchParams({ token: access_token, token_type_hint: "access_token", client_id: pending.clientId }) });
  assert.equal(revoked.status, 200);
  assert.equal((await f.rpc("ping", access_token)).status, 401);
});

test("changing the owner key invalidates old access tokens and refresh grants", async () => {
  const f = fixture();
  const pending = await begin(f);
  const approved = await approve(f, pending, ownerKey);
  const code = new URL(approved.headers.get("Location")).searchParams.get("code");
  const { access_token, refresh_token } = await (await exchange(f, pending, code)).json();
  assert.equal((await f.rpc("ping", access_token)).status, 200);
  f.env.MCP_OWNER_KEY = "c".repeat(43);
  assert.equal((await f.rpc("ping", access_token)).status, 401);
  const expired = await f.call("/oauth/token", { method: "POST", headers: formHeaders,
    body: new URLSearchParams({ grant_type: "refresh_token", refresh_token, client_id: pending.clientId }) });
  assert.equal(expired.status, 400);
  assert.equal((await expired.json()).error, "invalid_grant");
});

test("badges require verified connector activity and exact HTTPS callback domains", async () => {
  const f = fixture();
  const read = async () => (await (await f.register(idA, "Pixel", "pixel", "a".repeat(72))).json()).connectors;
  for (const [url, expected] of [
    ["https://chatgpt.com.example.com/connector_platform_oauth_redirect", []],
    ["https://chatgpt.com/not-an-oauth-callback", []],
    ["https://chatgpt.com/connector_platform_oauth_redirect", ["chatgpt"]],
    ["https://claude.ai/api/mcp/auth_callback", ["chatgpt", "claude"]],
  ]) {
    const pending = await begin(f, url);
    const approved = await approve(f, pending, ownerKey);
    const code = new URL(approved.headers.get("Location")).searchParams.get("code");
    const { access_token } = await (await exchange(f, pending, code)).json();
    assert.ok(access_token);
    const before = await read();
    assert.ok(before.length === 0 || !before.includes(expected.at(-1)));
    assert.equal((await f.rpc("initialize", access_token)).status, 200);
    assert.deepEqual(await read(), expected);
  }
  f.states.get("connector:chatgpt").expiresAt = 1;
  assert.deepEqual(await read(), ["claude"]);
  f.env.MCP_OWNER_KEY = "z".repeat(43);
  assert.deepEqual(await read(), []);
});

test("legacy approval retries, lockout, offline scope, issuer, and consumed failed PKCE", async()=>{
  const f=fixture(), first=await begin(f);
  for(let n=4;n>=1;n--){
    const r=await approve(f,first,deviceKey);assert.equal(r.status,403);
    assert.match(await r.text(),new RegExp(n+" attempts remaining"));
  }
  assert.equal((await approve(f,first,deviceKey)).status,403);
  assert.equal((await approve(f,first,ownerKey)).status,400);
  const p=await begin(f);p.query.set("scope","logcat:read offline_access");
  const form=await f.call("/oauth/authorize?"+p.query);
  const ticket=(await form.text()).match(/name="ticket" value="([^"]+)"/)[1];
  const a=await approve(f,{...p,handle:ticket},ownerKey);
  const url=new URL(a.headers.get("Location"));assert.equal(url.searchParams.get("iss"),origin);
  const code=url.searchParams.get("code");
  assert.equal((await exchange(f,p,code,"z".repeat(64))).status,400);
  assert.equal((await exchange(f,p,code)).status,400);
  const p2=await begin(f);
  const a2=await approve(f,p2,ownerKey);
  const result=await (await exchange(f,p2,new URL(a2.headers.get("Location")).searchParams.get("code"))).json();
  assert.equal(result.expires_in,3600);
  assert.ok(result.refresh_token);
  const meta=await (await f.call("/.well-known/oauth-authorization-server")).json();
  assert.equal(meta.revocation_endpoint,origin+"/oauth/revoke");
  assert.deepEqual(meta.scopes_supported,["logcat:read","offline_access"]);
});

test("untrusted client IDs, simultaneous approvals and legacy offline access scope", async()=>{
  const f=fixture(),p=await begin(f);
  const invalid=new URLSearchParams(p.query);invalid.set("client_id","__proto__");
  assert.equal((await f.call("/oauth/authorize?"+invalid)).status,400);
  p.query.set("scope","logcat:read offline_access");
  const page=await f.call("/oauth/authorize?"+p.query);
  const ticket=(await page.text()).match(/name="ticket" value="([^"]+)"/)[1];
  const result=await Promise.all([approve(f,{...p,handle:ticket},ownerKey),approve(f,{...p,handle:ticket},ownerKey)]);
  assert.deepEqual(result.map(r=>r.status).sort(),[200,302]);
  assert.match(await result.find(r=>r.status===200).text(),/Approval already submitted/);
  const code=new URL(result.find(r=>r.status===302).headers.get("Location")).searchParams.get("code");
  const grant=await (await exchange(f,p,code)).json();
  assert.equal(grant.scope,"logcat:read offline_access");
  const state=f.states.get("legacy-oauth-v1");
  assert.equal(state.tokens[grant.access_token],undefined);
  assert.equal(state.tokens[grant.refresh_token],undefined);
  assert.equal(state.pending[ticket],undefined);
});

test("discovery checks real reachability and rejects misattributed log responses", async t=>{
  const f=fixture(),p=await begin(f),a=await approve(f,p,ownerKey);
  const {access_token: token}=await (await exchange(f,p,new URL(a.headers.get("Location")).searchParams.get("code"))).json();
  await f.register(idA,"Pixel","pixel","a".repeat(72));
  await f.register(idB,"Huawei","huawei","b".repeat(72));
  let mode="offline";
  t.mock.method(globalThis,"fetch",async (url,options)=>{
    const req=JSON.parse(new TextDecoder().decode(options.body));
    if(url.hostname.startsWith("huawei")&&mode==="offline")return new Response("unavailable",{status:503});
    const id=url.hostname.startsWith("pixel")?idA:idB;
    return Response.json({jsonrpc:"2.0",id:req.id,result:{content:[{type:"text",text:JSON.stringify({
      device_id: mode==="wrong"?idB:id,on_demand_health_ready:true,data:[{message:"test log"}]
    })}],isError:false}});
  });
  const get=async(name,args={})=>await (await f.tool(name,args,token)).json();
  let list=JSON.parse((await get("list_devices")).result.content[0].text).devices;
  assert.equal(list.find(d=>d.device_id===idA).connection_verified,true);
  assert.equal(list.find(d=>d.device_id===idB).connection_status,"unreachable");
  assert.match((await get("get_live_logs",{device_id:idB})).error.message,/no fallback/);
  mode="online";
  list=JSON.parse((await get("list_devices")).result.content[0].text).devices;
  assert.ok(list.every(d=>d.connection_verified));
  const logText=(await get("get_live_logs",{device_id:idA})).result.content[0].text;
  assert.match(logText,/^\{\n  "/);
  const log=JSON.parse(logText);
  assert.equal(log.device_id,idA);assert.equal(log.device_name,"Pixel");assert.equal(log.data[0].message,"test log");
  mode="wrong";
  assert.match((await get("get_live_logs",{device_id:idA})).error.message,/identity/);
});

test("authorization form submission uses a manual redirect and supports legacy endpoint transition", async()=>{
  const f=fixture(),p=await begin(f);
  const original=f.env.MCP_ROUTE;
  let approveRedirectMode;
  f.env.MCP_ROUTE={getByName(name){
    const stub=original.getByName(name);
    return {fetch(request){
      if(new URL(request.url).pathname==="/oauth/approve")approveRedirectMode=request.redirect;
      return stub.fetch(request);
    }};
  }};
  const stale=await f.call("/oauth/authorize",{method:"POST",headers:formHeaders,body:new URLSearchParams({handle:"old-session",decision:"approve",owner_key:ownerKey})});
  assert.equal(stale.status,400);
  assert.match(await stale.text(),/Authorization page expired/);
  const a=await approve(f,p,ownerKey);
  assert.equal(approveRedirectMode,"manual");
  assert.equal(a.status,302);
  assert.equal(new URL(a.headers.get("Location")).origin,new URL(callback).origin);
  const next=await begin(f);
  const alias=await f.call("/oauth/authorize",{method:"POST",headers:formHeaders,body:new URLSearchParams({ticket:next.handle,key:ownerKey})});
  assert.equal(alias.status,302);
});
