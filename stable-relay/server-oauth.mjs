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
  if (!env.MCP_ROUTE || !/^[A-Za-z0-9_-]{43,128}$/.test(env.MCP_OWNER_KEY ?? "") ||
      env.MCP_OWNER_KEY === env.DEVICE_TOKEN) return false;
  try {
    const url = new URL(env.MCP_PUBLIC_ORIGIN);
    return url.protocol === "https:" && env.MCP_PUBLIC_ORIGIN === url.origin;
  } catch { return false; }
}

export async function keyGeneration(key) {
  const bytes = new TextEncoder().encode("logger-owner-legacy-v1-generation:" + key);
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


// Direct port of LocalMcpOAuth.kt. State lives in one serialized Durable Object,
// not in eventually consistent KV; no raw tickets, codes or tokens are persisted.
const OFFLINE = "offline_access";
const MINUTE = 60_000, ACCESS = 60 * MINUTE, REFRESH = 30 * 24 * 60 * MINUTE;
const CODE = 5 * MINUTE, APPROVAL = 20 * MINUTE, HISTORY = 60 * MINUTE;
const validNonce = v => typeof v === "string" && /^[A-Za-z0-9_-]{43,128}$/.test(v);
const digest = async v => Array.from(new Uint8Array(await crypto.subtle.digest("SHA-256",
  new TextEncoder().encode(v))), b => b.toString(16).padStart(2,"0")).join("");
const base64url = bytes => btoa(String.fromCharCode(...bytes)).replace(/\+/g,"-").replace(/\//g,"_").replace(/=+$/,"");
const nonce = () => base64url(crypto.getRandomValues(new Uint8Array(32)));
const json = (value, status=200, headers={}) => new Response(JSON.stringify(value), {
  status, headers: {...SECURITY, "Content-Type":"application/json; charset=utf-8", ...headers},
});
const failure = (error,status=400,description="") => json({error,...(description?{error_description:description}:{})},status);
const html = (body,status,headers={}) => new Response(body,{status,headers:{...SECURITY,
  "Content-Type":"text/html; charset=utf-8","Referrer-Policy":"strict-origin",...headers}});
const redirect = location => new Response(null,{status:302,headers:{...SECURITY,Location:location}});
const scopeList = s => s.trim().split(/\s+/).filter(Boolean);
const validScopes = s => { const a=scopeList(s); return !a.length ||
  (a.includes(SCOPE)&&new Set(a).size===a.length&&a.every(x=>[SCOPE,OFFLINE].includes(x))); };
export function validRedirect(s) {
  if(typeof s!=="string" || s.length>2048 || !/^(https|http):\/\/[^/?#]+\/[^?#]*$/.test(s))return false;
  try {
    const u=new URL(s);
    if(u.username||u.password||u.search||u.hash||!u.hostname||!/^[-A-Za-z0-9.\[\]:]+$/.test(u.hostname))return false;
    if(u.protocol==="https:")return u.port!=="0";
    return u.protocol==="http:"&&["localhost","127.0.0.1","[::1]"].includes(u.hostname)&&!!u.port&&u.port!=="0";
  }catch{return false}
}
const keyFingerprint = v => digest(v);
const tableNames=["clients","pending","codes","tokens","approval_history"];
const count = o => Object.keys(o).length;
function retire(s,k,result,now) {
  s.approval_history[k]={result,expiry:now+HISTORY};
  if(count(s.approval_history)>128){
    const oldest=Object.keys(s.approval_history).sort((a,b)=>s.approval_history[a].expiry-s.approval_history[b].expiry)[0];
    delete s.approval_history[oldest];
  }
}
function reconcile(s,master,issuer,now){
  if((s.master&&s.master!==master)||(s.issuer&&s.issuer!==issuer)){
    for(const k of Object.keys(s.pending))retire(s,k,s.master!==master?"key_rotated":"url_changed",now);
    s.pending={};s.codes={};s.tokens={};
  }
  s.master=master;s.issuer=issuer;
  for(const [k,r] of Object.entries(s.pending))if(r.expiry<=now){retire(s,k,"expired",now);delete s.pending[k];}
  for(const name of ["codes","tokens","approval_history"])for(const [k,r] of Object.entries(s[name]))if(r.expiry<=now)delete s[name][k];
}
const reasons={expired:"Approval expired. Start a new connection from ChatGPT.",key_rotated:"MCP access key changed. Start authorization again.",url_changed:"Public MCP URL changed. Reconnect using the current URL.",locked:"Too many incorrect access keys. Start authorization again.",revoked:"Agent authorization was revoked. Start authorization again."};
const css="body{font-family:system-ui;background:#111827;color:#f9fafb;max-width:440px;margin:5vh auto;padding:24px}input,button{font-size:1rem;padding:12px;border-radius:8px;width:100%;box-sizing:border-box;margin-top:12px}button{background:#4f46e5;color:white;border:0}button:disabled{opacity:.65}p{line-height:1.5}";
function consent(ticket,heading,description,label,callback,status=200) {
  const styleNonce=crypto.randomUUID();
  return html("<!doctype html><html><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"><title>MCP authorization</title><style nonce=\""+styleNonce+"\">"+css+"</style><script src=\"/oauth/consent.js\" defer></script></head><body><h2>"+heading+"</h2><p>"+description+"</p><form id=\"approval-form\" method=\"post\" action=\"/oauth/approve\"><input type=\"hidden\" name=\"ticket\" value=\""+escapeHtml(ticket)+"\"><input id=\"access-key\" type=\"password\" name=\"key\" autocomplete=\"off\" required aria-label=\"MCP access key\"><button id=\"approve-button\" type=\"submit\">"+label+"</button></form><p>Approval grants diagnostic reading, never shell commands.</p></body></html>",status,{
    "Content-Security-Policy":"default-src 'none'; script-src 'self'; style-src 'nonce-"+styleNonce+"'; form-action 'self' "+new URL(callback).origin+"; frame-ancestors 'none'; base-uri 'none'",
  });
}
function completed(){return html("<!doctype html><html><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"><title>MCP approval submitted</title></head><body><h2>Approval already submitted</h2><p>Your previous approval was accepted. Return to ChatGPT to finish connecting. If it did not connect, start a new connection from ChatGPT.</p><p>No new authorization code was issued.</p></body></html>",200);}
function sameRegistration(a,b){return a.name.trim().toLowerCase()===b.name.trim().toLowerCase()&&a.domain.toLowerCase()===b.domain.toLowerCase()&&JSON.stringify([...a.redirects].sort())===JSON.stringify([...b.redirects].sort());}
function retireSuperseded(s,id,now){
  const client=s.clients[id];
  for(const [other,r] of Object.entries(s.clients)){
    if(other===id||!sameRegistration(client,r))continue;
    for(const name of ["tokens","codes","pending"])for(const [k,v] of Object.entries(s[name]))if(v.client===other){
      if(name==="pending")retire(s,k,"revoked",now);delete s[name][k];
    }
    delete s.clients[other];
  }
}
async function issue(s,client,aud,scope,callback,now){
  if(count(s.tokens)>254)return failure("token_capacity_reached",429);
  const access=nonce(),refresh=nonce(),connector=connectorForCallback(callback);
  s.tokens[await digest(access)]={kind:"access",client,aud,scope,connector,callback,expiry:now+ACCESS};
  s.tokens[await digest(refresh)]={kind:"refresh",client,aud,scope,connector,callback,expiry:now+REFRESH};
  return json({access_token:access,refresh_token:refresh,token_type:"Bearer",expires_in:ACCESS/1000,scope});
}
const allowedOrigin = (origin,issuer) => origin===null||[issuer,"https://chatgpt.com","https://chat.openai.com","https://claude.ai"].includes(origin);
const challengeHeader=issuer=>'Bearer resource_metadata="'+issuer+'/.well-known/oauth-protected-resource", scope="'+SCOPE+'"';
function metadata(path,issuer){
  if(path==="/.well-known/oauth-authorization-server")return json({issuer,authorization_endpoint:issuer+"/oauth/authorize",token_endpoint:issuer+"/oauth/token",registration_endpoint:issuer+"/oauth/register",revocation_endpoint:issuer+"/oauth/revoke",response_types_supported:["code"],grant_types_supported:["authorization_code","refresh_token"],token_endpoint_auth_methods_supported:["none"],code_challenge_methods_supported:["S256"],authorization_response_iss_parameter_supported:true,scopes_supported:[SCOPE,OFFLINE]});
  return json({resource:issuer+"/mcp",authorization_servers:[issuer],scopes_supported:[SCOPE,OFFLINE]});
}
async function processState(s,request,env,now){
  const u=new URL(request.url),path=u.pathname,issuer=env.MCP_PUBLIC_ORIGIN,aud=issuer+"/mcp",method=request.method;
  if(!allowedOrigin(request.headers.get("Origin"),issuer))return response(403,"Untrusted origin");
  if(path==="/mcp"){
    const header=request.headers.get("Authorization")??"",token=header.startsWith("Bearer ")?header.slice(7):"";
    const r=validNonce(token)?s.tokens[await digest(token)]:null;
    if(!r||r.kind!=="access"||r.aud!==aud||!scopeList(r.scope).includes(SCOPE)||!s.clients[r.client])return json({error:"invalid_token"},401,{"WWW-Authenticate":challengeHeader(issuer)});
    return json({connector:r.connector,expiresAt:r.expiry,generation:await keyGeneration(env.MCP_OWNER_KEY),principal:await digest("ui-client:"+r.client)});
  }
  if(path.startsWith("/.well-known/"))return method==="GET"?metadata(path,issuer):response(405,"GET required");
  if(path==="/oauth/consent.js")return method==="GET"?new Response(CONSENT_SCRIPT,{headers:{...SECURITY,"Content-Type":"application/javascript; charset=utf-8"}}):response(405,"GET required");
  if(path==="/oauth/authorize"&&method==="GET"){
    const a=u.searchParams,id=a.get("client_id"),c=validNonce(id)?s.clients[id]:null,callback=a.get("redirect_uri")??"";
    if(!c)return failure("invalid_client");
    if(!c.redirects.includes(callback))return failure("invalid_redirect_uri");
    const scope=a.get("scope")??"",state=a.get("state")??"";
    if(a.get("response_type")!=="code"||a.get("code_challenge_method")!=="S256"||!validNonce(a.get("code_challenge"))||state.length>2048||(a.has("resource")&&a.get("resource")!==aud)||!validScopes(scope))return failure("invalid_request",400,"Invalid authorization request, resource, scope or PKCE");
    if(count(s.pending)>=32)return failure("too_many_requests",429);
    const ticket=nonce();
    s.pending[await digest(ticket)]={client:a.get("client_id"),redirect:callback,challenge:a.get("code_challenge"),state,aud,scope:scope.trim()||SCOPE,expiry:now+APPROVAL,attempts:0};
    return consent(ticket,"Authorize "+escapeHtml(c.name),"Requesting callback domain: <b>"+escapeHtml(new URL(callback).hostname)+"</b>. Grant this agent read-only Android diagnostics; if locally enabled, it can save selected structured incident reports and acknowledge fully read reports for delayed private cleanup. This never clears Android system logs. Check the callback domain before approving. The agent does not receive your existing key.","Approve access",callback);
  }
  if(method!=="POST")return response(405,"POST required");
  if(path==="/oauth/register"){
    let obj;try{obj=await request.json();}catch{return failure("invalid_client_metadata")}
    if(!obj||!Array.isArray(obj.redirect_uris)||obj.redirect_uris.length<1||obj.redirect_uris.length>5||(obj.token_endpoint_auth_method??"none")!=="none")return failure("invalid_client_metadata");
    const redirects=obj.redirect_uris;
    if(!redirects.every(validRedirect)||new Set(redirects).size!==redirects.length)return failure("invalid_redirect_uri");
    // Abandoned registrations must not permanently exhaust the public DCR registry.
    const referenced = new Set([...Object.values(s.pending),...Object.values(s.codes),...Object.values(s.tokens)].map(r=>r.client));
    for(const [id,c] of Object.entries(s.clients))if(!referenced.has(id)&&now-c.registered_at>REFRESH)delete s.clients[id];
    if(count(s.clients)>=80)return failure("registration_capacity_reached",429);
    const id=nonce(),name=(typeof obj.client_name==="string"?obj.client_name.slice(0,80):"").trim()||"MCP agent";
    s.clients[id]={name,domain:new URL(redirects[0]).hostname,redirects,registered_at:now};
    return json({client_id:id,client_name:name,redirect_uris:redirects,token_endpoint_auth_method:"none",grant_types:["authorization_code","refresh_token"],response_types:["code"]},201);
  }
  if(request.headers.get("Content-Type")?.split(";",1)[0]!=="application/x-www-form-urlencoded")return response(415,"Unsupported form");
  const form=new URLSearchParams(await request.text());
  if(path==="/oauth/authorize" && !form.has("ticket")){
    if(request.headers.get("Origin")!==issuer)return response(403,"Untrusted origin");
    // A page opened under the earlier Worker OAuth implementation cannot be resumed safely.
    return html("<!doctype html><html><head><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"><title>MCP authorization expired</title></head><body><h2>Authorization page expired</h2><p>Return to ChatGPT or Claude and start a new connection using the same MCP URL and access key.</p></body></html>",400);
  }
  if(path==="/oauth/approve" || path==="/oauth/authorize"){
    // Keep stricter browser POST validation, plus the legacy strict-origin HTML policy.
    if(request.headers.get("Origin")!==issuer)return response(403,"Untrusted origin");
    const ticket=form.get("ticket")??"";
    if(!validNonce(ticket))return failure("invalid_request");
    const fp=await digest(ticket),r=s.pending[fp],status=r?"valid":s.approval_history[fp]?.result??"unknown";
    if(status==="used")return completed();
    if(status!=="valid")return failure(status==="expired"?"expired_request":"invalid_request",400,reasons[status]??"Approval form missing or invalid. Start authorization again.");
    if(r.aud!==aud)return failure("invalid_request",400,reasons.url_changed);
    if(!await ownerKeyMatches(form.get("key"),env.MCP_OWNER_KEY)){
      r.attempts++;
      if(r.attempts>=5){delete s.pending[fp];retire(s,fp,"locked",now);return failure("access_denied",403,reasons.locked)}
      return consent(ticket,"Incorrect access key",(5-r.attempts)+" attempts remaining. Enter the current key shown in the Android app.","Try again",r.redirect,403);
    }
    if(count(s.codes)>=128)return failure("temporarily_unavailable",503,"Too many pending authorization codes; retry later");
    const code=nonce();
    s.codes[await digest(code)]={client:r.client,redirect:r.redirect,challenge:r.challenge,aud:r.aud,scope:r.scope,expiry:now+CODE};
    delete s.pending[fp];retire(s,fp,"used",now);
    const dest=new URL(r.redirect);dest.searchParams.set("code",code);dest.searchParams.set("iss",issuer);if(r.state)dest.searchParams.set("state",r.state);
    return redirect(dest.toString());
  }
  const client=form.get("client_id")??"";
  if(path==="/oauth/revoke"){
    const token=form.get("token")??"";if(validNonce(token)){const fp=await digest(token);if(s.tokens[fp]?.client===client)delete s.tokens[fp];}
    return json({});
  }
  if(path!=="/oauth/token")return response(404,"Not found");
  if(!validNonce(client)||!s.clients[client])return failure("invalid_client",401,"OAuth client not registered; reconnect and use dynamic client registration");
  if(form.has("resource")&&form.get("resource")!==aud)return failure("invalid_target",400,"Requested token resource does not match the public MCP endpoint");
  if(count(s.tokens)>254)return failure("token_capacity_reached",429);
  if(form.get("grant_type")==="authorization_code"){
    const raw=form.get("code")??"",fp=await digest(raw),r=s.codes[fp];
    if(!r)return failure("invalid_grant",400,"Authorization code missing, expired or already exchanged; reconnect");
    delete s.codes[fp]; // Original consumes the code even on failed PKCE.
    const verifier=form.get("code_verifier")??"";
    if(r.client!==client||r.redirect!==form.get("redirect_uri")||r.aud!==aud||!/^[A-Za-z0-9._~-]{43,128}$/.test(verifier)||base64url(new Uint8Array(await crypto.subtle.digest("SHA-256",new TextEncoder().encode(verifier))))!==r.challenge)return failure("invalid_grant",400,"Authorization code or PKCE verification failed");
    const result=await issue(s,client,aud,r.scope,r.redirect,now);
    if(result.status===200){s.clients[client].authorized_at??=now;retireSuperseded(s,client,now);}
    return result;
  }
  if(form.get("grant_type")==="refresh_token"){
    const fp=await digest(form.get("refresh_token")??""),r=s.tokens[fp];
    if(!r||r.kind!=="refresh"||r.client!==client||r.aud!==aud)return failure("invalid_grant",400,"Refresh token missing, expired or already rotated; reconnect");
    delete s.tokens[fp];
    return issue(s,client,aud,r.scope,r.callback,now);
  }
  return failure("unsupported_grant_type");
}
export async function oauthState(request,env,storage){
  if(!oauthConfigured(env)||new URL(request.url).origin!==env.MCP_PUBLIC_ORIGIN)return response(503,"Worker OAuth is not provisioned");
  const now=Date.now(),master=await keyFingerprint(env.MCP_OWNER_KEY);
  let s=await storage.get("legacy-oauth-v1");
  if(s===undefined){s=Object.fromEntries(tableNames.map(n=>[n,{}]));}
  else if(!s||tableNames.some(n=>!s[n]||typeof s[n]!=="object"||Array.isArray(s[n])))return response(503,"OAuth state unavailable");
  const before=JSON.stringify(s);
  reconcile(s,master,env.MCP_PUBLIC_ORIGIN,now);
  const result=await processState(s,request,env,now);
  if(JSON.stringify(s)!==before)await storage.put("legacy-oauth-v1",s);
  return result;
}
export async function workerOAuth(request,env){
  const url=new URL(request.url);
  if(!oauthConfigured(env))return response(503,"Worker OAuth is not provisioned");
  if(url.origin!==env.MCP_PUBLIC_ORIGIN)return response(421,"Use the configured MCP server address");
  let body;
  if(request.method==="POST"){
    const limit=url.pathname==="/mcp"?131072:MAX_OAUTH_BODY;
    if(Number(request.headers.get("Content-Length")||0)>limit)return response(413,"Request too large");
    const reader=request.body?.getReader(),parts=[];let size=0;
    if(reader)for(;;){const {done,value}=await reader.read();if(done)break;size+=value.length;if(size>limit){await reader.cancel();return response(413,"Request too large")}parts.push(value);}
    body=await new Blob(parts).arrayBuffer();
  }
  const state=env.MCP_ROUTE.getByName("oauth-state-v1");
  if(url.pathname!=="/mcp")return state.fetch(new Request(request.url,{method:request.method,headers:request.headers,redirect:"manual",...(body!==undefined?{body}:{})}));
  const verified=await state.fetch(new Request(request.url,{method:"GET",headers:request.headers}));
  if(verified.status!==200)return verified;
  if(request.method!=="POST")return response(405,"Use Streamable HTTP POST");
  const info=await verified.json();
  return env.MCP_ROUTE.getByName("android-phone").fetch(new Request("https://relay.internal/server-rpc",{
    method:"POST",body,headers:{"X-Logger-UI-Principal":info.principal,...(info.connector?{"X-Logger-Connector":info.connector,"X-Logger-Key-Generation":info.generation,"X-Logger-Token-Expiry":String(info.expiresAt/1000)}:{})},
  }));
}
