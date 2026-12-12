// 看手机传上来的 App 日志。
//
// usage:
//   node tools/app-logs.mjs                 列出已收集的日志文件
//   node tools/app-logs.mjs -n 80           每份日志打印最后 80 行
//   node tools/app-logs.mjs --grep 入口失败  只打印命中关键字的行
//   node tools/app-logs.mjs --list-tags     统计每个 tag 出现多少次（先看哪块有问题）
//
// 日志来源：手机端 AppLog 写本地 JSONL → AppLogUploader 分片上传 → 插件 Remote 方法
// appLogUpload 追加到 <repo>/.logs/app/<设备>-app.log（可用 DSH2PHONE_APP_LOG_DIR 覆盖）。
// 手机连不上电脑时日志先留在手机里，恢复后自动补传，所以这里看到的总是「最新的那段」。
import { existsSync, readdirSync, readFileSync, statSync } from "node:fs";
import { join } from "node:path";
import { REPO_ROOT, env } from "../shared/env.mjs";

const LOG_DIR = env("DSH2PHONE_APP_LOG_DIR", "") || join(REPO_ROOT, ".logs", "app");

const args = process.argv.slice(2);
const tailIndex = args.indexOf("-n");
const tailLines = tailIndex >= 0 ? Number(args[tailIndex + 1]) : 0;
const grepIndex = args.indexOf("--grep");
const grep = grepIndex >= 0 ? args[grepIndex + 1] : null;
const listTags = args.includes("--list-tags");

if (!existsSync(LOG_DIR)) {
  console.log(`还没有日志：${LOG_DIR}`);
  console.log("手机 App 里进入设置页点「上传日志到电脑」，或让页面正常打开一次（会自动补传）。");
  process.exit(0);
}

const files = readdirSync(LOG_DIR)
  .filter((name) => name.endsWith(".log"))
  .map((name) => join(LOG_DIR, name))
  .sort();

if (files.length === 0) {
  console.log(`日志目录是空的：${LOG_DIR}`);
  process.exit(0);
}

if (!tailLines && !grep && !listTags) {
  console.log(`日志目录：${LOG_DIR}`);
  for (const file of files) {
    const stat = statSync(file);
    console.log(`- ${file.slice(LOG_DIR.length + 1)}  ${formatBytes(stat.size)}  ${stat.mtime.toISOString()}`);
  }
  console.log("\n加 -n 80 看内容，--list-tags 先看分布。");
  process.exit(0);
}

for (const file of files) {
  const label = file.slice(LOG_DIR.length + 1);
  const lines = readFileSync(file, "utf8").split("\n").filter((line) => line.trim() !== "");
  if (listTags) {
    const counts = new Map();
    for (const line of lines) {
      const tag = tagOf(line) ?? "?";
      counts.set(tag, (counts.get(tag) ?? 0) + 1);
    }
    console.log(`== ${label}（${lines.length} 行）`);
    for (const [tag, count] of [...counts.entries()].sort((a, b) => b[1] - a[1])) {
      console.log(`  ${tag}: ${count}`);
    }
    continue;
  }
  let picked = lines;
  if (grep) {
    const needle = grep.toLowerCase();
    picked = lines.filter((line) => line.toLowerCase().includes(needle));
  } else if (tailLines > 0) {
    picked = lines.slice(-tailLines);
  }
  console.log(`== ${label}（${picked.length}/${lines.length} 行）`);
  for (const line of picked) console.log(humanize(line));
}

function tagOf(line) {
  const match = /"tag":"([^"]*)"/u.exec(line);
  return match ? match[1] : null;
}

/** 打印时把 JSONL 拆成「时间 级别 标签 消息」，比看原始 JSON 舒服。 */
function humanize(line) {
  try {
    const obj = JSON.parse(line);
    return `${obj.t ?? "?"}  ${obj.lvl ?? "?"}  ${obj.tag ?? "?"}  ${obj.msg ?? ""}`;
  } catch {
    return line;
  }
}

function formatBytes(bytes) {
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${(bytes / 1048576).toFixed(1)} MB`;
}
