// A narrow, read-only gateway. Never forwards a client-supplied origin, path or Firefly credential.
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
  if (url.pathname !== "/budgets" || url.search) return json({error:"Not found"},404);
  if (request.method !== "GET") return json({error:"Method not allowed"},405);
  const mobileSecret = env.WIDGET_TOKEN;
  const pat = env.FIREFLY_PAT;
  if (typeof mobileSecret !== "string" || mobileSecret.length < 32) return json({error:"Not configured"},503);
  const auth = request.headers.get("Authorization") ?? "";
  if (!(await equal(auth, "Bearer " + mobileSecret))) return json({error:"Unauthorized"},401);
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
    return json({month:range.month,currency,updated_at:now.toISOString(),budgets:projectBudgets(budgets,limits,range,currency)});
  } catch { return json({error:"Budget snapshot unavailable"},502); }
}
export default { fetch: (request,env) => handle(request,env) };
