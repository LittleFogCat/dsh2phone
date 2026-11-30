// Ask the running Host for the plugin's health report through the real typert
// gateway — no browser, no GUI. This is the fastest way to tell "the plugin is
// broken" apart from "the dialog is stale", and it surfaces gateway errors
// (signature-invalid, arguments-invalid, service-unavailable) that the client
// only ever shows as “宿主插件未就绪”.
//
//   node tools/plugin-health-rpc.mjs            cached report (Host caches ~1min)
//   node tools/plugin-health-rpc.mjs --refresh  force a full pass incl. relay
//
// 协议形状与 client.js 的 rpc.call 一致：POST /api/<endpoint>，body
// { type: "client-request", rpcId, method, payload: { args } }。
import { randomUUID } from "node:crypto";
import { env } from "../shared/env.mjs";

const { mintDshCookie, readBrowserSessionSecret } = await import("../dsh2phone-dsh-plugin/dsh-cookie.js");

const AUTHORITY = env("DSH_AUTHORITY", "127.0.0.1:43120");
const refresh = process.argv.includes("--refresh");
const cookie = mintDshCookie({ secret: readBrowserSessionSecret(), authority: AUTHORITY, ttlDays: 1 });

const rpcId = randomUUID();
const res = await fetch(`http://${AUTHORITY}/api/dsh2phone/healthCheck`, {
  method: "POST",
  headers: { "content-type": "application/json", cookie: `${cookie.name}=${cookie.value}` },
  body: JSON.stringify({ type: "client-request", rpcId, method: "dsh2phone/healthCheck", payload: { args: { refresh } } }),
});
if (!res.ok) {
  console.error(`HEALTH RPC FAIL: HTTP ${res.status}（Host 没在 ${AUTHORITY} 上应答）`);
  process.exit(1);
}

const envelope = await res.json();
const result = envelope?.result;
if (result?.ok !== true) {
  const error = result?.error ?? {};
  console.error(`HEALTH RPC FAIL: ${error.code ?? "unknown"} — ${error.message ?? "没有错误详情"}`);
  process.exit(1);
}

const report = result.value ?? {};
const checks = report.checks ?? [];
console.log(`HEALTH RPC PASS: level=${report.level ?? "?"} checks=${checks.length}`);
for (const check of checks) {
  console.log(`- [${check.status}] ${check.title}: ${check.detail}${check.hint === undefined ? "" : `（${check.hint}）`}`);
}
// warn/fail 是链路状态（隧道没起、relay 连不上），不是插件坏了：只报告，不算失败。
if (report.ok !== true) console.log(`结论：插件已就绪，${checks.filter((c) => c.status !== "ok").length} 项链路问题需要处理。`);
