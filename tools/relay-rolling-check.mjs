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
function fakeDshCookie(expiresAt) {
  const body = b64url(JSON.stringify({ version: 1, authority: "127.0.0.1:43120", issuedAt: expiresAt - IDLE_DAYS * DAY, expiresAt }));
  return `dsh-auth-rolling=v1.${body}.sig`;
}
const sign = (id) => createHmac("sha256", KEY).update(id).digest("base64url");
const deviceCookie = (id) => `dshdev=${id}.${sign(id)}`;

// ---- registry：一台活跃、一台闲置过期 ----
rmSync(STATE_DIR, { recursive: true, force: true });
mkdirSync(STATE_DIR, { recursive: true });
const now = Date.now();
const active = "11111111-1111-4111-8111-111111111111";
const idle = "22222222-2222-4222-8222-222222222222";
writeFileSync(join(STATE_DIR, "devices.json"), JSON.stringify({
  version: 1,
  devices: [
    { id: active, name: "active", ua: "ua", status: "allow", createdAt: now, lastSeen: now, lastIp: "203.0.113.7" },
    { id: idle, name: "idle", ua: "ua", status: "allow", createdAt: now - 10 * DAY, lastSeen: now - (IDLE_DAYS + 1) * DAY, lastIp: "203.0.113.8" },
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

function request({ cookie, accept = "text/html,application/xhtml+xml", upgrade, path = "/" }) {
  return new Promise((resolve) => {
    const headers = { host: "127.0.0.1:43120", accept };
    if (cookie) headers.cookie = cookie;
    if (upgrade) {
      headers.connection = "Upgrade";
      headers.upgrade = upgrade;
    }
    const req = http.request({ host: "127.0.0.1", port: DATA_PORT, path, method: "GET", headers }, (res) => {
      let body = "";
      res.on("data", (chunk) => { body += chunk; });
      res.on("end", () => resolve({
        status: res.statusCode,
        location: res.headers.location,
        setCookie: res.headers["set-cookie"] ?? [],
        body: body.replace(/<[^>]*>/g, " ").replace(/\s+/g, " ").trim().slice(0, 120),
      }));
    });
    req.on("error", (err) => resolve({ status: "error", error: err.message }));
    req.setTimeout(4000, () => { req.destroy(); resolve({ status: "timeout" }); });
    req.end();
  });
}

let tunnel;
try {
  await waitForRelay();

  // ---- 假 tunnel：hello 带 idleDays，open 时回一个极小的 200，cookie.mint 现铸 ----
  const { WebSocket } = await import("ws");
  const mints = [];
  tunnel = new WebSocket(`ws://127.0.0.1:${CONTROL_PORT}/tunnel`);
  await new Promise((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error("tunnel hello timeout")), 8000);
    tunnel.on("open", () => tunnel.send(JSON.stringify({ t: "hello", key: KEY, idleDays: IDLE_DAYS })));
    tunnel.on("message", (data, isBinary) => {
      if (isBinary) {
        const id = data.readUInt32BE(0);
        const head = Buffer.from("HTTP/1.1 200 OK\r\ncontent-length: 2\r\nconnection: close\r\n\r\nok");
        tunnel.send(Buffer.concat([(() => { const b = Buffer.allocUnsafe(4); b.writeUInt32BE(id, 0); return b; })(), head]), { binary: true });
        return;
      }
      const msg = JSON.parse(data.toString());
      if (msg.t === "hello.ok") { clearTimeout(timer); resolve(); return; }
      if (msg.t === "cookie.mint") {
        mints.push(msg.reqId);
        const expiresAt = Date.now() + IDLE_DAYS * DAY;
        tunnel.send(JSON.stringify({ t: "cookie", reqId: msg.reqId, dshCookie: `${fakeDshCookie(expiresAt)}; Max-Age=${IDLE_DAYS * 24 * 3600}; Path=/; Expires=${new Date(expiresAt).toUTCString()}; HttpOnly; SameSite=Strict`, expiresAt }));
      }
    });
  });

  const fresh = fakeDshCookie(now + IDLE_DAYS * DAY);
  const expiring = fakeDshCookie(now + 3600_000); // 只剩 1 小时，落在续期窗口里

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

  // 5) XHR（Accept 不是 html）不续期、直接放行
  check("XHR 不被打断", await request({ cookie: `${deviceCookie(active)}; ${expiring}`, accept: "application/json" }), (r) => r.status === 200);

  // 6) WebSocket 升级不被打断
  check("WebSocket 升级不被打断", await request({ cookie: `${deviceCookie(active)}; ${expiring}`, upgrade: "websocket" }), (r) => r.status === 200);

  // 7) 未配对
  check("未知设备 → 403", await request({ cookie: "dshdev=deadbeef.bad" }), (r) => r.status === 403 && r.body.includes("未知设备"));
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
