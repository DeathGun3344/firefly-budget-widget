import test from "node:test";
import assert from "node:assert/strict";
import { handle, monthRange, projectBudgets } from "./index.mjs";
const now = new Date("2026-12-31T15:30:00Z");
const range = monthRange(now,"Asia/Tokyo");
const env = { WIDGET_TOKEN:"x".repeat(40), FIREFLY_PAT:"test-only", FIREFLY_BASE_URL:"https://firefly.example.com", BUDGET_CURRENCY:"JPY" };
const b = [{id:"1",attributes:{active:true,name:"Food"}}];
const l = [{id:"5",attributes:{budget_id:"1",currency_code:"JPY",start:"2027-01-01T00:00:00+09:00",end:"2027-01-31T23:59:59+09:00",currency_decimal_places:0,amount:"30000.000000",spent:[{currency_code:"JPY",sum:"-8500.000000"}]}}];
test("month boundary follows Tokyo",()=>assert.deepEqual(range,{month:"2027-01",start:"2027-01-01",end:"2027-01-31"}));
test("only exact monthly budgets; signs and precision",()=>{
  assert.deepEqual(projectBudgets(b,l,range,"JPY"),[{name:"Food",spent:"8500",limit:"30000"}]);
  assert.deepEqual(projectBudgets(b,[{attributes:{...l[0].attributes,end:"2027-12-31"}}],range,"JPY"),[]);
  assert.throws(()=>projectBudgets(b,[...l,...l],range,"JPY"));
});
test("unauthorized and non-GET never call Firefly",async()=>{
  const noFetch=()=>{throw Error("must not call");};
  assert.equal((await handle(new Request("https://widget.example/budgets"),env,noFetch)).status,401);
  assert.equal((await handle(new Request("https://widget.example/budgets",{method:"POST"}),env,noFetch)).status,405);
  assert.equal((await handle(new Request("https://widget.example/admin"),env,noFetch)).status,404);
});
test("GET exposes only budget fields; no arbitrary routes or secret",async()=>{
  const calls=[];
  const response=await handle(new Request("https://widget.example/budgets",{headers:{Authorization:"Bearer "+env.WIDGET_TOKEN}}),env,async(url,options)=>{
    calls.push(url.pathname);
    assert.equal(options.method,"GET");
    assert.equal(options.headers.Authorization,"Bearer test-only");
    return Response.json({data:url.pathname.endsWith("budget-limits")?l:b,meta:{pagination:{total_pages:1}}});
  },now);
  assert.equal(response.status,200);
  assert.equal(response.headers.get("Cache-Control"),"no-store");
  assert.deepEqual(await response.json(),{month:"2027-01",currency:"JPY",updated_at:now.toISOString(),budgets:[{name:"Food",spent:"8500",limit:"30000"}]});
  assert.equal(calls.length,2);
});
