// A narrow budget-only gateway with authenticated push registration. No Firefly write paths.
const json = (body, status = 200) => new Response(JSON.stringify(body), {
  status, headers: { "Content-Type": "application/json; charset=utf-8", "Cache-Control": "no-store", "X-Content-Type-Options": "nosniff" }
});
async function equal(a, b) {
  const enc = new TextEncoder();
  const [left, right] = await Promise.all([a,b].map(x => crypto.subtle.digest("SHA-256", enc.encode(x))));
  const aa = new Uint8Array(left), bb = new Uint8Array(right);
  let diff = 0;
  for (let i = 0; i < aa.length; i++) diff |= aa[i] ^ bb[i];
  return diff === 0;
}
export function monthRange(now, timeZone) {
  const parts = new Intl.DateTimeFormat("en-CA", { timeZone, year: "numeric", month: "2-digit" }).formatToParts(now);
  const y = Number(parts.find(p => p.type === "year").value);
  const m = Number(parts.find(p => p.type === "month").value);
  const month = y + "-" + String(m).padStart(2,"0");
  return { month, start: month + "-01", end: month + "-" + new Date(Date.UTC(y,m,0)).getUTCDate() };
}
function parseMoney(raw, digits) {
  if (typeof raw !== "string" || !/^-?\d+(?:\.\d+)?$/.test(raw) || raw.length > 40) throw Error("Bad amount");
  const [whole, fraction = ""] = raw.replace(/^-/,"").split(".");
  if (fraction.slice(digits).replace(/0/g,"")) throw Error("Precision mismatch");
  const minor = BigInt(whole + fraction.slice(0,digits).padEnd(digits,"0"));
  return raw.startsWith("-") ? -minor : minor;
}
function formatMoney(value, digits) {
  const s = (value < 0n ? -value : value).toString().padStart(digits+1,"0");
  return (value < 0n ? "-" : "") + (digits ? s.slice(0,-digits)+"."+s.slice(-digits) : s);
}
export function projectBudgets(budgets, limits, range, currency) {
  const rows = new Map();
  const names = new Map(budgets.filter(x => x.attributes?.active === true).map(x => [String(x.id),x.attributes.name]));
  for (const entry of limits) {
    const a = entry.attributes;
    if (a.currency_code !== currency || a.start.slice(0,10) !== range.start || a.end.slice(0,10) !== range.end) continue;
    if (!names.has(String(a.budget_id))) continue;
    const digits = a.currency_decimal_places;
    if (!Number.isInteger(digits) || digits < 0 || digits > 6 || !Array.isArray(a.spent)) throw Error("Bad budget limits");
    let spent = 0n;
    for (const row of a.spent) {
      if (row.currency_code !== currency) throw Error("Multi-currency budget not supported");
      spent -= parseMoney(row.sum, digits);
    }
    const limit = parseMoney(a.amount, digits);
    if (limit < 0n || rows.has(String(a.budget_id))) throw Error("Ambiguous budget amount");
    rows.set(String(a.budget_id), {name: names.get(String(a.budget_id)), spent: formatMoney(spent,digits), limit: formatMoney(limit,digits)});
  }
  return [...rows.values()].sort((a,b) => a.name.localeCompare(b.name));
}
async function getPages(origin, path, query, pat, fetchImpl) {
  const result = [];
  for (let page = 1; page <= 10; page++) {
    const u = new URL(origin + path);
    for (const [k,v] of Object.entries({...query, limit: "100", page: String(page)})) u.searchParams.set(k,v);
    const response = await fetchImpl(u, {
      method: "GET", redirect: "error",
      headers: { Authorization: "Bearer " + pat, Accept: "application/vnd.api+json" },
      signal: AbortSignal.timeout(10000)
    });
    if (!response.ok || !response.body) throw Error("Upstream unavailable");
    const reader = response.body.getReader(); const parts=[]; let total=0;
    while(true) { const {value,done}=await reader.read(); if(done)break;
      total+=value.byteLength; if(total>1_000_000){await reader.cancel();throw Error("Upstream too large");} parts.push(value);
    }
    const bytes=new Uint8Array(total); let offset=0;
    for(const part of parts){bytes.set(part,offset);offset+=part.byteLength;}
    const data = JSON.parse(new TextDecoder().decode(bytes));
    if(!Array.isArray(data.data)) throw Error("Bad upstream");
    result.push(...data.data);
    const pages = data.meta?.pagination?.total_pages;
    if (!Number.isInteger(pages)) throw Error("Unverified pagination");
    if (page >= pages) return result;
  }
  throw Error("Too many pages");
}
export async function handle(request, env, fetchImpl = fetch, now = new Date()) {
  const url = new URL(request.url);
  if (!["/budgets","/push/register"].includes(url.pathname) || url.search) return json({error:"Not found"},404);
  if ((url.pathname === "/budgets" && request.method !== "GET") ||
      (url.pathname === "/push/register" && request.method !== "POST")) return json({error:"Method not allowed"},405);
  const mobileSecret = env.WIDGET_TOKEN;
  const pat = env.FIREFLY_PAT;
  if (typeof mobileSecret !== "string" || mobileSecret.length < 32) return json({error:"Not configured"},503);
  const auth = request.headers.get("Authorization") ?? "";
  if (!(await equal(auth, "Bearer " + mobileSecret))) return json({error:"Unauthorized"},401);
  if (url.pathname === "/push/register") return registerDevice(request,env);
  if (!pat) return json({error:"Not configured"},503);
  try {
    const source = new URL(env.FIREFLY_BASE_URL);
    if(source.protocol!=="https:" || source.username || source.password || source.search || source.hash) throw Error("Invalid source");
    const origin=source.toString().replace(/\/+$/,"");
    const range=monthRange(now,env.BUDGET_TIME_ZONE || "Asia/Tokyo");
    const currency=env.BUDGET_CURRENCY || "JPY";
    const query={start:range.start,end:range.end};
    const [budgets,limits]=await Promise.all([
      getPages(origin,"/api/v1/budgets",query,pat,fetchImpl),
      getPages(origin,"/api/v1/budget-limits",query,pat,fetchImpl)
    ]);
    const output = {month:range.month,currency,updated_at:now.toISOString(),budgets:projectBudgets(budgets,limits,range,currency)};
    // Optional push metadata must never prevent a successful budget response.
    try {
      const cfg = publicFirebaseConfig(env);
      if (cfg) output.push_config = cfg;
      const marker = await env.PUSH_STATE?.get("last_sync","json");
      if (marker && validTimestamp(marker.completed_at)) {
        output.last_financial_sync_at = marker.completed_at;
        output.last_financial_sync_status = marker.status;
      }
    } catch { /* preserve budget availability */ }
    return json(output);
  } catch { return json({error:"Budget snapshot unavailable"},502); }
}
// Only the authenticated phone receives its client configuration; never return service credentials.
export function publicFirebaseConfig(env) {
  if (!env.PUSH_STATE || !env.FCM_SERVICE_ACCOUNT || !env.FCM_CLIENT_CONFIG) return null;
  const config = JSON.parse(env.FCM_CLIENT_CONFIG);
  const account = JSON.parse(env.FCM_SERVICE_ACCOUNT);
  const client = config.client?.find(row => row.client_info?.android_client_info?.package_name === "dev.fireflybudget.widget");
  const project_id = config.project_info?.project_id;
  const app_id = client?.client_info?.mobilesdk_app_id;
  const sender_id = config.project_info?.project_number;
  const api_key = client?.api_key?.[0]?.current_key;
  if (![project_id,app_id,sender_id,api_key].every(x => typeof x === "string" && x.length > 0) ||
      project_id !== account.project_id || !/^[a-z][a-z0-9-]{4,62}$/.test(project_id) ||
      !/^\d+$/.test(sender_id) || !app_id.startsWith("1:"+sender_id+":android:")) return null;
  return {project_id,app_id,sender_id,api_key};
}
async function registerDevice(request,env) {
  try {
    const config=publicFirebaseConfig(env);
    if (!config) return json({error:"Push not configured"},503);
    if (!request.headers.get("Content-Type")?.startsWith("application/json")) return json({error:"Expected JSON"},415);
    const length=Number(request.headers.get("Content-Length") ?? 0);
    if (length>4096) return json({error:"Too large"},413);
    const reader = request.body?.getReader();
    if (!reader) return json({error:"Invalid body"},400);
    let chunks=[],size=0;
    while(true) { const {value,done}=await reader.read(); if(done)break; size+=value.byteLength;
      if(size>4096){await reader.cancel();return json({error:"Too large"},413);} chunks.push(value);
    }
    const bytes=new Uint8Array(size);let offset=0;for(const chunk of chunks){bytes.set(chunk,offset);offset+=chunk.length;}
    const body=JSON.parse(new TextDecoder().decode(bytes));
    if(typeof body.token !== "string" || body.token.length < 20 || body.token.length > 2048 ||
       !/^[A-Za-z0-9_:-]+$/.test(body.token) || Object.keys(body).some(k=>k!=="token")) return json({error:"Invalid token"},400);
    // One private recipient per configured gateway. Replace on FCM token rotation.
    await env.PUSH_STATE.put("device",body.token,{expirationTtl:90*24*60*60});
    return json({registered:true});
  } catch { return json({error:"Registration unavailable"},502); }
}
function validTimestamp(s) {
  return typeof s==="string" && /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,3})?Z$/.test(s) && Number.isFinite(Date.parse(s));
}
function b64url(bytes) { return btoa(String.fromCharCode(...bytes)).replace(/=/g,"").replace(/\+/g,"-").replace(/\//g,"_"); }
async function fcmAccessToken(account, fetchImpl) {
  const enc=new TextEncoder(), now=Math.floor(Date.now()/1000);
  const header=b64url(enc.encode(JSON.stringify({alg:"RS256",typ:"JWT"})));
  const payload=b64url(enc.encode(JSON.stringify({iss:account.client_email,scope:"https://www.googleapis.com/auth/firebase.messaging",aud:"https://oauth2.googleapis.com/token",iat:now,exp:now+3600})));
  const pem=account.private_key.replace(/-----BEGIN PRIVATE KEY-----|-----END PRIVATE KEY-----|\s/g,"");
  const key=await crypto.subtle.importKey("pkcs8",Uint8Array.from(atob(pem),c=>c.charCodeAt(0)),{name:"RSASSA-PKCS1-v1_5",hash:"SHA-256"},false,["sign"]);
  const unsigned=header+"."+payload;
  const sig=await crypto.subtle.sign("RSASSA-PKCS1-v1_5",key,enc.encode(unsigned));
  const response=await fetchImpl("https://oauth2.googleapis.com/token",{method:"POST",redirect:"error",headers:{"Content-Type":"application/x-www-form-urlencoded"},body:new URLSearchParams({grant_type:"urn:ietf:params:oauth:grant-type:jwt-bearer",assertion:unsigned+"."+b64url(new Uint8Array(sig))}),signal:AbortSignal.timeout(10000)});
  if(!response.ok)throw Error("FCM authentication unavailable");
  const token=(await response.json()).access_token;
  if(typeof token!=="string" || !token)throw Error("FCM authentication unavailable");
  return token;
}
export async function publishSync(event,env,send=sendFcm) {
  if(!env.PUSH_STATE || !event || event.type!=="finance_sync_completed" ||
     !validTimestamp(event.completed_at) || !["ok","partial"].includes(event.status) ||
     Object.keys(event).some(k=>!["type","completed_at","status"].includes(k))) return;
  const old=await env.PUSH_STATE.get("last_sync","json");
  if(old && Date.parse(old.completed_at)>Date.parse(event.completed_at))return;
  const sent=await env.PUSH_STATE.get("last_sent");
  if(sent===event.completed_at)return;
  await env.PUSH_STATE.put("last_sync",JSON.stringify({completed_at:event.completed_at,status:event.status}));
  const config=publicFirebaseConfig(env);
  const recipient=await env.PUSH_STATE.get("device");
  if(!config || !recipient)return;
  const result=await send(env,recipient,event.completed_at);
  if(result==="unregistered"){
    // Do not delete a token that was replaced during the send.
    if(await env.PUSH_STATE.get("device")===recipient)await env.PUSH_STATE.delete("device");
    return;
  }
  await env.PUSH_STATE.put("last_sent",event.completed_at);
}
async function sendFcm(env,recipient,completedAt,fetchImpl=fetch) {
  const account=JSON.parse(env.FCM_SERVICE_ACCOUNT);
  const token=await fcmAccessToken(account,fetchImpl);
  const response=await fetchImpl("https://fcm.googleapis.com/v1/projects/"+encodeURIComponent(account.project_id)+"/messages:send",{
    method:"POST",redirect:"error",headers:{Authorization:"Bearer "+token,"Content-Type":"application/json"},
    body:JSON.stringify({message:{token:recipient,data:{type:"finance_synced",sync_id:completedAt},android:{priority:"normal",ttl:"86400s",collapse_key:"finance-sync",restricted_package_name:"dev.fireflybudget.widget"}}}),
    signal:AbortSignal.timeout(10000)
  });
  if(response.ok)return "sent";
  if(response.status===404) {
    const result=await response.json().catch(()=>({}));
    if(result.error?.details?.some(d=>d.errorCode==="UNREGISTERED"))return "unregistered";
  }
  throw Error("FCM delivery unavailable");
}
export default { fetch: (request,env) => handle(request,env),
  async queue(batch,env) {
    for(const message of batch.messages) {
      try { await publishSync(message.body,env);message.ack(); }
      catch { message.retry({delaySeconds:60}); }
    }
  }
};
