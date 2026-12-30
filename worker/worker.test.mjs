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

import { publicFirebaseConfig, publishSync } from "./index.mjs";
function mockKv() {
  const map=new Map();
  return {
    map,
    async get(key,type){const v=map.get(key);return v===undefined?null:type==="json"?JSON.parse(v):v;},
    async put(key,value){map.set(key,value);},
    async delete(key){map.delete(key);}
  };
}
const testConfig={project_info:{project_id:"example-firebase",project_number:"123456"},client:[{client_info:{mobilesdk_app_id:"1:123456:android:abc",android_client_info:{package_name:"dev.fireflybudget.widget"}},api_key:[{current_key:"fake-client-key"}]}]};
function pushEnv(){return {...env,PUSH_STATE:mockKv(),FCM_CLIENT_CONFIG:JSON.stringify(testConfig),FCM_SERVICE_ACCOUNT:JSON.stringify({project_id:"example-firebase",client_email:"fake@example.invalid",private_key:"fake-secret"})};}
test("push config exposes only intended public client fields, never service account",()=>{
  const c=publicFirebaseConfig(pushEnv());
  assert.deepEqual(c,{project_id:"example-firebase",app_id:"1:123456:android:abc",sender_id:"123456",api_key:"fake-client-key"});
  assert.ok(!JSON.stringify(c).includes("fake-secret"));
});
test("registration requires widget credential; stores one scoped recipient",async()=>{
  const e=pushEnv();
  const req=(authorized,body)=>new Request("https://widget.example/push/register",{method:"POST",headers:{"Content-Type":"application/json",...(authorized?{Authorization:"Bearer "+env.WIDGET_TOKEN}:{})},body:JSON.stringify(body)});
  assert.equal((await handle(req(false,{token:"a".repeat(64)}),e)).status,401);
  assert.equal(e.PUSH_STATE.map.size,0);
  assert.equal((await handle(req(true,{token:"a".repeat(64),path:"/api/v1/accounts"}),e)).status,400);
  assert.equal((await handle(req(true,{token:"a".repeat(64)}),e)).status,200);
  assert.equal(await e.PUSH_STATE.get("device"),"a".repeat(64));
});
test("completion publishes only once and protects newer sync state from older events",async()=>{
  const e=pushEnv(), messages=[];
  await e.PUSH_STATE.put("device","token");
  const send=async(_env,token,time)=>{messages.push({token,time});return "sent";};
  const event={type:"finance_sync_completed",completed_at:"2026-12-30T08:00:00Z",status:"ok"};
  await publishSync(event,e,send);
  await publishSync(event,e,send);
  await publishSync({...event,completed_at:"2026-12-30T02:00:00Z"},e,send);
  assert.equal(messages.length,1);
  assert.equal((await e.PUSH_STATE.get("last_sync","json")).completed_at,event.completed_at);
  await publishSync({...event,completed_at:"2026-12-30T14:00:00Z",status:"partial"},e,send);
  assert.equal(messages.length,2);
});
test("a completion marker survives temporary push delivery failure",async()=>{
  const e=pushEnv();
  await e.PUSH_STATE.put("device","token");
  const event={type:"finance_sync_completed",completed_at:"2026-12-30T08:00:00Z",status:"partial"};
  await assert.rejects(publishSync(event,e,async()=>{throw Error("temporary outage");}));
  assert.equal((await e.PUSH_STATE.get("last_sync","json")).status,"partial");
  assert.equal(await e.PUSH_STATE.get("last_sent"),null);
});
