// dsh2phone relay v2 — public gate on the server (behind nginx, docker-compose).
//
// Data plane (:3200, behind nginx /dsh/ and /dsh-pair):
//   - peeks the HTTP request headers of every connection,
//   - rejects public token usage (?token=) — the token is never valid here,
//   - enforces the device allowlist: a valid `dshdev` cookie signed with the
//     tunnel key AND status=allow is required, everything else gets 403,
//   - expires devices by idle time: a device that has not been seen for
//     `idleDays` (announced by the tunnel, = DSH2PHONE_TTL_DAYS) is refused and
//     must pair again — so "配对有效期" is a rolling window, not a fixed date,
//   - rolls both cookies: when a navigation arrives with a DSH cookie close to
//     expiry (or missing), it asks the tunnel to mint a fresh one and answers a
//     302 that sets device + DSH cookies, so an actively used phone never has
//     to re-pair,
//   - serves the pairing endpoint (/pair): consumes a one-time pairing code,
//     asks the PC owner for confirmation through the control plane, and on
//     approval registers the device and sets device + DSH cookies.
//   - approved connections are then forwarded byte-transparently (unchanged),
//     except that a navigation answered with DSH's own 401 page is replaced by
//     a Chinese "配对已过期，请重新配对" page — the raw one-liner is a dead end
//     on a phone. When the tunnel can still mint, the page is pre-empted by a
//     302 + fresh cookie instead (a stale cookie whose signature no longer
//     matches never trips the expiry-based renewal).
//
// Control plane (:3201, /tunnel for the PC tunnel, /tunnel?mode=admin style
// hello for management connections, /healthz):
//   text frames   JSON: hello/hello.ok/open/close/pair.*/devices.*/lan.announce/
//                       cookie.mint → cookie
//   binary frames [4B stream id BE][payload bytes]
//
// LAN direct: the tunnel announces a local HTTPS edge ({t:"lan.announce",
// lan:{port, fp, ips}} or lan:null); paired devices read it back from the data
// plane at GET /dsh-lan (public URL /dsh/dsh-lan, behind the device gate) so
// the phone App can reach the PC directly when it is on the same LAN.
import http from "node:http";
import net from "node:net";
import { randomBytes, createHmac } from "node:crypto";
import { readFileSync, writeFileSync, mkdirSync, existsSync } from "node:fs";
import { join } from "node:path";
import { WebSocketServer } from "ws";

// Local runs read <repo>/.env; the container image has no shared/ directory in
// its build context and gets its variables from docker-compose's env_file.
try {
  await import("../../shared/env.mjs");
} catch { /* container build context */ }

const DATA_PORT = Number(process.env.RELAY_DATA_PORT ?? 3200);
const CONTROL_PORT = Number(process.env.RELAY_CONTROL_PORT ?? 3201);
const TUNNEL_KEY = process.env.DSH_TUNNEL_KEY ?? "";
const STATE_DIR = process.env.RELAY_STATE_DIR ?? join(process.cwd(), "state");
const PUBLIC_PREFIX = process.env.RELAY_PUBLIC_PREFIX ?? "/dsh";
const PING_INTERVAL_MS = 25_000;
const PONG_TIMEOUT_MS = 10_000;
const PAIR_CODE_TTL_MS = 5 * 60_000;
const PAIR_CONFIRM_TIMEOUT_MS = 120_000;
const REGISTRY_PATH = join(STATE_DIR, "devices.json");
const DEVICE_COOKIE = "dshdev";
const HEADER_PEEK_CAP = 64 * 1024;
const DAY_MS = 24 * 3600_000;
// 配对有效期（滚动窗口）：由 tunnel 在 hello 里通告（= DSH2PHONE_TTL_DAYS）。
// 旧 tunnel 不带这个字段时按 30 天算，行为与改动前一致。
const DEFAULT_IDLE_DAYS = 30;
const MAX_IDLE_DAYS = 365;
// 续期要在到期前完成，否则手机端会先失效。窗口取寿命的 1/4（最多 1 天），
// 这样 ttlDays 很小时也不会出现“刚续完又要续”的 302 循环。
const RENEW_AHEAD_RATIO = 0.25;
const COOKIE_MINT_TIMEOUT_MS = 3_000;
// 旧 tunnel 不认识 cookie.mint（或不回包）时，别让每次导航都白等 3 秒：
// 失败后冷却一分钟，期间照常转发、由 DSH 自己拒绝过期 cookie。
const MINT_COOLDOWN_MS = 60_000;
// 同一设备 30 秒内只续期一次：浏览器若把新 cookie 丢了（隐私模式、策略拦截），
// 没有这道闸就会 302 无限循环。
const RENEW_MIN_INTERVAL_MS = 30_000;

if (!TUNNEL_KEY) {
  console.error("[relay] DSH_TUNNEL_KEY is required (docker env_file or .env)");
  process.exit(1);
}
mkdirSync(STATE_DIR, { recursive: true });

// ---------- device registry ----------
/** @type {Map<string, any>} */
const devices = new Map();
if (existsSync(REGISTRY_PATH)) {
  try {
    const parsed = JSON.parse(readFileSync(REGISTRY_PATH, "utf8"));
    for (const d of parsed.devices ?? []) devices.set(d.id, d);
    console.log(`[relay] loaded ${devices.size} device(s) from registry`);
  } catch (e) {
    console.error(`[relay] registry unreadable, starting empty: ${e.message}`);
  }
}
let saveTimer = null;
function saveRegistry() {
  clearTimeout(saveTimer);
  saveTimer = setTimeout(() => {
    try {
      writeFileSync(REGISTRY_PATH, JSON.stringify({ version: 1, devices: [...devices.values()] }, null, 2));
    } catch (e) {
      console.error(`[relay] registry save failed: ${e.message}`);
    }
  }, 250);
}
function deviceSummary(d) {
  const { id, name, ua, status, createdAt, lastSeen, lastIp } = d;
  return { id, name, ua, status, createdAt, lastSeen, lastIp };
}
function sign(v) {
  return createHmac("sha256", TUNNEL_KEY).update(v).digest().toString("base64url");
}
function deviceCookieValue(id) {
  return `${id}.${sign(id)}`;
}
function parseDeviceCookie(cookieHeader) {
  if (typeof cookieHeader !== "string") return undefined;
  // Callers pass either the raw header value or the whole `cookie: ...` line;
  // strip an optional header-name prefix so both forms parse the same way.
  const headerValue = cookieHeader.replace(/^\s*cookie\s*:/iu, "");
  for (const segment of headerValue.split(";")) {
    const at = segment.indexOf("=");
    if (at === -1 || segment.slice(0, at).trim() !== DEVICE_COOKIE) continue;
    const value = segment.slice(at + 1).trim();
    const dot = value.lastIndexOf(".");
    if (dot === -1) return undefined;
    const id = value.slice(0, dot);
    const sig = value.slice(dot + 1);
    const expected = Buffer.from(sign(id));
    const actual = Buffer.from(sig);
    if (expected.byteLength !== actual.byteLength || !expected.equals(actual)) return undefined;
    return id;
  }
  return undefined;
}

// ---------- rolling validity (配对有效期 = 最近一次使用后 idleDays 天) ----------
/** DSH cookie 的到期时间（只解码不验签：仅用来决定何时续期，真伪由 DSH 判定）。 */
function dshCookieExpiry(cookieHeader) {
  if (typeof cookieHeader !== "string") return undefined;
  const headerValue = cookieHeader.replace(/^\s*cookie\s*:/iu, "");
  for (const segment of headerValue.split(";")) {
    const at = segment.indexOf("=");
    if (at === -1 || !segment.slice(0, at).trim().startsWith("dsh-auth-")) continue;
    const parts = segment.slice(at + 1).trim().split(".");
    if (parts.length !== 3 || parts[0] !== "v1") continue;
    try {
      const json = Buffer.from(parts[1].replaceAll("-", "+").replaceAll("_", "/"), "base64").toString("utf8");
      const payload = JSON.parse(json);
      if (Number.isFinite(payload?.expiresAt)) return payload.expiresAt;
    } catch { /* 畸形 cookie 当缺失处理，交给续期流程 */ }
  }
  return undefined;
}

/** 续期窗口：寿命的 1/4，最多 1 天。 */
function renewalWindowMs() {
  return Math.min(DAY_MS, (tunnelIdleDays * DAY_MS) * RENEW_AHEAD_RATIO);
}

function needsDshCookieRenewal(cookieHeader, now = Date.now()) {
  if (!tunnelMints) return false;
  if (now < mintCooldownUntil) return false;
  const expiry = dshCookieExpiry(cookieHeader);
  return expiry === undefined || expiry - now <= renewalWindowMs();
}

/** 闲置过期：lastSeen 早于窗口。老注册表没有时间戳时按“不过期”处理。 */
function deviceIdleExpired(device, now = Date.now()) {
  const last = Number(device?.lastSeen ?? device?.createdAt);
  if (!Number.isFinite(last) || last <= 0) return false;
  return now - last > tunnelIdleDays * DAY_MS;
}

/** 设备 cookie：Max-Age 跟着闲置窗口走（多留 1 天余量，续期永远发生在它过期之前）。 */
function deviceCookieHeader(id, now = Date.now()) {
  const maxAge = (tunnelIdleDays + 1) * 24 * 3600;
  return `${DEVICE_COOKIE}=${deviceCookieValue(id)}; Max-Age=${maxAge}; Path=/; Expires=${new Date(now + maxAge * 1000).toUTCString()}; HttpOnly; SameSite=Lax`;
}

/** 302 到同一地址并下发新 cookie；浏览器跟随后带着新 cookie 重新进来。 */
function redirectRespond(socket, location, cookies) {
  const head = [
    "HTTP/1.1 302 Found",
    `location: ${location}`,
    "cache-control: no-store",
    "connection: close",
    ...cookies.map((cookie) => `set-cookie: ${cookie}`),
    "content-length: 0",
    "",
    "",
  ].join("\r\n");
  socket.end(head);
}

/** 向 tunnel 要一枚新铸的 DSH cookie（PC 才有密钥）。 */
function requestDshCookie() {
  if (tunnel?.readyState !== 1) return Promise.reject(new Error("tunnel offline"));
  const reqId = `mint-${mintSeq++}`;
  return new Promise((resolve, reject) => {
    const timer = setTimeout(() => {
      pendingMints.delete(reqId);
      reject(new Error("tunnel mint timeout"));
    }, COOKIE_MINT_TIMEOUT_MS);
    pendingMints.set(reqId, { resolve, reject, timer });
    try {
      sendText({ t: "cookie.mint", reqId });
    } catch (err) {
      clearTimeout(timer);
      pendingMints.delete(reqId);
      reject(err);
    }
  });
}

function rejectPendingMints(reason) {
  for (const [reqId, pending] of pendingMints) {
    clearTimeout(pending.timer);
    pending.reject(new Error(reason));
    pendingMints.delete(reqId);
  }
}

/**
 * 浏览器可见的地址：nginx 会把 /dsh 前缀剥掉再转发，回给浏览器的 location 必须
 * 补回来（落地页的“进入 DSH”用的是同一个 PUBLIC_PREFIX）。直连数据面时路径已带
 * 前缀，原样返回。
 */
function publicLocation(target) {
  if (typeof target !== "string" || !target.startsWith("/") || /[\r\n]/u.test(target)) return undefined;
  if (target === PUBLIC_PREFIX || target.startsWith(`${PUBLIC_PREFIX}/`)) return target;
  return `${PUBLIC_PREFIX}${target}`;
}

/**
 * 续期：向 tunnel 要一枚新 cookie，302 回原地址并同时续上设备 cookie。
 * 返回 true 表示已经应答（调用方直接 return）；false 表示续不上，让请求照常转发。
 */
async function renewCookies(socket, device, target, cookieHeader) {
  const location = publicLocation(target);
  if (location === undefined) return false;
  const now = Date.now();
  if (now - (lastRenewAt.get(device.id) ?? 0) < RENEW_MIN_INTERVAL_MS) return false;
  let minted;
  try {
    minted = await requestDshCookie();
  } catch (err) {
    mintCooldownUntil = Date.now() + MINT_COOLDOWN_MS;
    console.log(`[relay] cookie renewal skipped: ${err?.message ?? err}`);
    return false;
  }
  const expiresAt = Number(minted?.expiresAt);
  const current = dshCookieExpiry(cookieHeader);
  // 新 cookie 必须真的把到期时间往后推了，否则会 302 死循环（时钟偏差、ttl 太小）。
  if (!Number.isFinite(expiresAt) || expiresAt - now <= renewalWindowMs()) return false;
  if (current !== undefined && expiresAt <= current) return false;
  lastRenewAt.set(device.id, now);
  redirectRespond(socket, location, [deviceCookieHeader(device.id, now), minted.dshCookie]);
  console.log(`[relay] cookies rolled for ${device.name ?? device.id.slice(0, 8)} (dsh expires ${new Date(expiresAt).toISOString()})`);
  return true;
}

// ---------- tunnel / admin connections ----------
/** @type {import("ws").WebSocket | null} */
let tunnel = null;
let tunnelPing = null;
/** @type {Set<import("ws").WebSocket>} */
const controlConns = new Set();
let nextStreamId = 1;
/** @type {Map<number, net.Socket>} */
const streams = new Map();
let pendingPair = null; // { code, expiresAt, ws, timer }
// LAN direct announcement from the tunnel (null = no edge / cleared).
let tunnelLan = null;
// 滚动有效期：tunnel 通告的闲置窗口（天），以及在途的 cookie.mint 请求。
let tunnelIdleDays = DEFAULT_IDLE_DAYS;
// 旧 tunnel 的 hello 不带 idleDays——cookie.mint 和它是同一版加的，所以“没通告
// idleDays”就等于“铸不出 cookie”。别为它每次导航都白等 3 秒铸造超时。
let tunnelMints = false;
/** @type {Map<string, { resolve: (msg: any) => void, reject: (err: Error) => void, timer: NodeJS.Timeout }>} */
const pendingMints = new Map();
let mintSeq = 1;
// 铸造失败后的冷却截止时间（见 MINT_COOLDOWN_MS）。
let mintCooldownUntil = 0;
/** 最近一次续期成功的时刻，按设备 id（见 RENEW_MIN_INTERVAL_MS）。 */
const lastRenewAt = new Map();

// LAN 直连通告只接受一个很小的固定结构；多余或畸形字段一律丢弃，
// 避免把未经校验的内容塞进 /dsh-lan 响应。
function sanitizeLan(lan) {
  if (lan === null || lan === undefined) return null;
  if (typeof lan !== "object") return null;
  const port = Number(lan.port);
  const fp = typeof lan.fp === "string" ? lan.fp.toLowerCase() : "";
  const rawIps = Array.isArray(lan.ips) ? lan.ips : [];
  const ips = [];
  for (const ip of rawIps) {
    if (typeof ip !== "string") continue;
    const trimmed = ip.trim().toLowerCase();
    // IPv4 / IPv6（含方括号形式）的最小合法性检查；主机名不允许（tunnel 只通告地址）。
    if (!/^[0-9a-f.:[\]]{3,45}$/u.test(trimmed)) continue;
    if (ips.length >= 8) break;
    if (!ips.includes(trimmed)) ips.push(trimmed);
  }
  if (!Number.isInteger(port) || port < 1 || port > 65535) return null;
  if (!/^[0-9a-f]{64}$/u.test(fp)) return null;
  if (ips.length === 0) return null;
  return { port, fp, ips };
}

function killTunnel(reason) {
  if (tunnelPing) { clearInterval(tunnelPing); tunnelPing = null; }
  if (!tunnel) return;
  const dead = tunnel;
  tunnel = null;
  tunnelLan = null;
  tunnelMints = false;
  rejectPendingMints("tunnel dropped");
  for (const [id, sock] of streams) {
    sock.destroy();
    streams.delete(id);
  }
  sniffing.clear();
  try { dead.close(1011, reason); } catch { /* already closing */ }
  console.log(`[relay] tunnel dropped: ${reason}`);
}
function sendText(obj) {
  if (tunnel?.readyState === 1) tunnel.send(JSON.stringify(obj));
}
function sendData(id, chunk) {
  if (tunnel?.readyState !== 1) return;
  const head = Buffer.allocUnsafe(4);
  head.writeUInt32BE(id, 0);
  tunnel.send(Buffer.concat([head, chunk]), { binary: true });
}
function broadcast(obj) {
  for (const ws of controlConns) if (ws.readyState === 1) ws.send(JSON.stringify(obj));
}
function notifyDeviceChange() {
  broadcast({ t: "devices", devices: [...devices.values()].map(deviceSummary) });
}

// ---------- HTTP helpers for relay-generated responses ----------
// Gate pages (unknown device / denied / token use) are plain HTML, so they must
// opt into `color-scheme` themselves; otherwise a phone in dark mode gets a
// bright white flash page that ignores the OS theme.
const DENY_CSS = `
:root{color-scheme:light dark}
body{margin:0;min-height:100vh;display:grid;place-items:center;padding:24px;text-align:center;
  font-family:system-ui,-apple-system,"Segoe UI",Roboto,"PingFang SC","Microsoft YaHei",sans-serif;
  background:#f5f6f8;color:#1b1d21}
main{max-width:24rem}
h1{font-size:1.2rem;margin:0 0 10px}
p{margin:0 0 8px;line-height:1.55;font-size:.925rem;color:#5b6169}
p.hint{opacity:.72}
@media (prefers-color-scheme:dark){body{background:#141518;color:#e8eaed}p{color:#a7adb6}}`;
function httpRespond(socket, status, title, htmlBody, extraHeaders = []) {
  const body = `<!doctype html><html lang="zh-CN"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>${title}</title><style>${DENY_CSS}</style></head><body><main><h1>${title}</h1>${htmlBody}</main></body></html>`;
  const head = [
    `HTTP/1.1 ${status}`,
    "content-type: text/html; charset=utf-8",
    "cache-control: no-store",
    "connection: close",
    ...extraHeaders,
    `content-length: ${Buffer.byteLength(body)}`,
    "",
    "",
  ].join("\r\n");
  socket.end(head + body);
}
function denyPage(reason, hint = "") {
  return `<p>${reason}</p>${hint ? `<p class="hint">${hint}</p>` : ""}`;
}

/** Send a complete HTML document (no wrapper); used by the phone entry pages. */
function pageRespond(socket, status, html, extraHeaders = []) {
  const head = [
    `HTTP/1.1 ${status}`,
    "content-type: text/html; charset=utf-8",
    "cache-control: no-store",
    "connection: close",
    ...extraHeaders,
    `content-length: ${Buffer.byteLength(html)}`,
    "",
    "",
  ].join("\r\n");
  socket.end(head + html);
}

/** JSON answer for the LAN-direct info endpoint. */
function jsonRespond(socket, body) {
  const head = [
    "HTTP/1.1 200",
    "content-type: application/json; charset=utf-8",
    "cache-control: no-store",
    "connection: close",
    `content-length: ${Buffer.byteLength(body)}`,
    "",
    "",
  ].join("\r\n");
  socket.end(head + body);
}

// ---------- phone entry pages (landing / waiting) ----------
function escapeHtml(value) {
  return String(value ?? "").replace(/[&<>"']/gu, (ch) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[ch]));
}

const PAGE_CSS = `
:root{color-scheme:light dark}
*{box-sizing:border-box}
body{margin:0;min-height:100vh;display:flex;align-items:center;justify-content:center;padding:24px;
  font-family:system-ui,-apple-system,"Segoe UI",Roboto,"Helvetica Neue",Arial,"PingFang SC","Microsoft YaHei",sans-serif;
  background:#f5f6f8;color:#1b1d21}
@media (prefers-color-scheme:dark){body{background:#141518;color:#e8eaed}}
main{width:100%;max-width:24rem;background:#fff;border-radius:16px;padding:28px 22px;
  box-shadow:0 12px 32px rgba(0,0,0,.10);text-align:center}
@media (prefers-color-scheme:dark){main{background:#1e2024;box-shadow:0 12px 32px rgba(0,0,0,.45)}}
h1{font-size:1.25rem;margin:0 0 8px}
p{margin:0 0 10px;line-height:1.55;font-size:.925rem;color:#5b6169}
@media (prefers-color-scheme:dark){p{color:#a7adb6}}
.device{font-weight:600;color:inherit}
.enter{display:block;margin:22px 0 18px;padding:15px 18px;border-radius:12px;background:#2f6df6;color:#fff;
  text-decoration:none;font-size:1.05rem;font-weight:600}
.enter:active{transform:scale(.99)}
.tip{margin-top:8px;padding-top:16px;border-top:1px solid rgba(128,128,128,.25);text-align:left}
.tip h2{font-size:.9rem;margin:0 0 6px}
.tip p{font-size:.85rem;margin:0}
.muted{font-size:.78rem;margin-top:16px;color:#8a9099}
.state{font-size:2rem;margin:0 0 6px}
`;

function pageShell(title, content, head = "") {
  return `<!doctype html><html lang="zh-CN"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover">
<meta name="theme-color" content="#f5f6f8" media="(prefers-color-scheme: light)">
<meta name="theme-color" content="#141518" media="(prefers-color-scheme: dark)">
<meta name="apple-mobile-web-app-capable" content="yes">
<meta name="mobile-web-app-capable" content="yes">
<title>${escapeHtml(title)}</title><style>${PAGE_CSS}</style>${head}</head><body><main>${content}</main></body></html>`;
}

function landingPage(name) {
  return pageShell("已连接 DSH", `
<p class="state">✅</p>
<h1>配对成功</h1>
<p><span class="device">${escapeHtml(name)}</span> 已加入设备白名单。</p>
<a class="enter" href="${PUBLIC_PREFIX}/">进入 DSH</a>
<div class="tip">
  <h2>把 DSH 加到主屏幕</h2>
  <p id="how">在浏览器菜单中选择“添加到主屏幕”。</p>
</div>
<p class="muted">本页可收藏。已配对设备再次打开本页，仍会显示“进入 DSH”。</p>
<script>
(function () {
  // Keep "add to home screen" bookmarks clean: drop the one-time code.
  if (location.search) history.replaceState(null, "", location.pathname);
  var ua = navigator.userAgent || "";
  var el = document.getElementById("how");
  if (!el) return;
  if (/iPhone|iPad|iPod/i.test(ua)) el.innerHTML = "点 Safari 底部的 <b>分享</b> 按钮，选择 <b>添加到主屏幕</b>。";
  else if (/Android/i.test(ua)) el.innerHTML = "点 Chrome 右上角的 <b>⋮</b> 菜单，选择 <b>添加到主屏幕</b>。";
  else el.innerHTML = "在浏览器菜单中选择 <b>添加到主屏幕</b>。";
})();
</script>`);
}

function waitingPage() {
  return pageShell("等待配对", `
<p class="state">📱</p>
<h1>需要先配对</h1>
<p>请在这台电脑上打开 DSH，点击左下角的 <b>“配对手机”</b>，再用手机扫描弹出的二维码。</p>
<p class="muted">二维码 5 分钟内有效；配对成功后本页会变成“进入 DSH”入口。</p>`);
}

/** DSH 拒绝了这台设备的浏览器 cookie：手机上看不到地址栏，只能给一条明路。 */
function repairPage() {
  return pageShell("配对已过期", `
<p class="state">🔗</p>
<h1>配对已过期</h1>
<p>这台设备在电脑端的登录授权已经失效，需要重新配对一次。</p>
<a class="enter" href="${PUBLIC_PREFIX}/pair?renew=1">重新配对</a>
<div class="tip">
  <h2>怎么重新配对</h2>
  <p>在电脑上打开 DSH，点左下角账号菜单里的 <b>“配对手机”</b>，再用这台手机扫描弹出的二维码。</p>
  <p>电脑端刚重启过的话，也可以直接刷新本页：授权会自动续上，不必重新扫码。</p>
</div>`);
}

// ---------- pairing ----------
function pairRequest(ws, code, { ua, ip, existing }) {
  return new Promise((resolve) => {
    const reqId = randomBytes(8).toString("hex");
    const onMessage = (data) => {
      let msg;
      try { msg = JSON.parse(data.toString()); } catch { return; }
      if (msg.t === "pair.response" && msg.reqId === reqId) {
        ws.off("message", onMessage);
        resolve(msg);
      }
    };
    ws.on("message", onMessage);
    const timer = setTimeout(() => {
      ws.off("message", onMessage);
      resolve({ approved: false, expired: true });
    }, PAIR_CONFIRM_TIMEOUT_MS);
    ws.once("close", () => {
      clearTimeout(timer);
      ws.off("message", onMessage);
      resolve({ approved: false, expired: true });
    });
    ws.send(JSON.stringify({
      t: "pair.request", reqId, code, ua, ip,
      ...(existing === undefined ? {} : { existing }),
    }));
  });
}

async function handlePair(socket, target, ip, ua, cookieHeader) {
  const u = new URL(target, "http://x");
  const code = u.searchParams.get("code") ?? "";
  // “配对已过期”页上的按钮会带 ?renew=1：设备还在白名单里，但 DSH cookie 已经
  // 不能用了，这里必须给配对说明，而不是再显示一次“配对成功”。
  const renewRequested = u.searchParams.get("renew") === "1";

  // Already paired: /dsh-pair doubles as the phone's entry page, so a paired
  // device gets the landing page without a code. With a code we fall through to
  // the confirmation round-trip, because only the PC can mint a fresh DSH cookie
  // — and the device identity is reused instead of registering a duplicate.
  // 闲置过期的设备按“未配对”对待：落地页显示配对说明，重新扫码会刷新 lastSeen。
  const knownId = parseDeviceCookie(cookieHeader);
  const known = knownId !== undefined ? devices.get(knownId) : undefined;
  const knownUsable = known !== undefined && known.status === "allow" && !deviceIdleExpired(known);
  if (knownUsable && !code && !renewRequested) {
    known.lastSeen = Date.now();
    known.lastIp = ip;
    saveRegistry();
    // 不要在这之后 socket.destroy()：pageRespond 里的 end() 还没把
    // Content-Length 指定的字节刷完就 destroy 会触发 net::ERR_CONTENT_LENGTH_MISMATCH。
    pageRespond(socket, 200, landingPage(known.name ?? "此设备"));
    return;
  }
  if (!code) {
    pageRespond(socket, 200, waitingPage());
    return;
  }
  if (!pendingPair || pendingPair.code !== code || Date.now() > pendingPair.expiresAt || pendingPair.ws.readyState !== 1) {
    httpRespond(socket, 403, "配对失败", denyPage("配对码无效或已过期。", "请在这台电脑上打开 DSH → 左下角“配对手机”，重新生成二维码后扫码。"));
    return;
  }
  const answer = await pairRequest(pendingPair.ws, code, {
    ua,
    ip,
    existing: known === undefined ? undefined : { id: known.id, name: known.name },
  });
  if (!answer.approved) {
    httpRespond(socket, 403, "配对被拒绝", denyPage(answer.expired ? "确认超时或会话中断。" : "电脑端拒绝了这个设备。"));
    return;
  }
  // Deduplicate: one registry row per device. The device cookie is the exact
  // identity (works even when the phone later reports a different UA string —
  // Chrome's reduced UA does); the UA fallback keeps a re-scan from duplicating
  // when the cookie is missing (cleared, in-app browser, first time after the
  // cookie policy change).
  const partner = known ?? [...devices.values()].find((d) => d.ua === ua);
  const id = partner?.id ?? answer.device?.id ?? randomBytes(8).toString("hex");
  const name = answer.device?.name ?? partner?.name ?? "unknown device";
  const prior = devices.get(id);
  devices.set(id, {
    id, name, ua,
    status: "allow",
    createdAt: prior?.createdAt ?? Date.now(),
    lastSeen: Date.now(),
    lastIp: ip,
  });
  saveRegistry();
  const cookies = [
    // SameSite=Lax (not Strict): the pairing link is opened as a top-level
    // navigation from the camera / another app, and a Strict cookie would not be
    // sent — the relay would see an anonymous request and register a duplicate.
    // Max-Age 跟着滚动窗口走（闲置 N 天才失效，不是配对日 + N 天）。
    deviceCookieHeader(id),
  ];
  if (typeof answer.dshCookie === "string" && answer.dshCookie.length > 0 && answer.dshCookie.length < 4096) {
    cookies.push(answer.dshCookie);
  }
  console.log(prior
    ? `[relay] device re-paired (deduplicated): ${name} (${id.slice(0, 8)})`
    : `[relay] device paired: ${name} (${id.slice(0, 8)})`);
  notifyDeviceChange();
  // Land on the entry page instead of redirecting: the user explicitly taps
  // "进入 DSH", and the page doubles as a bookmarkable entry point.
  pageRespond(socket, 200, landingPage(name), cookies.map((c) => "set-cookie: " + c));
}

// ---------- upstream response peek: replace DSH's own 401 page ----------
// DSH answers an unusable browser cookie with one line of English plain text
// ("dsh web authentication required; reopen the URL printed by dsh web."). On a
// phone there is no address bar and no way forward, so a navigation that gets
// that 401 is either repaired (mint a fresh cookie and 302 back) or replaced by
// a Chinese re-pair page. This is the only path that fires for a cookie which
// is still far from expiry but whose signature no longer verifies — DSH was
// reinstalled / its secret rotated — because the expiry-based renewal above
// never sees it.
const RESPONSE_HEADER_CAP = 16 * 1024;
/** @type {Map<number, { push: (chunk: Buffer) => void }>} */
const sniffing = new Map();

function sniffDshResponse({ id, socket, device, target, cookieHeader }) {
  /** @type {Buffer[]} */
  const chunks = [];
  let bytes = 0;
  return {
    push(chunk) {
      chunks.push(chunk);
      bytes += chunk.length;
      // 响应头通常就在第一个数据块里；只有跨块时才拼接。
      const head = chunks.length === 1 ? chunks[0] : Buffer.concat(chunks, bytes);
      const end = head.indexOf("\r\n\r\n");
      if (end === -1) {
        if (bytes <= RESPONSE_HEADER_CAP) return;
        // 响应头大得离谱（不该发生）：放弃判断，原样转发。
        sniffing.delete(id);
        if (!socket.destroyed) socket.write(head);
        return;
      }
      const statusLine = head.subarray(0, head.indexOf("\r\n")).toString("latin1");
      const status = Number(/^HTTP\/\d(?:\.\d)? (\d{3})/u.exec(statusLine)?.[1] ?? 0);
      sniffing.delete(id);
      if (status === 401) {
        void onDshAuthRejected({ id, socket, device, target, cookieHeader });
        return;
      }
      if (!socket.destroyed) socket.write(head);
    },
  };
}

async function onDshAuthRejected({ id, socket, device, target, cookieHeader }) {
  const label = device.name ?? device.id.slice(0, 8);
  // 上游到此为止：让 PC 关掉这条流，DSH 的 401 正文不再转给手机。
  if (streams.delete(id)) sendText({ t: "close", id });
  if (socket.destroyed) return;
  // 刚铸造失败过（多半是旧隧道不认 cookie.mint）：别再白等一次超时。
  if (tunnelMints && Date.now() >= mintCooldownUntil) {
    try {
      if (await renewCookies(socket, device, target, cookieHeader)) {
        console.log(`[relay] dsh rejected cookie, rolled for ${label}`);
        return;
      }
    } catch { /* 续期失败就落到提示页 */ }
    if (socket.destroyed) return;
  }
  console.log(`[relay] dsh rejected cookie, re-pair page for ${label}`);
  pageRespond(socket, 403, repairPage());
}

// ---------- data plane: peek, decide, then pipe ----------
// allowHalfOpen: 配对成功页要等 PC 确认（最长 120s）才写响应；部分客户端
// （Android HttpURLConnection / 某些 HTTP 栈）发完请求就 shutdown 写端。
// 若允许自动半关闭，Node 会在收到 FIN 时关掉写端，确认后的响应就写不出去，
// 客户端表现为 “unexpected end of stream / ERR_CONTENT_LENGTH_MISMATCH”。
const dataServer = net.createServer({ allowHalfOpen: true }, (conn) => {
  const ip = conn.remoteAddress?.replace(/^::ffff:/u, "") ?? "";
  if (!tunnel || tunnel.readyState !== 1) {
    // A bare destroy surfaces as ERR_EMPTY_RESPONSE ("无法显示此网页") in the
    // phone browser; answer with a retry page instead.
    pageRespond(conn, 503, pageShell("电脑端连接中", `
<p class="state">🔌</p>
<h1>电脑端连接中</h1>
<p>电脑上的隧道暂时没有连上，正在自动重试。请稍等几秒后刷新。</p>
<p><a class="enter" href="">重新加载</a></p>`));
    return;
  }
  let buffered = Buffer.alloc(0);
  let decided = false;
  // 续期是异步的（要等 PC 回包）：等待期间到达的字节先攒着，不能丢。
  /** @type {Buffer[]} */
  let held = [];
  const hold = (chunk) => { held.push(chunk); };
  conn.on("data", function onData(chunk) {
    if (decided) { held.push(chunk); return; }
    buffered = Buffer.concat([buffered, chunk]);
    const end = buffered.indexOf("\r\n\r\n");
    if (end === -1) {
      if (buffered.length > HEADER_PEEK_CAP) conn.destroy();
      return;
    }
    decided = true;
    conn.removeListener("data", onData);
    conn.on("data", hold);
    void route(end);
  });

  async function route(end) {
    const headerText = buffered.subarray(0, end).toString("latin1");
    const requestLine = headerText.split("\r\n")[0] ?? "";
    const cookieHeader = headerText.split("\r\n").find((l) => /^cookie:/iu.test(l));
    const uaHeader = headerText.split("\r\n").find((l) => /^user-agent:/iu.test(l)) ?? "";
    const ua = uaHeader.slice(uaHeader.indexOf(":") + 1).trim();

    const [method, target] = requestLine.split(" ");
    if (method === "GET" && target?.startsWith("/pair")) {
      handlePair(conn, target, ip, ua, cookieHeader);
      return;
    }
    if (target?.includes("token=")) {
      console.log(`[relay] rejected public token use from ${ip}`);
      httpRespond(conn, 403, "无效的访问方式", denyPage("此入口不接受 token 登录。", "请使用电脑端生成的配对二维码完成设备授权。"));
      return;
    }
    const deviceId = parseDeviceCookie(cookieHeader);
    const device = deviceId !== undefined ? devices.get(deviceId) : undefined;
    if (device === undefined || device.status !== "allow") {
      const denied = device !== undefined;
      httpRespond(conn, 403, denied ? "设备已被停用" : "未知设备", denyPage(
        denied ? "该设备已被禁止访问。" : "此设备尚未配对。",
        "请在电脑端运行 pair 生成配对二维码，扫码完成授权。",
      ));
      return;
    }
    // 滚动有效期：闲置超过窗口就要求重新配对（不是配对日 + N 天）。
    if (deviceIdleExpired(device)) {
      const days = tunnelIdleDays;
      console.log(`[relay] device idle-expired: ${device.name ?? device.id.slice(0, 8)} (${days}d)`);
      httpRespond(conn, 403, "设备已闲置过期", denyPage(
        `这台设备已经 ${days} 天没有使用，配对已自动失效。`,
        "重新扫码配对即可继续使用；只要在有效期内用过一次，有效期就会自动续上。",
      ));
      return;
    }
    device.lastSeen = Date.now();
    device.lastIp = ip;
    saveRegistry();

    // 局域网直连转介：手机 App 在进入 WebView 前查询（公网 URL /dsh/dsh-lan，
    // nginx 剥离 /dsh/ 前缀后到达这里；也兼容直连 relay 数据面的裸路径）。
    // 必须在设备门禁之后：只有白名单设备才允许知道 PC 的局域网地址。
    if (method === "GET" && (target === "/dsh-lan" || target === "/dsh/dsh-lan")) {
      jsonRespond(conn, JSON.stringify({ lan: tunnelLan }));
      return;
    }

    // 滚动续期：页面导航带的是快过期（或缺失）的 DSH cookie 时，向 PC 要一枚
    // 新的，302 回同一地址并同时续上设备 cookie。只对“导航”生效——XHR、
    // WebSocket 升级、探活请求 302 会把它们弄坏。
    // Chrome / WebView 的顶层导航一定带 sec-fetch-mode: navigate；个别内置浏览器
    // 不发 text/html 的 Accept，靠它兜底，免得 DSH 的 401 页漏到手机上。
    const acceptHeader = headerText.split("\r\n").find((l) => /^accept:/iu.test(l)) ?? "";
    const fetchModeHeader = headerText.split("\r\n").find((l) => /^sec-fetch-mode:/iu.test(l)) ?? "";
    const isNavigation = method === "GET"
      && !/^upgrade:/imu.test(headerText)
      && (/\btext\/html\b/iu.test(acceptHeader) || /\bnavigate\b/iu.test(fetchModeHeader));
    if (isNavigation && needsDshCookieRenewal(cookieHeader)) {
      const renewed = await renewCookies(conn, device, target, cookieHeader);
      if (renewed) return;
      // 续不上就照常转发：上游若拒绝，下面的响应窥视会把它换成中文提示页。
    }

    // approved — become a transparent byte pipe
    const id = nextStreamId++;
    streams.set(id, conn);
    // 导航请求多看一眼上游响应头（见 sniffDshResponse）。
    if (isNavigation) sniffing.set(id, sniffDshResponse({ id, socket: conn, device, target, cookieHeader }));
    sendText({ t: "open", id });
    // forward the ENTIRE peeked buffer (headers + any early body), not just the rest
    if (buffered.length > 0) sendData(id, buffered);
    conn.removeListener("data", hold);
    for (const chunk of held) sendData(id, chunk);
    held = [];
    conn.on("data", (c) => sendData(id, c));
    // allowHalfOpen 下客户端 FIN 只会触发 end，不会触发 close；对已经进入代理
    // 阶段的连接，end 即视为客户端结束，通知远端关闭上游，避免泄漏半开连接。
    conn.on("end", () => { sniffing.delete(id); if (streams.delete(id)) sendText({ t: "close", id }); });
    conn.on("close", () => { sniffing.delete(id); if (streams.delete(id)) sendText({ t: "close", id }); });
    conn.on("error", () => { sniffing.delete(id); if (streams.delete(id)) sendText({ t: "close", id }); });
  }
  conn.on("error", () => conn.destroy());
});

// ---------- control plane ----------
const controlServer = http.createServer((req, res) => {
  if (req.url === "/healthz") {
    res.writeHead(200, { "content-type": "text/plain" });
    res.end(tunnel ? "tunnel:online\n" : "tunnel:offline\n");
    return;
  }
  res.writeHead(404);
  res.end();
});

const wss = new WebSocketServer({ noServer: true });
controlServer.on("upgrade", (req, socket, head) => {
  if (req.url !== "/tunnel") { socket.destroy(); return; }
  wss.handleUpgrade(req, socket, head, (ws) => {
    let authed = false;
    let isAdmin = false;
    ws.on("message", (data, isBinary) => {
      if (!authed) {
        let msg;
        try { msg = JSON.parse(data.toString()); } catch { ws.close(4001, "unauthorized"); return; }
        if (msg.t !== "hello" || msg.key !== TUNNEL_KEY) { ws.close(4001, "unauthorized"); return; }
        authed = true;
        isAdmin = msg.mode === "admin";
        controlConns.add(ws);
        if (isAdmin) {
          ws.send(JSON.stringify({ t: "hello.ok", mode: "admin" }));
          console.log("[relay] admin console connected");
        } else {
          if (tunnel) killTunnel("replaced by new tunnel");
          tunnel = ws;
          // 配对有效期的滚动窗口由 PC 侧配置决定（DSH2PHONE_TTL_DAYS），
          // 随 hello 一起通告；旧 tunnel 不带这个字段时回落到 30 天。
          const idleDays = Number(msg.idleDays);
          tunnelIdleDays = Number.isFinite(idleDays) && idleDays >= 1
            ? Math.min(MAX_IDLE_DAYS, Math.floor(idleDays))
            : DEFAULT_IDLE_DAYS;
          tunnelMints = msg.idleDays !== undefined;
          mintCooldownUntil = 0;
          ws.send(JSON.stringify({ t: "hello.ok", mode: "tunnel" }));
          tunnelPing = setInterval(() => {
            if (tunnel?.readyState !== 1) return;
            let ponged = false;
            tunnel.once("pong", () => { ponged = true; });
            tunnel.ping();
            setTimeout(() => { if (!ponged && tunnel === ws) killTunnel("pong timeout"); }, PONG_TIMEOUT_MS);
          }, PING_INTERVAL_MS);
          console.log("[relay] tunnel online");
        }
        return;
      }
      if (isBinary) {
        if (data.length < 4) return;
        const id = data.readUInt32BE(0);
        // 导航的响应先过嗅探器（判断 DSH 是否拒绝了 cookie），其余照常直通。
        const sniffer = sniffing.get(id);
        if (sniffer) {
          if (data.length > 4) sniffer.push(data.subarray(4));
          return;
        }
        const sock = streams.get(id);
        if (sock && !sock.destroyed && data.length > 4) sock.write(data.subarray(4));
        return;
      }
      let msg;
      try { msg = JSON.parse(data.toString()); } catch { return; }
      switch (msg.t) {
        case "close": {
          const sock = streams.get(msg.id);
          if (sock) { sock.end(); streams.delete(msg.id); }
          break;
        }
        case "pair.start": {
          if (pendingPair?.timer) clearTimeout(pendingPair.timer);
          const code = String(randomBytes(4).toString("hex")); // 8 chars
          pendingPair = { code, expiresAt: Date.now() + PAIR_CODE_TTL_MS, ws };
          pendingPair.timer = setTimeout(() => { if (pendingPair?.code === code) pendingPair = null; }, PAIR_CODE_TTL_MS);
          ws.send(JSON.stringify({ t: "pair.session", code, expiresAt: pendingPair.expiresAt }));
          console.log(`[relay] pairing session started (${code})`);
          break;
        }
        case "pair.response": {
          // consumed by the promise in pairRequest(); nothing to do here
          break;
        }
        case "cookie": {
          // 续期回包：只认还在等待的 reqId，超时/重复一律丢弃。
          const pending = pendingMints.get(msg.reqId);
          if (!pending) break;
          pendingMints.delete(msg.reqId);
          clearTimeout(pending.timer);
          if (typeof msg.dshCookie === "string" && msg.dshCookie.length > 0 && msg.dshCookie.length < 4096) {
            pending.resolve(msg);
          } else {
            pending.reject(new Error(msg.error ?? "tunnel returned no cookie"));
          }
          break;
        }
        case "devices.list":
          ws.send(JSON.stringify({ t: "devices", devices: [...devices.values()].map(deviceSummary) }));
          break;
        case "devices.set": {
          const d = devices.get(msg.id);
          if (d && (msg.status === "allow" || msg.status === "deny")) {
            d.status = msg.status;
            saveRegistry();
            ws.send(JSON.stringify({ t: "ok", op: msg.t, id: msg.id }));
            notifyDeviceChange();
          } else {
            ws.send(JSON.stringify({ t: "error", op: msg.t, message: "unknown device or status" }));
          }
          break;
        }
        case "devices.remove": {
          if (devices.delete(msg.id)) {
            saveRegistry();
            ws.send(JSON.stringify({ t: "ok", op: msg.t, id: msg.id }));
            notifyDeviceChange();
          } else {
            ws.send(JSON.stringify({ t: "error", op: msg.t, message: "unknown device" }));
          }
          break;
        }
        case "devices.panic": {
          devices.clear();
          saveRegistry();
          ws.send(JSON.stringify({ t: "ok", op: msg.t }));
          notifyDeviceChange();
          console.log("[relay] PANIC: all devices revoked");
          break;
        }
        case "lan.announce": {
          // 局域网直连通告只接受当前 tunnel 连接；重连后由新通告覆盖，断开即清空。
          if (ws !== tunnel) break;
          tunnelLan = sanitizeLan(msg.lan);
          if (tunnelLan) {
            console.log(`[relay] lan edge: ${tunnelLan.ips.join(", ")}:${tunnelLan.port}`);
          } else {
            console.log("[relay] lan edge cleared");
          }
          break;
        }
        default:
          break;
      }
    });
    ws.on("close", () => {
      controlConns.delete(ws);
      if (!isAdmin && tunnel === ws) killTunnel("closed");
      if (pendingPair?.ws === ws) pendingPair = null;
    });
    ws.on("error", () => {
      controlConns.delete(ws);
      if (!isAdmin && tunnel === ws) killTunnel("error");
    });
  });
});

controlServer.listen(CONTROL_PORT, () => console.log(`[relay] control on :${CONTROL_PORT} (/tunnel, /healthz)`));
dataServer.listen(DATA_PORT, () => console.log(`[relay] data on :${DATA_PORT} (device gate: ${devices.size} registered)`));
