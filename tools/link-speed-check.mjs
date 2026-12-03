// 公网链路测速：分辨"慢"是服务器出口带宽不够，还是隧道本身在拖后腿。
//
//   node tools/link-speed-check.mjs [--runs 2]
//
// 两段测量：
//   A. 直连服务器：下载发布页的 APK（nginx 静态文件，完全不经过隧道）——量的是
//      "服务器出口 + 本机到服务器"的真实速度；
//   B. 经隧道：借一台已配对设备的身份（relay 管理台 `devices.list` 只读查询 +
//      本机 DSH_TUNNEL_KEY 签 dshdev + 本地铸造 dsh-auth），从公网 URL 下 DSH 的
//      静态资源——量的是同一条链路上再套一层 relay/tunnel 之后的速度。
//
// 判读：B 与 A 接近 ⇒ 隧道开销可忽略，瓶颈在服务器出口带宽（换带宽/走局域网直连）；
//       B 明显低于 A ⇒ 隧道/relay 这一段有问题，值得继续查。
//
// 代价：一次约下 5–8 MB 公网流量（按量计费的服务器请少跑几次）。
// 只读：不写任何状态、不改注册表；借用的设备身份只用于本次 GET。
import { env, requireEnv } from "../shared/env.mjs";
import { readBrowserSessionSecret, mintDshCookie } from "../dsh2phone-dsh-plugin/dsh-cookie.js";
import { openControl, sendExpect } from "../dsh2phone-dsh-plugin/relay-admin.js";
import { createHmac } from "node:crypto";

const args = new Map();
for (let i = 2; i < process.argv.length; i++) {
  const raw = process.argv[i];
  if (!raw.startsWith("--")) continue;
  const next = process.argv[i + 1];
  if (next && !next.startsWith("--")) {
    args.set(raw.slice(2), next);
    i += 1;
  } else {
    args.set(raw.slice(2), "1");
  }
}

const runs = Math.max(1, Number(args.get("runs") ?? "2"));
const origin = new URL(requireEnv("PUBLIC_PAIR_URL", "参考 .env.example 填写 .env")).origin;
const masked = (url) => url.replace(origin, "<PUBLIC_ORIGIN>");

/** 下载一个 URL，返回字节数 / 秒数 / TTFB。 */
async function download(url, headers = {}, { limitBytes } = {}) {
  const ac = new AbortController();
  const timer = setTimeout(() => ac.abort(), 180000);
  const started = performance.now();
  try {
    const res = await fetch(url, { headers, cache: "no-store", signal: ac.signal });
    if (!res.ok) return { status: res.status, bytes: 0, seconds: 0, firstByteAt: 0 };
    let bytes = 0;
    let firstByteAt = 0;
    for await (const chunk of res.body) {
      if (!firstByteAt) firstByteAt = performance.now() - started;
      bytes += chunk.length;
      if (limitBytes !== undefined && bytes >= limitBytes) break;
    }
    return { status: res.status, bytes, seconds: (performance.now() - started) / 1000, firstByteAt };
  } finally {
    clearTimeout(timer);
  }
}

const mbps = (r) => (r.seconds > 0 ? (r.bytes * 8) / 1e6 / r.seconds : 0);
const fmt = (r) =>
  `HTTP ${r.status}  ${(r.bytes / 1024 / 1024).toFixed(2)} MB / ${r.seconds.toFixed(2)}s = ` +
  `${mbps(r).toFixed(1)} Mbps（TTFB ${Math.round(r.firstByteAt)}ms）`;

// ---------- A. 直连服务器（不经隧道） ----------
console.log("## A. 直连服务器（nginx 静态文件，不经隧道）");
const directRuns = [];
const apkUrl = `${origin}/dsh2phone/dsh2phone-latest.apk`;
for (let i = 0; i < runs; i++) {
  const result = await download(apkUrl);
  if (result.status !== 200 || result.bytes === 0) {
    console.log(`  跳过：${masked(apkUrl)} -> HTTP ${result.status}`);
    break;
  }
  directRuns.push(result);
  console.log(`  #${i + 1} ${fmt(result)}`);
}
const direct = directRuns.length ? directRuns.sort((a, b) => mbps(b) - mbps(a))[0] : null;

// ---------- B. 经隧道（借已配对设备身份） ----------
console.log("## B. 经公网隧道（relay → tunnel → 本机 DSH）");
let tunneled = null;
let tunneledUrl = "";
const allow = [];
let devices = [];
const tunnelKey = env("DSH_TUNNEL_KEY", "");
if (!tunnelKey) {
  console.log("  跳过：.env 没有 DSH_TUNNEL_KEY");
} else {
  try {
    const admin = await openControl({ relayUrl: requireEnv("RELAY_URL", "RELAY_URL"), key: tunnelKey });
    ({ devices } = await sendExpect(admin, { t: "devices.list" }, "devices"));
    admin.close();
  } catch (err) {
    console.log(`  跳过：relay 管理台连不上（${err.message}）`);
  }
  for (const device of (devices ?? []).filter((d) => d.status === "allow").sort((a, b) => (b.lastSeen ?? 0) - (a.lastSeen ?? 0))) {
    allow.push(device);
  }
  if (allow.length === 0 && devices.length > 0) console.log("  跳过：没有可用的 allow 设备（都过期/停用了）");

  const dsh = mintDshCookie({
    secret: readBrowserSessionSecret(),
    authority: env("DSH_AUTHORITY", "127.0.0.1:43120"),
    ttlDays: 1,
  });
  const sign = (v) => createHmac("sha256", tunnelKey).update(v).digest().toString("base64url");

  // 老设备可能早已闲置过期：逐个试到一台能 200 的为止。
  let cookie = "";
  for (const device of allow.slice(0, 4)) {
    const candidate = `dshdev=${device.id}.${sign(device.id)}; ${dsh.name}=${dsh.value}`;
    const probe = await download(`${origin}/dsh/`, { cookie: candidate }, { limitBytes: 64 * 1024 });
    if (probe.status === 200) {
      cookie = candidate;
      console.log(`  借用设备：${device.name ?? device.id.slice(0, 8)}（最后在线 ${new Date(device.lastSeen ?? 0).toLocaleString()}）`);
      break;
    }
  }

  if (cookie) {
    const indexRes = await fetch(`${origin}/dsh/`, { headers: { cookie }, cache: "no-store" });
    if (!indexRes.ok) {
      console.log(`  跳过：/dsh/ 返回 HTTP ${indexRes.status}`);
    } else {
      const html = await indexRes.text();
      const assets = [...html.matchAll(/<(?:script|link)[^>]*(?:src|href)="([^"]+\.(?:js|css))"/gu)]
        .map((match) => new URL(match[1], `${origin}/dsh/`).href);
      const sized = [];
      for (const url of assets) {
        const result = await download(url, { cookie, "accept-encoding": "identity" });
        if (result.status !== 200 || result.bytes === 0) continue;
        sized.push({ url, result });
        console.log(`  探测 ${(result.bytes / 1024).toFixed(0).padStart(6)} KB / ${result.seconds.toFixed(2)}s = ${mbps(result).toFixed(1)} Mbps  ${url.slice(origin.length)}`);
      }
      sized.sort((a, b) => b.result.bytes - a.result.bytes);
      if (sized.length > 0) {
        tunneledUrl = sized[0].url;
        console.log(`  基准资源 ${(sized[0].result.bytes / 1024 / 1024).toFixed(2)} MB  ${masked(tunneledUrl)}`);
        const samples = [];
        for (let i = 0; i < runs; i++) {
          const result = await download(tunneledUrl, { cookie, "accept-encoding": "identity" });
          if (result.status !== 200) {
            console.log(`  #${i + 1} 跳过：HTTP ${result.status}`);
            break;
          }
          samples.push(result);
          console.log(`  #${i + 1} ${fmt(result)}`);
        }
        tunneled = samples.length ? samples.sort((a, b) => mbps(b) - mbps(a))[0] : null;
      }
    }
  }
}

// ---------- 判读 ----------
console.log("\n## 结论");
if (!direct && !tunneled) {
  console.log("两段都没测到数据：先确认 .env 的 PUBLIC_PAIR_URL 可达、电脑端隧道在线。");
  process.exit(1);
}
if (direct) {
  const value = mbps(direct);
  const verdict = value >= 15 ? "充足" : value >= 8 ? "偏紧" : "是瓶颈";
  console.log(`服务器出口 ${value.toFixed(1)} Mbps —— ${verdict}。`);
  if (value < 8) {
    const secondsPerMb = 8 / value; // Mbps → 每秒多少兆字节的倒数（1 MB 需要几秒）
    console.log(
      `  按这个速度：1 MB 约 ${secondsPerMb.toFixed(1)}s，4 MB 的图片预览约 ${(secondsPerMb * 4).toFixed(0)}s，` +
        `首屏 3 MB 约 ${(secondsPerMb * 3).toFixed(0)}s。`,
    );
    console.log("  想让手机端变快：①同 Wi-Fi 走局域网直连（不过服务器）；②升级服务器出口带宽；③把图压小。");
  }
}
if (tunneled && direct) {
  const ratio = mbps(tunneled) / mbps(direct);
  console.log(
    `隧道/直连 = ${(ratio * 100).toFixed(0)}%（${mbps(tunneled).toFixed(1)} / ${mbps(direct).toFixed(1)} Mbps）—— ` +
      (ratio >= 0.7 ? "隧道开销可忽略，瓶颈在出口带宽。" : ratio >= 0.4 ? "隧道有一定开销。" : "隧道吃掉了大半带宽，值得继续查 relay/tunnel。"),
  );
} else if (tunneled && !direct) {
  console.log(`只测到隧道段：${mbps(tunneled).toFixed(1)} Mbps（没有直连对照）。`);
}

process.exit(0);
