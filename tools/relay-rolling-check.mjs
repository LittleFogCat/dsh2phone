// 滚动有效期（配对有效期 = 最近一次使用后 N 天）的离线验证：起一个真 relay，
// 用一个假 tunnel 提供 cookie.mint，然后从数据面按不同 cookie/头组合打请求。
//
//   node tools/relay-rolling-check.mjs
//
// 覆盖：闲置过期 403 / 导航到期 302 续期（两枚 cookie）/ 续期后放行 /
// XHR 与 WebSocket 升级不被打断 / 设备 cookie 的 Max-Age 跟着窗口走。
import { spawn } from "node:child_process";
import http from "node:http";
import { createHmac } from "node:crypto";
import { mkdirSync, rmSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { REPO_ROOT } from "../shared/env.mjs";

const DATA_PORT = 13400;
const CONTROL_PORT = 13401;
const KEY = "rolling-check-key";
const IDLE_DAYS = 3;
const DAY = 24 * 3600_000;
const STATE_DIR = join(REPO_ROOT, ".relay-rolling-state");

const results = [];
function check(label, actual, expected) {
  const ok = typeof expected === "function" ? expected(actual) : JSON.stringify(actual) === JSON.stringify(expected);
  results.push({ label, ok, actual, expected: typeof expected === "function" ? "(predicate)" : expected });
  console.log(`${ok ? "ok  " : "FAIL"} ${label}${ok ? "" : ` → ${JSON.stringify(actual)}`}`);
}

const b64url = (value) => Buffer.from(value).toString("base64").replaceAll("+", "-").replaceAll("/", "_").replace(/=+$/u, "");
function fakeDshCookie(expiresAt, name = "dsh-auth-rolling") {
  const body = b64url(JSON.stringify({ version: 1, authority: "127.0.0.1:43120", issuedAt: expiresAt - IDLE_DAYS * DAY, expiresAt }));
  return `${name}=v1.${body}.sig`;
}
const sign = (id) => createHmac("sha256", KEY).update(id).digest("base64url");
const deviceCookie = (id) => `dshdev=${id}.${sign(id)}`;

// ---- registry：一台活跃、一台闲置过期、三台给 401 场景用 ----
rmSync(STATE_DIR, { recursive: true, force: true });
mkdirSync(STATE_DIR, { recursive: true });
const now = Date.now();
const active = "11111111-1111-4111-8111-111111111111";
const idle = "22222222-2222-4222-8222-222222222222";
const stale = "33333333-3333-4333-8333-333333333333";
const staleXhr = "44444444-4444-4444-8444-444444444444";
const dead = "55555555-5555-4555-8555-555555555555";
const old = "66666666-6666-4666-8666-666666666666";
writeFileSync(join(STATE_DIR, "devices.json"), JSON.stringify({
  version: 1,
  devices: [
    { id: active, name: "active", ua: "ua", status: "allow", createdAt: now, lastSeen: now, lastIp: "203.0.113.7" },
    { id: idle, name: "idle", ua: "ua", status: "allow", createdAt: now - 10 * DAY, lastSeen: now - (IDLE_DAYS + 1) * DAY, lastIp: "203.0.113.8" },
    { id: stale, name: "stale", ua: "ua", status: "allow", createdAt: now, lastSeen: now, lastIp: "203.0.113.9" },
    { id: staleXhr, name: "stale-xhr", ua: "ua", status: "allow", createdAt: now, lastSeen: now, lastIp: "203.0.113.9" },
    { id: dead, name: "dead", ua: "ua", status: "allow", createdAt: now, lastSeen: now, lastIp: "203.0.113.9" },
    { id: old, name: "old-tunnel", ua: "ua", status: "allow", createdAt: now, lastSeen: now, lastIp: "203.0.113.9" },
  ],
}, null, 2));

// stdio: "ignore" —— 沙箱禁止管道，只靠端口探活等它起来。
const relay = spawn(process.execPath, [join(REPO_ROOT, "relay/src/relay.mjs")], {
  env: {
    ...process.env,
    RELAY_DATA_PORT: String(DATA_PORT),
    RELAY_CONTROL_PORT: String(CONTROL_PORT),
    RELAY_STATE_DIR: STATE_DIR,
    DSH_TUNNEL_KEY: KEY,
    RELAY_PUBLIC_PREFIX: "/dsh",
  },
  stdio: "ignore",
});

const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
async function waitForRelay() {
  for (let i = 0; i < 60; i += 1) {
    try {
      const res = await fetch(`http://127.0.0.1:${CONTROL_PORT}/healthz`);
      if (res.ok) return;
    } catch { /* not up yet */ }
    await sleep(150);
  }
  throw new Error("relay did not start");
}

function request({ cookie, accept = "text/html,application/xhtml+xml", upgrade, path = "/", fetchMode }) {
  return new Promise((resolve) => {
    const headers = { host: "127.0.0.1:43120", accept };
    if (cookie) headers.cookie = cookie;
    if (fetchMode) headers["sec-fetch-mode"] = fetchMode;
    if (upgrade) {
      headers.connection = "Upgrade";
      headers.upgrade = upgrade;
    }
    const req = http.request({ host: "127.0.0.1", port: DATA_PORT, path, method: "GET", headers }, (res) => {
      let body = "";
      res.on("data", (chunk) => { body += chunk; });
      res.on("end", () => {
        const text = body.replace(/<[^>]*>/g, " ").replace(/\s+/g, " ").trim();
        resolve({
          status: res.statusCode,
          location: res.headers.location,
          setCookie: res.headers["set-cookie"] ?? [],
          body: text.slice(0, 120),
          bodyFull: text,
          href: (body.match(/href="([^"]+)"/u) ?? [])[1],
        });
      });
    });
    req.on("error", (err) => resolve({ status: "error", error: err.message }));
    req.setTimeout(4000, () => { req.destroy(); resolve({ status: "timeout" }); });
    req.end();
  });
}

let tunnel;
try {
  await waitForRelay();

  // ---- 假 tunnel：hello 可带 / 不带 idleDays（不带 = 旧隧道，不认识 cookie.mint）；
  // open 时按 cookie 决定 200 / 401（模拟 DSH 拒绝一枚还没到期的旧 cookie）----
  const { WebSocket } = await import("ws");
  const mints = [];
  const textFrames = [];
  let mintMode = "ok";

  function connectFakeTunnel({ idleDays } = {}) {
    return new Promise((resolve, reject) => {
      const ws = new WebSocket(`ws://127.0.0.1:${CONTROL_PORT}/tunnel`);
      const timer = setTimeout(() => reject(new Error("tunnel hello timeout")), 8000);
      ws.on("open", () => ws.send(JSON.stringify({
        t: "hello",
        key: KEY,
        ...(idleDays === undefined ? {} : { idleDays }),
      })));
      ws.on("message", (data, isBinary) => {
        if (isBinary) {
          const id = data.readUInt32BE(0);
          const request = data.subarray(4).toString("latin1");
          const send = (payload) => {
            const head = Buffer.allocUnsafe(4);
            head.writeUInt32BE(id, 0);
            ws.send(Buffer.concat([head, Buffer.from(payload, "latin1")]), { binary: true });
          };
          if (request.includes("dsh-auth-stale=")) {
            // DSH 对无法验证的 cookie 的真实回答（原文照抄）。
            const body = "dsh web authentication required; reopen the URL printed by dsh web.\n";
            send(`HTTP/1.1 401 Unauthorized\r\ncontent-type: text/plain; charset=utf-8\r\ncontent-length: ${Buffer.byteLength(body)}\r\nconnection: close\r\n\r\n${body}`);
            return;
          }
          send("HTTP/1.1 200 OK\r\ncontent-length: 2\r\nconnection: close\r\n\r\nok");
          return;
        }
        const msg = JSON.parse(data.toString());
        textFrames.push(msg.t);
        if (msg.t === "hello.ok") { clearTimeout(timer); resolve(ws); return; }
        if (msg.t === "cookie.mint") {
          mints.push(msg.reqId);
          if (mintMode === "fail") {
            ws.send(JSON.stringify({ t: "cookie", reqId: msg.reqId, error: "no secret" }));
            return;
          }
          const expiresAt = Date.now() + IDLE_DAYS * DAY;
          ws.send(JSON.stringify({ t: "cookie", reqId: msg.reqId, dshCookie: `${fakeDshCookie(expiresAt)}; Max-Age=${IDLE_DAYS * 24 * 3600}; Path=/; Expires=${new Date(expiresAt).toUTCString()}; HttpOnly; SameSite=Strict`, expiresAt }));
        }
      });
      ws.on("error", reject);
    });
  }

  tunnel = await connectFakeTunnel({ idleDays: IDLE_DAYS });

  const fresh = fakeDshCookie(now + IDLE_DAYS * DAY);
  const expiring = fakeDshCookie(now + 3600_000); // 只剩 1 小时，落在续期窗口里
  // 还没到期（3 天），但 DSH 已经不认它——只有响应窥视能发现。
  const staleCookie = fakeDshCookie(now + IDLE_DAYS * DAY, "dsh-auth-stale");

  // 1) 正常放行
  check("活跃设备 + 新鲜 cookie → 放行", await request({ cookie: `${deviceCookie(active)}; ${fresh}` }), (r) => r.status === 200);

  // 2) 导航 + 快过期的 cookie → 302 续期
  const renewed = await request({ cookie: `${deviceCookie(active)}; ${expiring}` });
  check("导航 + 快过期 cookie → 302", renewed, (r) => r.status === 302 && r.location === "/dsh/");
  check("302 同时下发设备 cookie 与 DSH cookie", renewed.setCookie.length, 2);
  check("设备 cookie 的 Max-Age = 闲置窗口 + 1 天", renewed.setCookie[0], (value) => value.includes(`Max-Age=${(IDLE_DAYS + 1) * 24 * 3600}`));
  check("向 tunnel 发起了 cookie.mint", mints.length, 1);

  // 3) 带着续期后的 cookie 再来 → 放行
  const refreshedDsh = (renewed.setCookie[1] ?? "").split(";")[0];
  const refreshedDev = (renewed.setCookie[0] ?? "").split(";")[0];
  check("续期后带新 cookie → 放行", await request({ cookie: `${refreshedDev}; ${refreshedDsh}` }), (r) => r.status === 200);

  // 4) 闲置过期
  const expired = await request({ cookie: `${deviceCookie(idle)}; ${fresh}` });
  check("闲置超窗 → 403 闲置过期", expired, (r) => r.status === 403 && r.body.includes("闲置"));

  // 5) 未到期但已失效的 cookie：上游 401 → relay 现铸一枚并 302（用户无感）
  const mintedBefore = mints.length;
  const rolled = await request({ cookie: `${deviceCookie(stale)}; ${staleCookie}` });
  check("导航遇到 DSH 401 → 302 续期", rolled, (r) => r.status === 302 && r.location === "/dsh/");
  check("401 续期同时下发两枚 cookie", rolled.setCookie.length, 2);
  check("401 续期向 tunnel 要了 cookie", mints.length, mintedBefore + 1);
  const rolledDsh = (rolled.setCookie[1] ?? "").split(";")[0];
  const rolledDev = (rolled.setCookie[0] ?? "").split(";")[0];
  check("带 401 续期后的 cookie → 放行", await request({ cookie: `${rolledDev}; ${rolledDsh}` }), (r) => r.status === 200);

  // 6) XHR 的 401 原样透传（换成 HTML 会让前端解析失败）
  const xhr401 = await request({ cookie: `${deviceCookie(staleXhr)}; ${staleCookie}`, accept: "application/json", path: "/api/x" });
  check("XHR 401 原样透传", xhr401, (r) => r.status === 401 && r.bodyFull.includes("dsh web authentication"));

  // 7) 旧 tunnel（hello 不带 idleDays）也不认识 cookie.mint：别每次导航白等 3 秒
  tunnel.close();
  tunnel = await connectFakeTunnel({});
  const mintFramesBefore = textFrames.filter((t) => t === "cookie.mint").length;
  const startedAt = Date.now();
  const oldTunnelPage = await request({ cookie: `${deviceCookie(old)}; ${staleCookie}` });
  const waited = Date.now() - startedAt;
  check("旧隧道 → 直接给中文提示页", oldTunnelPage, (r) => r.status === 403 && r.bodyFull.includes("配对已过期"));
  check("旧隧道不再尝试 cookie.mint", textFrames.filter((t) => t === "cookie.mint").length, mintFramesBefore);
  check("旧隧道不等铸造超时（<1s）", waited < 1000, true);

  // 换回会铸 cookie 的隧道，继续后面的场景
  tunnel.close();
  tunnel = await connectFakeTunnel({ idleDays: IDLE_DAYS });

  // 8) 铸不出 cookie → 换成“配对已过期”页，而不是 DSH 的英文提示（放最后：会进入铸造冷却）
  mintMode = "fail";
  const repair = await request({ cookie: `${deviceCookie(dead)}; ${staleCookie}` });
  check("续不上 → 403 配对已过期页", repair, (r) => r.status === 403 && r.bodyFull.includes("配对已过期"));
  check("提示页不再出现 DSH 的英文", repair, (r) => !r.bodyFull.includes("dsh web authentication"));
  check("提示页提供重新配对入口", repair, (r) => r.href === "/dsh/pair?renew=1");

  // 9) 不发 text/html Accept 的内置浏览器：靠 Sec-Fetch-Mode: navigate 兜底
  const viaFetchMode = await request({ cookie: `${deviceCookie(dead)}; ${staleCookie}`, accept: "*/*", fetchMode: "navigate" });
  check("Sec-Fetch-Mode: navigate 也认作导航", viaFetchMode, (r) => r.status === 403 && r.bodyFull.includes("配对已过期"));

  // 10) XHR（Accept 不是 html）不续期、直接放行
  check("XHR 不被打断", await request({ cookie: `${deviceCookie(active)}; ${expiring}`, accept: "application/json" }), (r) => r.status === 200);

  // 11) WebSocket 升级不被打断
  check("WebSocket 升级不被打断", await request({ cookie: `${deviceCookie(active)}; ${expiring}`, upgrade: "websocket" }), (r) => r.status === 200);

  // 12) 未配对
  check("未知设备 → 403", await request({ cookie: "dshdev=deadbeef.bad" }), (r) => r.status === 403 && r.body.includes("未知设备"));

  // 13) /pair?renew=1：设备还在白名单、只是 cookie 失效 → 配对说明页（不是“配对成功”）
  check("?renew=1 显示配对说明页", await request({ cookie: deviceCookie(active), path: "/pair?renew=1" }), (r) => r.status === 200 && r.bodyFull.includes("需要先配对"));
  check("不带 renew 仍是入口页", await request({ cookie: deviceCookie(active), path: "/pair" }), (r) => r.status === 200 && r.bodyFull.includes("配对成功"));
} catch (err) {
  console.error("ROLLING CHECK FAIL:", err?.message ?? err);
  results.push({ label: "harness", ok: false, actual: err?.message ?? String(err) });
} finally {
  try { tunnel?.close(); } catch { /* ignore */ }
  relay.kill();
}

const failed = results.filter((item) => !item.ok);
console.log(JSON.stringify({ passed: results.length - failed.length, failed: failed.length }, null, 2));
if (failed.length > 0) {
  console.error(`ROLLING CHECK FAIL: ${failed.length} 项不通过`);
  process.exit(1);
}
console.log("ROLLING CHECK PASS");
process.exit(0);
