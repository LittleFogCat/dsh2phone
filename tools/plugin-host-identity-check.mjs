// Simulate the Host package tree: load the plugin with DSH_APP_DIR set, then
// read the Remote markers through the Host's own protocol copy.
//
// 同时按 typert 网关的规则校验 Remote 方法签名：网关用
// Function.prototype.toString 截取参数表（首个 "(" 到 ")"），按逗号切开，每项
// 必须匹配 /^[$A-Z_a-z][$\w]*$/u（见 @deepseek-ai/dsh-api-gateway 的
// methodParameterNames）。默认值、解构、rest 会让该方法整体不可调用，客户端只
// 能看到 gateway/signature-invalid —— 这里在改完 host.js 时提前拦下来。
import { createRequire } from "node:module";
import { pathToFileURL } from "node:url";
import { join } from "node:path";
import { env } from "../shared/env.mjs";

const plugin = await import(pathToFileURL(join(process.cwd(), "dsh2phone-dsh-plugin/host.js")).href);
const hostReq = createRequire(join(env("DSH_APP_DIR"), "package.json"));
const { remoteMethods, TypertRemoteService } = hostReq("@deepseek-ai/dsh-typert-protocol");

const IDENTIFIER = /^[$A-Z_a-z][$\w]*$/u;

/** 网关解析参数名的同一套规则；返回 { params, error }。 */
function parametersOf(prototype, method) {
  const implementation = prototype[method];
  if (typeof implementation !== "function") return { params: [], error: `原型上没有方法 ${method}` };
  const source = Function.prototype.toString.call(implementation);
  const open = source.indexOf("(");
  const close = source.indexOf(")", open + 1);
  if (open < 0 || close < 0) return { params: [], error: "读不到参数表" };
  const body = source.slice(open + 1, close).trim();
  if (body === "") return { params: [] };
  const parts = body.split(",").map((part) => part.trim());
  const seen = new Set();
  for (const part of parts) {
    if (!IDENTIFIER.test(part)) {
      return { params: parts, error: `参数 ${JSON.stringify(part)} 不是裸标识符（默认值/解构/rest 都不行）` };
    }
    if (seen.has(part)) return { params: parts, error: `参数 ${JSON.stringify(part)} 重复` };
    seen.add(part);
  }
  return { params: parts };
}

const prototype = Object.create(plugin.Dsh2PhoneService.prototype);
const markers = remoteMethods(prototype);

const signatures = {};
const signatureIssues = [];
for (const marker of markers) {
  const { params, error } = parametersOf(plugin.Dsh2PhoneService.prototype, marker.method);
  signatures[marker.method] = params;
  if (error !== undefined) signatureIssues.push({ method: marker.method, params, error });
}
// 降级壳也走网关，签名同样要合规。
const shell = plugin.Dsh2PhoneDiagnostics;
if (shell === undefined) {
  signatureIssues.push({ method: "healthCheck", params: [], error: "没有导出 Dsh2PhoneDiagnostics，无法校验降级壳" });
} else {
  for (const method of remoteMethods(Object.create(shell.prototype)).map((marker) => marker.method)) {
    const { params, error } = parametersOf(shell.prototype, method);
    signatures[`Dsh2PhoneDiagnostics.${method}`] = params;
    if (error !== undefined) signatureIssues.push({ method: `Dsh2PhoneDiagnostics.${method}`, params, error });
  }
}

// 第二道：直接跑 DSH 自己的 srcDescriptor()（网关真正执行的那段代码），确认
// 解析结果与上面的正则一致。拿不到网关实现时只跳过——正则那关仍然有效。
async function vendorCheck() {
  const gatewayPath = join(env("DSH_APP_DIR"), "node_modules/@deepseek-ai/dsh-api-gateway/lib/index.js");
  let Gateway;
  try {
    Gateway = (await import(pathToFileURL(gatewayPath).href)).default;
  } catch (err) {
    return { skipped: `加载不了 dsh-api-gateway：${err?.message ?? err}` };
  }
  const build = Gateway?.prototype?.srcDescriptor;
  if (typeof build !== "function") return { skipped: "网关没有 srcDescriptor（实现已变）" };
  // srcDescriptor 只读 ctx.typert.local / ctx.typert.lookups / ctx.reflect.props。
  const fakeThis = {
    ctx: {
      typert: { local: { get: () => undefined, hasSeen: () => false }, lookups: { definitions: () => [] } },
      reflect: { props: {} },
    },
  };
  const issues = [];
  const parsed = {};
  for (const Ctor of [plugin.Dsh2PhoneService, plugin.Dsh2PhoneDiagnostics].filter(Boolean)) {
    const instance = Object.create(Ctor.prototype);
    const binding = { service: instance, serviceKey: "dsh2phone", namespace: "dsh2phone" };
    for (const marker of remoteMethods(instance)) {
      const endpoint = `dsh2phone/${marker.method}`;
      const key = `${Ctor.name}.${marker.method}`;
      try {
        const descriptor = build.call(fakeThis, binding, marker, marker.method, endpoint);
        parsed[key] = descriptor.parameters.map((parameter) => parameter.wire);
      } catch (err) {
        if (err?.code === "gateway/signature-invalid") issues.push({ method: key, error: err.message });
        else parsed[key] = `unavailable: ${err?.message ?? err}`;
      }
    }
  }
  return { issues, parsed };
}

const vendor = await vendorCheck();
if (vendor.issues !== undefined) signatureIssues.push(...vendor.issues);

console.log(JSON.stringify({
  apply: typeof plugin.apply,
  markers: markers.map((m) => m.method),
  extendsHostTypertRemoteService: prototype instanceof TypertRemoteService,
  signatures,
  signatureIssues,
  vendor,
}, null, 2));

if (signatureIssues.length > 0) {
  console.error(`SIGNATURE CHECK FAIL: ${signatureIssues.length} 个 Remote 方法签名会被网关拒绝`);
  process.exit(1);
}
console.log("SIGNATURE CHECK PASS");
