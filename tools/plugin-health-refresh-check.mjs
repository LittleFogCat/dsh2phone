// 回归：健康检查「误报一次就永久挂 ⚠」。
//
// Desktop 和隧道是两条独立的开机启动链（本机实测差约 40s），页面加载那一次
// healthCheck 撞上「隧道还没起来」就会把 ⚠ 和失败横幅钉在界面上，直到手动刷新。
// 这个脚本在真实 GUI 里把**首帧**的 healthCheck 响应替换成一条 fail（模拟那个瞬间），
// 然后断言界面能自己恢复：
//
//   1) 首帧报告为 fail → 账号菜单行出现 ⚠（说明注入生效，界面确实被标记了）；
//   2) 打开配对弹窗 → 客户端会重新取一次报告（Host 现在是 ok）→ 横幅消失。
//
// 用法：node tools/plugin-health-refresh-check.mjs
// 前提：Desktop 在 http://127.0.0.1:43120 运行、本机装了 Edge。
// 若第 2 步横幅不消失且第 3 步打印的真实报告也异常，说明**链路真的断了**，
// 不是界面陈旧——先按报告里的 hint 修链路，再回来跑这个脚本。
import { chromium } from "playwright";
import { accountTrigger, pairMenuItem } from "./gui-entry.mjs";
import { env } from "../shared/env.mjs";

const base = "http://127.0.0.1:43120/";
const { mintDshCookie, readBrowserSessionSecret } = await import("../dsh2phone-dsh-plugin/dsh-cookie.js");
const authCookie = mintDshCookie({
  secret: readBrowserSessionSecret(),
  authority: env("DSH_AUTHORITY", "127.0.0.1:43120"),
  ttlDays: 1,
});

// 形状与 host.js collectHealth() 的报告一致；detail 用文档保留地址风格的假错误。
const FAKE_FAIL = {
  result: {
    ok: true,
    value: {
      at: Date.now(),
      level: "fail",
      ok: false,
      checks: [{
        id: "lan",
        title: "局域网直连通道",
        status: "fail",
        detail: "127.0.0.1:43220 没在监听（ECONNREFUSED）",
        hint: "隧道进程没在运行（回归脚本注入的假报告）",
      }],
    },
  },
};

const browser = await chromium.launch({ channel: "msedge", headless: true });
const context = await browser.newContext({ viewport: { width: 1400, height: 900 } });
await context.addCookies([{
  name: authCookie.name,
  value: authCookie.value,
  domain: "127.0.0.1",
  path: "/",
  httpOnly: true,
  sameSite: "Strict",
}]);

const page = await context.newPage();
const failures = [];
let healthCalls = 0;
let injected = false;
await page.route("**/api/dsh2phone/healthCheck", async (route) => {
  healthCalls += 1;
  if (injected) {
    await route.continue();
    return;
  }
  injected = true;
  await route.fulfill({ status: 200, contentType: "application/json", body: JSON.stringify(FAKE_FAIL) });
});

await page.goto(base, { waitUntil: "domcontentloaded", timeout: 30_000 });
await page.waitForTimeout(9_000); // SPA boot + client 模块注入

const report = { healthCallsAfterLoad: healthCalls, injected, menuRowBefore: null, bannerAfterOpen: null, healthCallsAfterOpen: null };
if (healthCalls === 0) failures.push("页面加载后没有任何 healthCheck 调用：客户端没起来，先跑 plugin-gui-check.mjs");

const trigger = accountTrigger(page);
const row = pairMenuItem(page);
if (await trigger.count()) {
  await trigger.click();
  report.menuRowBefore = ((await row.innerText().catch(() => "")) ?? "").replace(/\s+/g, " ");
  if (!report.menuRowBefore.includes("⚠")) failures.push(`注入 fail 报告后菜单行没有 ⚠：${JSON.stringify(report.menuRowBefore)}`);
  await row.click();
  await page.waitForTimeout(2_000);
  report.bannerAfterOpen = (await page.locator(".d2p-banner").allInnerTexts()).map((text) => text.replace(/\s+/g, " "));
  report.healthCallsAfterOpen = healthCalls;
  if (report.healthCallsAfterOpen <= report.healthCallsAfterLoad) failures.push("打开弹窗没有重新取健康报告：陈旧快照会一直挂着");
  if (report.bannerAfterOpen.length > 0) failures.push(`弹窗仍显示失败横幅（链路可能真的有问题）：${JSON.stringify(report.bannerAfterOpen)}`);
  const close = page.locator(".d2p-close");
  if (await close.count()) await close.first().click();
} else {
  failures.push("账号菜单里没有入口行：先跑 plugin-gui-entry-check.mjs");
}

// 打印真实报告，便于区分「界面修好了」和「链路真的坏了」。
const real = await page.evaluate(async () => {
  const res = await fetch("/api/dsh2phone/healthCheck", {
    method: "POST",
    headers: { "content-type": "application/json" },
    body: JSON.stringify({ type: "client-request", rpcId: crypto.randomUUID(), method: "dsh2phone/healthCheck", payload: { args: { refresh: true } } }),
  });
  const envelope = await res.json();
  return envelope?.result?.value ?? envelope?.result ?? null;
}).catch((err) => ({ error: String(err?.message ?? err) }));
report.realReport = {
  level: real?.level ?? null,
  checks: (real?.checks ?? []).map((check) => `${check.status} ${check.title}: ${check.detail}`),
};

console.log(JSON.stringify(report, null, 2));
await browser.close();
if (failures.length > 0) {
  console.error(`HEALTH REFRESH CHECK FAIL:\n- ${failures.join("\n- ")}`);
  process.exit(1);
}
console.log("HEALTH REFRESH CHECK PASS: 注入的 fail 报告被弹窗内的复核自动清除");
