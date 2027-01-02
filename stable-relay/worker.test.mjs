import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import relay, { allowedMcpPath, validQuickTunnel, McpRoute, MAX_ROUTE_AGE_MS } from "./worker.mjs";

test("only valid Cloudflare quick tunnel endpoints can be registered", () => {
  assert.equal(validQuickTunnel("https://example-001.trycloudflare.com/mcp"), true);
  assert.equal(validQuickTunnel("https://example-001.region.trycloudflare.com/mcp"), true);
  assert.equal(validQuickTunnel("https://one.two.three.trycloudflare.com/mcp"), true);
  for (const url of [
    "https://n2k02.github.io/McpAdbAndroidLogger/mcp",
    "https://attacker.trycloudflare.com.evil.test/mcp",
    "https://one.two.trycloudflare.com.evil.test/mcp",
    "https://foo..bar.trycloudflare.com/mcp",
    "https://-foo.trycloudflare.com/mcp",
    "https://" + "a".repeat(64) + ".trycloudflare.com/mcp",
    "https://trycloudflare.com/mcp",
    "https://one.two.trycloudflare.com/mcp?x=1",
    "https://one.two.trycloudflare.com:8443/mcp",
    "https://u:p@one.two.trycloudflare.com/mcp",
    "http://valid.trycloudflare.com/mcp",
    "https://valid.trycloudflare.com:8443/mcp",
    "https://valid.trycloudflare.com/mcp?x=1",
    "https://valid.trycloudflare.com/not-mcp",
    "https://u:p@valid.trycloudflare.com/mcp",
    "https://127.0.0.1/mcp",
    "not a url",
  ]) assert.equal(validQuickTunnel(url), false, url);
});

test("only MCP, OAuth and health endpoints may be proxied", () => {
  for (const path of ["/mcp", "/health", "/oauth/authorize",
    "/oauth/token", "/oauth/register", "/oauth/approve",
    "/oauth/revoke", "/oauth/consent.js",
    "/.well-known/oauth-authorization-server",
    "/.well-known/oauth-protected-resource",
    "/.well-known/oauth-protected-resource/mcp"])
    assert.equal(allowedMcpPath(path), true, path);
  for (const path of ["/", "/admin", "/oauth/evil", "/.well-known/other", "/ingest"])
    assert.equal(allowedMcpPath(path), false, path);
});

test("unauthenticated registration cannot update tunnel routing", async () => {
  let hit = false;
  const env = { DEVICE_TOKEN: "x".repeat(64), MCP_ROUTE: { getByName() { hit = true; throw Error(); } } };
  for (const auth of [null, "Bearer bad", "Basic " + "x".repeat(64)]) {
    const headers = auth ? { Authorization: auth } : {};
    const r = await relay.fetch(new Request("https://stable.workers.dev/register", {
      method: "POST", headers, body: "{}",
    }), env);
    assert.equal(r.status, 401);
  }
  assert.equal(hit, false);
});

test("authenticated registration maps a new quick tunnel without changing the stable hostname", async () => {
  const data = new Map();
  const obj = new McpRoute({ storage: {
    put: async (k, v) => data.set(k, v),
    get: async k => data.get(k),
  } });
  const env = { DEVICE_TOKEN: "x".repeat(64), MCP_ROUTE: {
    getByName: name => { assert.equal(name, "android-phone"); return obj; },
  } };
  for (const host of ["abc.trycloudflare.com", "xyz.trycloudflare.com"]) {
    const r = await relay.fetch(new Request("https://stable.workers.dev/register", {
      method: "POST",
      headers: { Authorization: "Bearer " + env.DEVICE_TOKEN },
      body: JSON.stringify({ mcpUrl: "https://" + host + "/mcp" }),
    }), env);
    assert.equal(r.status, 200);
    assert.equal(data.get("origin").url, "https://" + host + "/mcp");
    assert.ok(data.get("origin").expiresAt > Date.now());
  }
});

test("worker OAuth renews an existing device using a multi-label quick tunnel without changing its identity", async () => {
  const id = "00000000-1111-2222-3333-444444444444";
  const key = id + id;
  const store = new Map();
  const env = { DEVICE_TOKEN: "x".repeat(64), MCP_OWNER_KEY: "y".repeat(64),
    MCP_AUTH_MODE: "worker", MCP_PUBLIC_ORIGIN: "https://stable.workers.dev" };
  const route = new McpRoute({ storage: { get: async k => store.get(k), put: async (k,v) => store.set(k,v) } }, env);
  env.MCP_ROUTE = { getByName: () => route };
  const register = (host, relayKey = key) => relay.fetch(new Request("https://stable.workers.dev/register", {
    method: "POST", headers: { Authorization: "Bearer " + env.DEVICE_TOKEN, "Content-Type": "application/json" },
    body: JSON.stringify({ mcpUrl: "https://" + host + "/mcp", device_id: id, relay_key: relayKey, shared: true }),
  }), env);
  assert.equal((await register("old.trycloudflare.com")).status, 200);
  const fresh = await register("new.region.trycloudflare.com");
  assert.equal(fresh.status, 200);
  const reply = await fresh.json();
  assert.equal(reply.auth_mode, "worker");
  // The phone renews by the announced lifetime, so it must be the one really stored.
  assert.equal(reply.route_ttl_ms, MAX_ROUTE_AGE_MS);
  const left = store.get("devices").entries[id].expiresAt - Date.now();
  assert.ok(left > MAX_ROUTE_AGE_MS - 5000 && left <= MAX_ROUTE_AGE_MS);
  const record = store.get("devices").entries[id];
  assert.equal(record.url, "https://new.region.trycloudflare.com/mcp");
  assert.equal(record.relayKey, key);
  assert.equal(Object.keys(store.get("devices").entries).length, 1);
  assert.equal((await register("new.region.trycloudflare.com", "1".repeat(72))).status, 403);
  assert.equal((await register("new.region.trycloudflare.com.evil.test")).status, 400);
  assert.equal(store.get("devices").entries[id].url, record.url);
});

test("expired registration fails closed before contacting prior tunnel", async () => {
  const storage = new Map([["origin", {
    url: "https://old.trycloudflare.com/mcp", expiresAt: Date.now() - 1,
  }]]);
  const obj = new McpRoute({ storage: {
    get: async key => storage.get(key),
    put: async (key, value) => storage.set(key, value),
  } });
  const r = await obj.fetch(new Request("https://static.workers.dev/mcp", {
    method: "POST", headers: { Authorization: "Bearer " + "y".repeat(64) },
    body: '{"jsonrpc":"2.0","method":"initialize","id":1}',
  }));
  assert.equal(r.status, 503);
});

test("Cloudflare Workers preview config isolates Durable Object storage", () => {
  const config = readFileSync(new URL("./wrangler.toml", import.meta.url), "utf8");
  assert.match(config, /^name = "mcpadbandroidlogger"$/m);
  assert.match(config, /^main = "worker.mjs"$/m);
  assert.match(config, /^\[previews\]$/m);
  assert.match(config, /^\[\[durable_objects.bindings\]\]$/m);
  assert.match(config, /^\[\[previews.durable_objects.bindings\]\]$/m);
  assert.equal((config.match(/name = "MCP_ROUTE"/g) || []).length, 2);
  assert.equal((config.match(/class_name = "McpRoute"/g) || []).length, 2);
  assert.doesNotMatch(config, /DEVICE_TOKEN\s*=/);
});

const idA = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa";
const idB = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb";
const keyA = "a".repeat(72), keyB = "b".repeat(72);
function multiFixture() {
  const store = new Map();
  const route = new McpRoute({ storage: { get: async k => store.get(k), put: async (k,v) => store.set(k,v) } });
  const env = { DEVICE_TOKEN: "x".repeat(64), MCP_ROUTE: { getByName: () => route } };
  const register = (id, host, key, shared = undefined) => relay.fetch(new Request("https://stable.workers.dev/register", {
    method:"POST", headers:{ Authorization:"Bearer " + env.DEVICE_TOKEN },
    body:JSON.stringify({ device_id:id, device_name:"Same model", relay_key:key, shared, mcpUrl:"https://"+host+".trycloudflare.com/mcp" })
  }),env);
  const call = (name,args={},token="primary-token") => relay.fetch(new Request("https://stable.workers.dev/mcp",{
    method:"POST",headers:{Authorization:"Bearer "+token,"Content-Type":"application/json"},
    body:JSON.stringify({jsonrpc:"2.0",id:7,method:"tools/call",params:{name,arguments:args}})
  }),env);
  return {store,register,call};
}
test("multiple identical phones cannot replace the pinned primary or each other", async () => {
  const f = multiFixture();
  assert.equal((await f.register(idA,"one",keyA)).status,200);
  assert.equal((await f.register(idB,"two",keyB)).status,200);
  assert.equal((await f.register(idA,"evil",keyB)).status,403);
  assert.equal((await f.register(idB,"two-new",keyB)).status,200);
  const d=f.store.get("devices");
  assert.equal(d.primary,idA);
  assert.equal(d.entries[idA].url,"https://one.trycloudflare.com/mcp");
  assert.equal(d.entries[idB].url,"https://two-new.trycloudflare.com/mcp");
});
test("primary auth gates device discovery and delegation; never falls back", async t => {
  const f = multiFixture();
  await f.register(idA,"one",keyA);
  await f.register(idB,"two",keyB);
  const calls=[];
  t.mock.method(globalThis,"fetch",async (url,opts)=>{
    const host=new URL(url).hostname, auth=opts.headers.get("Authorization");
    const req=JSON.parse(typeof opts.body==="string"?opts.body:new TextDecoder().decode(opts.body));
    calls.push({host,auth,method:req.method});
    if(host.startsWith("one") && auth!=="Bearer primary-token") return new Response("Unauthorized",{status:401});
    if(host.startsWith("two") && auth!=="Bearer "+keyB) return new Response("Unauthorized",{status:401});
    return Response.json({jsonrpc:"2.0",id:req.id,result:req.method==="ping"?{}:{content:[{type:"text",text:"{}"}]}});
  });
  assert.equal((await f.call("list_devices",{},"bad")).status,401);
  assert.equal(calls.length,1);
  const list=JSON.parse((await (await f.call("list_devices")).json()).result.content[0].text);
  assert.equal(list.devices.length,2);
  assert.ok(!JSON.stringify(list).includes(keyB));
  assert.equal((await f.call("get_cpu_usage",{device_id:idB})).status,200);
  assert.deepEqual(calls.at(-1),{host:"two.trycloudflare.com",auth:"Bearer "+keyB,method:"tools/call"});
  f.store.get("devices").entries[idB].expiresAt=0;
  const n=calls.length;
  assert.match((await (await f.call("get_cpu_usage",{device_id:idB})).json()).error.message,/offline/);
  assert.equal(calls.length,n+1);
  await f.register(idB,"two",keyB,false);
  assert.match((await (await f.call("get_cpu_usage",{device_id:idB})).json()).error.message,/not authorized/);
  f.store.get("devices").entries[idA].expiresAt=0;
  assert.equal((await f.call("get_cpu_usage",{device_id:idB})).status,503);
});

test("automatic enrollment needs no shared flag or manual primary claim", async () => {
  const f = multiFixture();
  f.store.set("origin", { url:"https://legacy.trycloudflare.com/mcp", expiresAt:Date.now()-1 });
  assert.equal((await f.register(idA,"new-primary",keyA)).status,200);
  assert.equal((await f.register(idB,"second",keyB)).status,200);
  const registry=f.store.get("devices");
  assert.equal(registry.primary,idA);
  assert.equal(registry.entries[idA].shared,true);
  assert.equal(registry.entries[idB].shared,true);
  registry.entries[idA].expiresAt=0;
  await f.register(idB,"second-reconnected",keyB);
  assert.equal(f.store.get("devices").primary,idA);
});
test("automatic upgrade preserves a different active legacy route", async () => {
  const f = multiFixture();
  f.store.set("origin", { url:"https://legacy.trycloudflare.com/mcp", expiresAt:Date.now()+60000 });
  await f.register(idB,"second",keyB);
  assert.equal(f.store.get("devices").primary,null);
  await f.register(idA,"legacy",keyA);
  assert.equal(f.store.get("devices").primary,idA);
  assert.equal(f.store.get("devices").entries[idB].shared,true);
});


test("production OAuth storage and origin survive Git deployments", () => {
  const config = readFileSync(new URL("./wrangler.toml", import.meta.url), "utf8");
  assert.match(config, /^keep_vars = true$/m);
  assert.match(config, /^\[\[kv_namespaces\]\]$/m);
  assert.match(config, /^binding = "OAUTH_KV"$/m);
  assert.match(config, /^MCP_PUBLIC_ORIGIN = "https:\/\/[^"\/]+\.workers\.dev"$/m);
  assert.doesNotMatch(config, /^MCP_OWNER_KEY\s*=/m);
  assert.doesNotMatch(config, /^MCP_AUTH_MODE\s*=/m);
});

test("authenticated phone protocol rejection is bounded and not misreported as device identity failure", async () => {
  const route = new McpRoute({}, {});
  const target = { device_id: idA };
  const msg = { jsonrpc:"2.0", id:7, method:"tools/call", params:{name:"queue_experimental_update"} };
  route.proxy = async () => new Response(JSON.stringify({jsonrpc:"2.0",id:7,error:{code:-32602,message:"private upstream text"}}));
  const reply = await route.phoneRpc(target,msg);
  assert.equal(reply.error.code,-32602);
  assert.match(reply.error.message,/rejected tool arguments or deployment policy/);
  assert.doesNotMatch(reply.error.message,/private upstream text/);
  route.proxy = async () => new Response(JSON.stringify({jsonrpc:"2.0",id:8,error:{code:-32602}}));
  assert.equal(await route.phoneRpc(target,msg),null);
  route.proxy = async () => new Response(JSON.stringify({jsonrpc:"2.0",id:7,result:{content:[{type:"text",text:JSON.stringify({device_id:idB})}]}}));
  assert.equal(await route.phoneRpc(target,msg),null);
});
