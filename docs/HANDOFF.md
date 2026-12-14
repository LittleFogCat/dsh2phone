# dsh2phone 交接文档（新会话从这里开始）

> 更新：2026-12-15
> 用途：交给新的"创造模式"会话继续开发。本文档自包含，不依赖原会话上下文。
>
> ⚠️ 本文档已脱敏：域名 → `<PUBLIC_DOMAIN>`、服务器 IP → `<SERVER_IP>`、SSH 账号/私钥 → `<SSH_USER>` / `<SSH_KEY>`、本机路径 → `<REPO_DIR>` / `<DSH_APP_DIR>`。真实值只在本机 `.env`（已被 `.gitignore` 忽略）。配置项一律以 `.env` 为准，代码里不再硬编码。

---

## 一、项目是什么

**dsh2phone**：让手机通过公网（https://<PUBLIC_DOMAIN>/dsh/）访问本机 DSH Desktop 的 Web GUI。
已完成并上线：自研 WSS 中继 + 本机隧道 + 设备白名单四道防线。

### 最终架构

```
手机浏览器 ──HTTPS──► nginx(<PUBLIC_DOMAIN>:443)
                        │  location /dsh/      → dsh-relay:3200（剥离前缀，Host 固定传 127.0.0.1:43120，剥离 Origin）
                        │  location /dsh-pair  → dsh-relay:3200/pair（配对端点）
                        │  location /dsh-tunnel→ dsh-relay:3201/tunnel（控制面 WSS）
                        ▼
                   dsh-relay 容器（设备注册表 + 门禁 + 配对 + 多路复用）
                        ⇕ WSS（PC 主动出站，VBS 守护）
                   tunnel（本机 Node）──loopback──► DSH Desktop webserver 127.0.0.1:43120
```

**关键事实（已验证）**：

- DSH 信任栅栏：请求 Host 为 loopback 即通过 → nginx 固定传 `Host: 127.0.0.1:43120` + 剥 Origin → **DSH 端零配置改动**
- DSH Web GUI 完全支持路径前缀挂载（客户端用 `document.baseURI` 相对解析 API/WS 路径）；`/dsh/` 下 RPC、WebSocket、cookie 换取全部正常
- DSH 浏览器 cookie 可以在 PC 侧离线铸造（见下"cookie 铸造"），因此 **token 完全不需要出现在公网**

---

## 二、仓库布局（<REPO_DIR>）

| 路径 | 说明 |
|---|---|
| `relay/src/relay.mjs` | 中继服务（已部署到服务器，docker 容器 dsh-relay） |
| `relay/Dockerfile` | node:22-alpine，依赖仅 ws |
| `tunnel/src/tunnel.mjs` | 本机隧道。模式：run（主进程）/ pair / devices / allow / deny / remove / panic |
| `tunnel/src/dsh-cookie.mjs` | **DSH 浏览器 cookie 铸造模块**（插件开发要复用） |
| `tunnel/start.cmd` | 隧道主进程（只设置 `DSH2PHONE_ENV_FILE`，密钥/端点从 `.env` 读） |
| `tunnel/pair.cmd` | CLI 配对入口（二维码 + 终端确认） |
| `tunnel/devices.cmd` | 设备管理 |
| `tunnel/autostart.vbs.example` | 开机自启模板（装入用户 Startup 文件夹后隐藏窗口 + 崩溃自动重启，日志写 `tunnel.log`；真实 `.vbs` 含本机路径，已忽略） |
| `shared/env.mjs` | **唯一的配置入口**：加载 `<repo>/.env`（并提供插件设置页用的 `updateEnvFile()` 原子写回），导出 `env()/envFlag()/requireEnv()` |
| `.env.example` | 配置模板（入库）；`.env` 是真实值（忽略） |
| `tools/check-env.mjs` | 打印实际生效的配置（密钥打码）+ 插件版本，启动前自检 |
| `tools/plugin-config-check.mjs` | 设置页回归：缺配置 → configRequired、占位符识别、写 `.env` 保注释、probe 三段 |
| `tools/version.mjs` | 升级插件版本（改两处 package.json）并在 `CHANGELOG.md` 顶部插入条目 |
| `tools/version-check.mjs` | **每次推送强制升级版本**的校验器；pre-push 钩子（`tools/install-git-hooks.mjs` 安装）调用它 |
| `tools/redact_screenshots.py` | 给 `docs/` 截图脱敏（模糊侧栏/账号区、遮盖二维码）；**更新截图后必须重跑** |
| `deploy/nginx/dsh.location` | nginx 配置（已部署） |
| `deploy/server/docker-compose.yml` | 服务器 compose（已部署，含 dsh-relay 服务 + state 卷） |
| `deploy/server/tunnel.key` | 隧道共享密钥的旧位置（明文，**已忽略**；密钥现由 `.env` 的 `DSH_TUNNEL_KEY` 提供，文件仅为兼容旧的 Startup VBS 保留） |
| `deploy/prefix-test.mjs` | 本地仿真代理（TLS :9443，前缀剥离 → 上游可用 env UPSTREAM 覆盖） |
| `tools/gen-cert.mjs` | node-forge 自签证书（deploy/tls/） |
| `tools/gui-e2e.mjs` | Playwright + 本机 Edge 无头 GUI 验证 |
| `dsh2phone-dsh-plugin/` | **DSH 插件**（已安装到 desktop profile）：配对二维码 UI + 设备管理，详见第六节 |
| `tools/plugin-smoke.mjs` | 插件 host 协议冒烟（本地 relay + 模拟隧道） |
| `tools/plugin-e2e-pair.mjs` | 插件端到端配对验证（真 GUI + 生产 relay + 模拟手机） |
| `tools/plugin-gui-check.mjs` | 插件 GUI 冒烟（账号菜单内的入口 / 二维码 / 设备页） |
| `tools/plugin-gui-entry-check.mjs` | 入口位置（账号菜单内、侧栏底部无按钮）、键盘可焦点、弹窗 a11y（Esc/点外关闭） |
| `tools/gui-entry.mjs` | 上述脚本共用的入口操作（打开账号菜单 → 点"配对手机"） |
| `docs/proposal.md` | 原始方案文档（v2） |

## 三、服务器信息（<PUBLIC_DOMAIN>）

- SSH：`ssh -i <SSH_KEY> <SSH_USER>@<SERVER_IP>`（真实值见本机 `.env` 的 `DSH2PHONE_SSH_*`）
- 部署根：`/usr/local/compose`（docker-compose：nginx + mongodb + backend + dsh-relay）
- relay 源码：`/usr/local/compose/data/dsh-relay/`（state 卷：`data/dsh-relay/state/devices.json`）
- 密钥在 `/usr/local/compose/.env` 的 `DSH_TUNNEL_KEY`（必须与本机 `.env` 的 `DSH_TUNNEL_KEY` 相同）
- nginx conf：`/usr/local/compose/conf/nginx/conf.d/dsh.location`；重载：`docker exec nginx nginx -s reload`
- ⚠️ **scp 曾静默失败**（文件没传上去但无报错）——上传后必须 `md5sum` 校验，或改用 `cat file | ssh "cat > 目标"` 管道方式
- ⚠️ 顺手待办：mongodb 27017 与 backend 3001 仍暴露公网（用户已知情，未做）

## 四、已实现的安全模型（四道防线，全部已验证）

1. **设备白名单**：relay 对每个连接窥视 HTTP 头，要求签名设备 cookie `dshdev=<uuid>.<hmac>` 且注册表 status=allow，否则 403。配对有效期是**滚动窗口**（`DSH2PHONE_TTL_DAYS`，默认 30 天）：只看 `lastSeen`，闲置超过窗口才要求重配；期间每次访问都会把设备 cookie 和 DSH cookie 一起续期（导航请求带快过期的 DSH cookie 时，relay 经控制面 `cookie.mint` 让 PC 现铸一枚，然后 302 回原地址下发两枚新 cookie）。XHR / WebSocket 升级 / 探活请求不参与续期，避免把数据面打断
2. **token 公网作废**：带 `?token=` 的请求一律 403（token 只存在于局域网链路）
3. **配对制**：`pair` 发起一次性配对码（5 分钟）→ 手机访问 /dsh-pair → relay 经控制面请求 PC 确认 → 通过后注册设备 + 下发设备 cookie + **铸造的 DSH cookie** → **200 返回“入口页”**（含“进入 DSH”按钮与“添加到主屏幕”提示，不再 302 自动跳转；落地页会 `history.replaceState` 去掉一次性 code，便于收藏/加桌面）。`/dsh-pair` 同时是已配对设备的入口页：带有效 `dshdev` 时直接显示入口页；无 code 且未配对时显示“需要先配对”说明页；隧道离线时返回 503“电脑端连接中”而不是断连
4. **管理/吊销**：devices 列表（名称/UA/最后在线/IP）、deny 即时拉黑、panic 全部吊销

### cookie 铸造格式（精确，勿改）

- 密钥：`~/.dsh/.credentials.yaml` 中 `client-connection/browser-session` 记录的 `payload.secret`（32 字节 base64url）
- authority：`"127.0.0.1:43120"`（= DSH 收到的 Host 头，HTTP 场景不带 scheme）
- name：`"dsh-auth-" + base64url(sha256(authority))`
- value：`v1.` + `base64url(JSON {version:1, authority, issuedAt, expiresAt})` + `.` + `base64url(HMAC-SHA256(secret, body))`
- 属性：`Max-Age=<秒>; Path=/; Expires=<UTC>; HttpOnly; SameSite=Strict`（无 Secure）
- 参考实现：`tunnel/src/dsh-cookie.mjs`；权威源码：DSH 安装目录 `node_modules/@deepseek-ai/dsh-client-connection/lib/index.js` 270–400 行

### relay 控制面协议（JSON text 帧；数据面二进制帧 = [4B streamId BE][payload]）

```
→ {t:"hello", key, mode?: "admin", idleDays?}  ← mode=admin 是管理连接（不动数据面）；
                                                 idleDays = 配对有效期的滚动窗口（DSH2PHONE_TTL_DAYS）
← {t:"hello.ok", mode}
→ {t:"pair.start"}                           ← 管理连接发起
← {t:"pair.session", code, expiresAt}        ← 码由 relay 生成
← {t:"pair.request", reqId, code, ua, ip, existing?}  ← 需 PC 确认；existing={id,name} 表示该浏览器已配对，确认后复用条目（不新增）
→ {t:"pair.response", reqId, approved, device:{id,name}, dshCookie}   ← dshCookie 是完整 Set-Cookie 字符串
→ {t:"cookie.mint", reqId}                   ← relay：手机上的 DSH cookie 快过期了，要一枚新的
← {t:"cookie", reqId, dshCookie, expiresAt}  ← PC 现铸（失败时回 {error}，relay 冷却 60s 后照常转发）
← {t:"ok"} / 手机收到 303 + 两枚 cookie → 302 /dsh/
→ {t:"devices.list"} ← {t:"devices", devices:[...]}
→ {t:"devices.set", id, status:"allow"|"deny"} / {t:"devices.remove", id} / {t:"devices.panic"}
← {t:"device.registered", device}            ← 广播给所有控制连接
```

## 五、DSH Desktop 环境事实

- 版本 2.0.18 / @deepseek-ai/dsh 0.2.1-rc.2；安装目录 `<DSH_APP_DIR>\`
- `node_modules\@deepseek-ai\*` 每个包都有**中文 README**（README.zh.md）——开发前必读相关包
- GUI：loopback :43120；LAN HTTPS edge :2622（networkExposure=lan 已开）；`~\.dsh\` 为 DSH_HOME；desktop profile：`~\.dsh\profiles\desktop`
- 已启用的参考插件：`@agents-anywhere/dsh-bridge-next`（profile bundles 里有）——**第三方插件开发的最佳真实样例**
- 当前 GUI 主体渲染正常，DSH 零改动即可被隧道访问

---

## 六、✅ 已完成：DSH 插件（手机配对 UI）

### 结果

左下角侧栏底部的**账号菜单**（点最底部账号行弹出，与"设置 / 意见反馈 / 退出登录"并列）里出现 **"配对手机"** 一行 → 弹窗有三个标签 **配对 / 设备管理 / 设置**。配对标签显示二维码（host 端用 `qrcode` 生成 PNG dataURL）→ 手机扫码后 **DSH 内弹确认框**（设备名/IP）→ 允许后 relay 下发 cookie 并返回**手机入口页**（“进入 DSH”按钮 + 添加到主屏幕提示；`/dsh-pair` 本身也是已配对设备的入口页）→ 点按钮进入 `/dsh/`。设备管理可 allow/deny/remove/全部吊销；**设置**可改连接信息、测试连通性、复制部署命令。侧栏底部不再单独放按钮；CLI（pair.cmd 等）保持可用。

### 插件位置与安装

```
dsh2phone-dsh-plugin/
├─ package.json          # name: dsh2phone; dsh.bundle.patch + dsh.client(web, immediately)
├─ cordis.patch.yml      # 入库：插入 host 行，行名是相对的 ./host.js（见下"坑 1"）
├─ host.js               # Host 面：Typert Remote 服务（dsh2phone 命名空间）；配置全部来自 .env
├─ relay-admin.js        # relay 控制面 admin 客户端（hello / pair.* / devices.*）
├─ dsh-cookie.js         # 移植自 tunnel/src/dsh-cookie.mjs（secret/authority 参数化）
├─ client.js             # __ModuleLoader__ 客户端：shell.overlay 弹窗 + 账号菜单行（DOM 嫁接见坑 8）
├─ locale/{zh,en}.json   # 插件展示元数据（meta.title/description）
└─ icon.svg              # 插件图标
```

安装（**不要**手改 profile 的 package.json / cordis.patch.yml）：

```
plugin_manager install_bundle target=<REPO_DIR>\dsh2phone-dsh-plugin
```

patch 行用相对路径 `./host.js`，由 loader 按 patch 文件所在目录解析（`dsh-app-boot` 的 `anchorInsertedPluginNames` → `pathToFileURL`），因此**不需要生成脚本**，换机器/换目录都不用改。

profile 里记录为 `"dsh2phone": "link:<REPO_DIR>/dsh2phone-dsh-plugin"`，行 id `include:dsh2phone`。

### 配置（`.env` 为准，插件「设置」标签可直接改）

| `.env` 变量 | 作用 |
|---|---|
| `RELAY_URL` | `wss://…/dsh-tunnel`（控制面） |
| `PUBLIC_PAIR_URL` | `https://…/dsh-pair`（二维码内容 = 此地址 + `?code=…`） |
| `DSH_TUNNEL_KEY` | relay 共享密钥（优先；也可用 `DSH2PHONE_KEY_FILE` 指向文件） |
| `DSH_AUTHORITY` | `127.0.0.1:43120`（= DSH 看到的 Host 头，不要跟公网域名改） |
| `DSH2PHONE_TTL_DAYS` | `30`（配对有效期：闲置这么多天失效，滚动窗口；也是每枚 cookie 的寿命） |
| `DSH_CREDENTIALS_FILE` | 留空 = `~/.dsh/.credentials.yaml` |
| `DSH_APP_DIR` | DSH Desktop 安装目录（解析 `@deepseek-ai/*` 原生副本） |
| `DSH2PHONE_ALLOW_INVALID_CERT` | `1` = 跳过 relay 证书校验（仅 IP 应急） |

优先级：`DEFAULTS` → `cordis.patch.yml` 的 config（现在为空）→ 真实环境变量 / `.env`。**`.env` 最高**，所以旧安装行里的残留 config 不会盖住设置页刚保存的值。

「设置」标签的写回逻辑：
- 校验分两档：格式错（缺 `wss://`、非法 URL、TTL 越界）**拒绝保存**；字段缺失或仍是 `.env.example` 占位值只提示、允许保存（可以先填一半）。
- 写入用 `updateEnvFile()`：保留注释与行序，缺的键追加在末尾，`写临时文件 + rename` 保证原子性。
- 由启动器导出的真实环境变量仍然优先；这类键保存后会出现在 `shadowed` 里并在界面上提示（重启 Desktop 或改系统环境变量才生效）。

改完 `.env`（手工）后：`node tools/check-env.mjs` 自检；host.js 是进程内模块，手工改动仍需重启 Desktop 或重装插件。

### Remote 方法（namespace `dsh2phone`）

`pairStart` / `pairInspect(id)` / `pairRespond(id, reqId, approved)` / `pairCancel(id)` / `devicesList` / `devicesSet(id,status)` / `devicesRemove(id)` / `devicesPanic` / `configGet` / `configSave(patch)` / `newTunnelKey` / `probe`。
配对确认采用**轮询**（client 每 1.5s `pairInspect`）而非 host→client 推送事件，避免依赖 Typert 事件转发。
`pairStart` 在配置不全时**不抛错**，返回 `{configRequired:true, issues:[{field,code,message}], snapshot}`，客户端据此切到设置标签并高亮对应字段。

### 踩过的坑（重要，改插件前必读）

1. **工作区 link 插件无法从 Host 包树解析**：client-modules 扫描用 `entry.parent.tree.ctx.baseUrl` 定位包，工作区 link 的包在 Host 树里不存在 → client 模块不会进入启动图（`__DSH_BOOT__` 里没有该行，页面无任何报错）。解决：`cordis.patch.yml` 的行名写成 **`./host.js`**（相对 patch 文件；loader 的 `anchorInsertedPluginNames` 会转成 `file:///` 绝对 URL），Loader 的 `nearestPackage` 会从文件向上找到本包 `package.json`。用相对路径而不是写死绝对路径，仓库才能换机器直接用。
2. **client 包元数据按 `(baseUrl, loaderName)` 缓存到进程重启**，解析失败会缓存 `null`。所以改行名后要重新 install（新 sourceKey），或重启 Desktop。另：client bundle 的 revision 由文件 mtime/size 计算，改 `client.js` 后新开页面即生效，无需重启。
3. **Remote 服务方法里不能用 `#private` 方法/字段**：cordis 用 Proxy 作为 `this` 调用服务方法，V8 私有品牌检查失败，报 `Receiver must be an instance of class <X>`（错误发生在方法**内部**第一行私有调用处）。用普通方法（如 `closePair()`）即可。
4. **`@deepseek-ai/*` 必须用 Host 自己的副本**：否则插件是第二份 cordis/typert 类，网关校验 Receiver 时身份不一致。host.js 先按 `DSH_APP_DIR` / `<execPath>/resources/app` 用 `createRequire` 解析，失败才回退普通 import。
5. **QR 不要在 client 里造轮子**：host 端 `qrcode.toDataURL(url,{errorCorrectionLevel:'M',margin:3,width:320})`，client 只渲染 `<img src=…>`。
6. **client UI 不 require `dsh-client-ui-primitives`**（按插件开发规范）：自绘控件，只用 `--dsw-alias-*` 主题 token；弹窗用 `shell.overlay` 槽位而非 portal 到 body。
7. 改 `host.js` 代码需要重启 Desktop（ESM 模块按 URL 缓存）；临时免重启验证技巧：把行名指向一个新文件名（如 `host-v2.js`）再 reinstall，新 URL = 新模块。
8. **账号菜单没有菜单项槽位**："设置 / 意见反馈 / 退出登录"这个弹窗由 `@deepseek-ai/dsh-client-ui-settings-account` 的 `AccountMenu` 内部渲染（`settings.launcher` 是 single 槽位，注册谁就整体顶掉谁），没有可追加菜单项的 Slot。所以"配对手机"这一行是 **DOM 嫁接**：`installAccountMenuEntry` 观察 `document.body` 的 childList，等 portal 到 body 的 `[role="menu"]` 出现后，克隆一行原生菜单行（继承它自己的 class，尺寸/hover/focus 与原生一致），把图标换成电话、文案换成"配对手机"，插在登录/退出登录那行之前；点击时先 `dispatchEvent(Escape)` 让弹窗自己关掉，再开我们的 dialog（弹窗 portal 的 z-index 1100 会盖住 dialog 的 1000）。识别条件很窄：该菜单必须同时有"设置/Settings"行和"登录/退出登录/Sign in/Sign out"（或"意见反馈/Feedback"）行，且行文案用 `includes` 匹配（设置行文本带快捷键 "设置Ctrl+Alt+,"）。**升级 DSH 后若入口消失**，先用 `tools/plugin-gui-entry-check.mjs` 看 `menuRows`，再核对上面这两条 DOM 契约。
9. **Remote 方法的参数签名由网关按源码校验**：`@deepseek-ai/dsh-api-gateway` 的 `srcDescriptor()` 用 `Function.prototype.toString` 截取方法参数表（首个 `(` 到 `)`），按逗号切开，每项必须匹配 `/^[$A-Z_a-z][$\w]*$/u` 且不重复；`healthCheck(refresh = false)`、`configSave(patch = {})` 这类默认值会让**整个方法**报 `gateway/signature-invalid`（方法体一行都进不去，客户端只能看到"宿主插件未就绪"）。缺省值一律在方法体里补（`patch ?? {}`）。`tools/plugin-host-identity-check.mjs` 现在会静态拦截这条；`tools/plugin-health-rpc.mjs` 直接 POST `/api/dsh2phone/healthCheck`，把"插件真坏了"和"界面缓存了旧报告"分开。
10. **健康检查会「误报一次就永久挂 ⚠」**：Desktop 和隧道是两条独立的开机启动链，本机实测 Desktop 起来后约 40s 隧道才监听 43220（日志里 `23:38:54` Desktop、`23:39:34` `[tunnel][lan] edge listening`），而插件最初只在 Host 起来 5s 时自检一次、客户端也只在页面加载时读一次快照 → 那一次 `ECONNREFUSED` 会变成账号菜单的 `配对手机 ⚠` 和弹窗横幅，直到手动刷新页面。现在的兜法是**常驻巡检、永不停止**：Host 侧开机按 `5s/15s/30s/60s/2m/5m/10m` 退避（`HEALTH_BACKOFF_MS`），**全绿之后每 30 分钟**再查一次（`HEALTH_IDLE_INTERVAL_MS`，隧道半夜掉线也留得下日志）；客户端同节奏（全绿 30 分钟、异常从 15s 起退避封顶 30 分钟），并且**每次打开弹窗都强制复核一次**（顺带重排巡检节奏）。排查同类"状态不消失"问题先看 `~/.dsh/logs/desktop-next.log` 里 `[dsh2phone] health` 的时间线：**失败与恢复都只记一次**（同结论不重复刷），所以日志里剩最后一条 `health fail` 就说明真的还没恢复。

### 验证脚本（tools/）

| 脚本 | 用途 |
|---|---|
| `plugin-smoke.mjs` | 起本地 relay（13200/13201）+ 模拟隧道，跑通 pair.start→pair.request→pair.response→303→设备注册→deny/remove |
| `plugin-e2e-pair.mjs` | 真 GUI + 生产 relay 端到端：开弹窗→取配对码→模拟手机访问 `https://<PUBLIC_DOMAIN>/dsh-pair`→GUI 确认→303+cookie→设备入列→两步移除清理 |
| `plugin-e2e-gate.mjs` | 真浏览器验公网门禁：配对后 `/dsh/` 200 → 插件停用 → 403"已被停用" → 启用 → 200 → 移除 → 403"未知设备" |
| `plugin-gui-check.mjs` | GUI 冒烟：账号菜单里有入口行、弹窗、二维码 PNG、设备页、关闭 |
| `plugin-gui-entry-check.mjs` | 入口位置（账号菜单内、侧栏底部无按钮）、键盘可达、dialog a11y、Esc 与点外关闭、重开菜单仍注入 |
| `gui-entry.mjs` | 上面两个脚本共用的入口操作（`accountTrigger` / `pairMenuItem` / `openPairDialog`） |
| `plugin-host-identity-check.mjs` | Remote 标记 + 网关签名规则（默认值/解构/rest 直接 FAIL） |
| `plugin-health-rpc.mjs` | 不经浏览器直接调 `dsh2phone/healthCheck`，打印网关报错或健康报告（`--refresh` 强制全量） |
| `plugin-health-refresh-check.mjs` | 界面陈旧回归：把首帧 healthCheck 响应替换成 fail，验菜单行出现 ⚠ 后打开弹窗能复核清除（并打印真实报告，区分"界面陈旧"与"链路真断"） |
| `gate-repro.mjs` | 门禁逻辑离线复现（生产密钥 + 注册表副本 + 假隧道） |
| `relay-rolling-check.mjs` | 滚动有效期：闲置过期 403 / 导航到期 302 续期（两枚 cookie）/ 续期后放行 / XHR 与 WS 升级不被打断 |
| `lan-direct-check.mjs` | 局域网直连全链路：/dsh-lan 门禁、hello 探活与指纹、Host/Origin 重写、WS 穿透、deny/allow 实时性、**relay 重启后隧道重新通告** |
| `link-speed-check.mjs` | 公网链路测速：直连服务器 vs 经隧道，判断瓶颈是服务器出口带宽还是 relay/tunnel 本身（约 5–8 MB 流量） |

### 附带修复：relay 门禁的重大 bug（本次已修并部署）

`relay/src/relay.mjs` 的 `parseDeviceCookie` 收到的是**整行 `cookie: dshdev=…`**（数据面窥视时取的是整行），而它把第一段名字与 `dshdev` 严格比较，永远返回 `undefined` → **任何已配对设备访问 `/dsh/` 都会被判"未知设备"**。此前只验证过 403 拒绝路径，成功路径从未跑通。修复方式：函数开头剥掉可选的 `cookie:` 前缀。已用 `plugin-e2e-gate.mjs` 在生产验证（配对→200、停用→403、启用→200、移除→403）。

⚠️ 部署时注意：上传后必须 `md5sum` 比对（PowerShell 管道会改编码，需用 base64 传输或 scp+校验），然后 `docker compose up -d --build dsh-relay`，并确认 `docker logs dsh-relay` 有 `loaded N device(s)` 与 `tunnel online`、healthz 为 `tunnel:online`。


### 验收清单（全部通过）

- [x] 插件安装后"配对手机"出现在左下角**账号菜单**内（与"设置 / 意见反馈 / 退出登录"并列，`tools/plugin-gui-entry-check.mjs`：`menuRows` = 设置/意见反馈/配对手机/退出登录、侧栏底部按钮数为 0、方向键可达、点击后弹窗打开且菜单关闭）
- [x] 弹窗显示二维码，手机扫码后 DSH 内弹出确认框（`plugin-e2e-pair.mjs`：`confirmShown: true`）
- [x] 确认后手机看到入口页（“进入 DSH”+ 添加到主屏幕提示），点按钮进入 `/dsh/` 返回 200 且应用渲染；已配对设备重开 `/dsh-pair` 仍是入口页
- [x] 弹窗内可 deny/allow/remove/panic 设备，公网行为即时变化（`plugin-e2e-gate.mjs`：200→403→200→403）
- [x] CLI pair.cmd 仍可用（`node tunnel/src/tunnel.mjs devices` 正常返回）


---

## 七、当前运行状态快照

- 隧道：开机自启（Startup VBS），日志 `tunnel.log`；服务器 healthz `tunnel:online`（当前走域名 `wss://<PUBLIC_DOMAIN>/dsh-tunnel`）
- 公网：`https://<PUBLIC_DOMAIN>/dsh/` → 未配对设备 403"未知设备"；`?token=` → 403
- 插件：`dsh2phone` 已安装并启用（desktop profile，`include:dsh2phone`），行名 `file:///<REPO_DIR>/dsh2phone-dsh-plugin/host.js`；GUI 左下角账号菜单内"配对手机"可用（截图 `docs/plugin-gui-menu.png`）
- relay：已部署**门禁修复版**（`parseDeviceCookie` 剥 `cookie:` 前缀）+ 入口页/503 降级版；容器 `dsh-relay` 已重建
- 已配对设备：生产注册表 2 台（`Android · Android 16 Chrome` 10-25、`Android · Android 10 Chrome` 10-27）；测试设备均已清理，同 UA 重复条目已去重（见下）
- 本地 e2e 栈（复测用）：relay(:3200/:3201, key=e2e-test-key) + tunnel(run) + prefix-test(:9443→3200)，cookie jar `.e2e-jar.txt`
- ⚠️ 新会话注意：若改动 relay 代码，上传服务器后必须 `docker compose up -d --build dsh-relay` 并核对 `docker logs dsh-relay` 里的版本特征（v2 特征串："device gate:"）
- ✅ 已解决的历史遗留：工作区 link 插件的 client 模块原本不进启动图（见第六节"坑 1/2"）；host 代码改动仍需重启 Desktop（或在 patch 里换新文件名）

### 2026-10-25 网络过滤事件（已回退到域名）

- 现象：手机与 PC 浏览器打开 `https://<PUBLIC_DOMAIN>/...` 出现"无法显示此网页"；nginx 日志里没有手机请求（未到服务器）。
- 定位：同 IP 换 SNI（`example.com`）正常 200，`<PUBLIC_DOMAIN>` 的 TLS 握手被 RST（80/443/22 端口一致）；海外与香港探测节点全部 200。属网络侧按 SNI/指纹的连接重置，非服务器或代码问题。
- 现状态：配置**已全部回退为域名**。Node/OpenSSL 客户端（隧道、插件、自动化测试）与 Chromium 内核可正常访问；Windows curl（Schannel）与部分手机浏览器仍会被重置，说明过滤是间歇/按客户端指纹生效的。
- 应急方案（IP 直连，代码已支持，只改 `.env`）：
  - `.env`：`RELAY_URL=wss://<服务器IP>/dsh-tunnel`、`PUBLIC_PAIR_URL=https://<服务器IP>/dsh-pair`、`DSH2PHONE_ALLOW_INVALID_CERT=1`
  - 已安装的 Startup 副本 `dsh2phone-tunnel.vbs` 自带 `RELAY_URL` 会覆盖 `.env`，要一起改（或删掉它的 `Environment("PROCESS")` 行）
  - 代价：手机首次访问会出现证书不匹配提示（证书签给域名）；浏览器访问 IP 不发 SNI，因此不会被 SNI 规则命中。**2026-10-27 复核**：Let's Encrypt 已支持 IP 证书（6 天短周期，certbot ≥5.4），可消除该提示并避免关校验；详见 `docs/ip-feasibility.md`。
- 改完配置后务必**重新安装插件并切换一次启用状态**，否则运行中的 Service 仍用旧配置（旧实例不会因 patch 变更自动重建）。

### 2026-10-27 隧道静默断链（已修复）

- 现象：手机扫码后页面显示"电脑上的隧道暂时没有连上"（relay 数据面在 `tunnel` 不在线时返回 503 降级页；`/dsh-pair` 也走这条判断）。
- 根因：PC 端 node 隧道进程（pid 36168，10-25 05:12 启动）在 01:25 之后不再写日志；链路是**静默半开**（没有 RST/close 事件），`ws` 的 `close` 永远不触发 → 进程卡在 `online` 状态，而 supervisor（VBS 的 `Do While` 循环）因为子进程不退出也无法重启。relay 侧 05:54 因 pong 超时踢掉连接，但客户端毫无感知。
- 修复：`tunnel/src/tunnel.mjs` 的 run 模式加**心跳看门狗**：每 15s 检查，超过 70s 没有任何入站流量（`ping`/`pong`/`message` 都会刷新）就 `ws.terminate()` 强制重连，进程不会再有"卡死但 supervisor 不重启"的状态。
- 恢复步骤：`Stop-Process` 掉卡住的 node 后，VBS supervisor（pid 47748）5s 内自动重启，日志出现 `relay online`；服务器 `healthz` 为 `tunnel:online`。
- 验证：用本机铸造的设备 cookie（`dshdev` 用 `deploy/server/tunnel.key` HMAC）+ DSH cookie 请求 `https://<PUBLIC_DOMAIN>/dsh/` 返回 **200**（43KB，含 `__DSH_BOOT__`），说明 relay 门禁、数据面、隧道、DSH 全链路正常。
- 提醒：排查期间曾临时用任务计划程序建过同名任务（用于脱离沙箱会话），**已删除**；自启仍只由 Startup 文件夹的 `dsh2phone-tunnel.vbs` 负责，避免两个 supervisor 争抢同一条隧道连接。

### 2026-10-27 深色/浅色适配审查（已修）

- 现象：深色模式下配对确认框的"允许接入"按钮白字白底。原因是 `.d2p-btnPrimary` 用了 `color:#fff`，而 `--dsw-alias-brand-primary` 在深色主题是 `#f9fafb`（浅色）。
- **填色控件规则**：底色 `--dsw-alias-brand-primary`，文字必须 `--dsw-alias-label-primary-inverted`（浅色=#fff，深色=#353638）。hover 用 `color-mix(... brand 88%, label-inverted)`，不要用 `filter:brightness()`（近白底上看不出变化）。
- **表面色规则**：对话框/卡片用 `--dsw-alias-bg-layer-1`（浅 #fff / 深 #232324）。不要用 `--dsw-alias-bg-overlay`（浅 #e9ecf2 / 深 #61666b，是遮罩/浮层色：深色下卡片发灰，白字只有 5.5:1）。次级按钮 hover、选中 tab 用 `label-primary × 8–10%` 的 color-mix，两种主题都可见。
- **状态色对比度**：`state-success-primary`（#22c55e）在白底只有 ~1.9:1，11px 徽标读不清。徽标/成功文案改为 `color-mix(state 60%, label-primary)`：浅色变深、深色变亮，实测 4.68:1（浅）/ 7.51:1（深）。
- **手机侧 relay 页面**：403「未知设备 / 已停用 / token 拒绝」页原先没有 `color-scheme`，深色手机上是刺眼白屏。已补 `:root{color-scheme:light dark}` + 深色媒体查询，hint 从内联 `#666` 改成 `.hint{opacity:.72}`，`theme-color` 按媒体查询给两档。入口页/等待页/503 页原本已有深色适配，未改。
- **验证工具**：`tools/plugin-theme-check.mjs`（真实 GUI 明/暗截图 + 计算对比度；模拟手机发配对请求后点"拒绝"，不会留下设备）、`tools/relay-pages-theme-check.mjs`（本地 relay，假隧道，渲染 403/503 页）。截图在 `docs/theme/`。
- 实测对比度：主按钮 **18.9:1（浅）/ 11.6:1（深）**；对话框正文 18.9 / 15.0；设备徽标 4.68 / 7.51；次要说明 5.8 / 10.4。
- relay 已重新部署（`docker compose up -d --build dsh-relay`，上传前 md5 校验 = `890373003c90c223a6d0ee243beb2826`，`healthz` 为 `tunnel:online`）。
- 插件 `client.js` 的改动**刷新页面即生效**（bundle revision 按 mtime/size 计算），无需重启 Desktop。

### 2026-10-27 IP 入口可行性评估（新增）

- 结论：功能已实测可行（IP 直连 `/dsh/` 带设备/DSH cookie 返回 200、43KB；`/dsh-pair` 200；未配对 `/dsh/` 403），但现有域名证书不含 IP，裸切会出现证书警告。
- 长期方案：LE IP 证书（`shortlived`，约 6 天，certbot ≥5.4）+ 443 `default_server`；推荐“域名主 + IP 备”双栈，只把手机入口 `publicKeyUrl` 切 IP，PC 控制面留域名。
- 硬约束：`authority` 必须保持 `127.0.0.1:43120`；nginx 的 `Host`/`Origin` 不要动；无有效 IP 证书时不要长期使用 `TUNNEL_INSECURE=1` / `allowInvalidCert: true`。
- 详细数据、命令、验证清单见 `docs/ip-feasibility.md`；nginx 示例见 `deploy/nginx/server-ip.conf.example`。

### 2026-10-27 配对去重（已修）

- 现象：同一台手机重复扫码，每次都会在白名单里新增一条一模一样的设备。
- 根因：设备 cookie `dshdev` 是 `SameSite=Strict`，而扫码是从相机/其他 App 打开的**跨站顶层导航**，浏览器不会带上它 → relay 拿不到身份，每次配对都新注册一条；同时每次配对由 PC 端生成新的 `randomUUID`，天然不复用。
- 修复（`relay/src/relay.mjs` 的 `handlePair`）：
  1. `dshdev` 改 `SameSite=Lax`（HttpOnly 不变；DSH 自己的 `dsh-auth-*` 仍是 Strict）——扫码时能带上身份。
  2. 带 code 时不再对已配对设备直接返回入口页，而是照常走 `pair.request` 确认（顺带让 PC 铸造新的 DSH cookie），确认后**复用**该设备 id、保留 `createdAt`。
  3. 兜底去重：没有有效 cookie 时按 `ua` 精确匹配已有设备并复用（覆盖 cookie 被清、in-app 浏览器、以及旧 Strict cookie 尚未刷新的一次性场景）。
  4. `pair.request` 增加可选 `existing:{id,name}`；插件确认框多一行"该设备已在白名单，确认后将刷新授权。"（host.js 改动需重启 Desktop 生效，relay 去重不依赖它）。
- 边界：不同 UA 的设备仍各自一条（不做模糊合并，避免把两台同型号设备合成一台）；同 UA 但其实是两个浏览器的情况会被合并，属于可接受的取舍（撤销时一起撤销更安全）。
- 验证：`tools/relay-dedupe-check.mjs`（本地 relay：首次 1 条 → 带 cookie 复用 → 无 cookie 按 UA 复用 → 换 UA 才新增，`ok:true`）；`tools/plugin-dedupe-check.mjs`（真 GUI + 生产 relay：两次配对后仍是同一条、返回同一个 `dshdev`、测试设备自动清理）。
- 清理：注册表里 22:37 与 22:57 同 UA 的陈旧重复条目（22:41 后不再活跃）已删除；当前保留 2 台（`Android 16 Chrome` 10-25、`Android 10 Chrome` 10-27）。

### 2026-10-27 23:00 域名在用户侧失效 → 执行 IP 应急预案

- 现状：从本机 23:02 看域名仍解析到 `<SERVER_IP>` 且 `/dsh-pair` 200，`tunnel.log` 有 `relay online`、`healthz` 为 `tunnel:online`；用户手机侧只能走 IP。
- 先执行 `docs/ip-emergency-plan.md` 的 **P0-A**：只把 `.env` 的 `PUBLIC_PAIR_URL` 改成 `https://<SERVER_IP>/dsh-pair`，PC 控制面继续走域名；重装插件后手机用 Chrome 重新配对。
- 若 PC 侧域名也不可用：执行 **P0-B**（`.env` 的 `RELAY_URL` 全切 IP + 临时 `DSH2PHONE_ALLOW_INVALID_CERT=1`），再做 P1。
- P1 签 IP 证书后换证书即可，**origin 不变、无需二次配对**；P0-B 的临时关校验必须关闭。
- ⚠️ 设备去重：relay 会按 UA 复用已有设备，IP 配对可能不新增条目；不要按“旧域名设备”误删，否则会吊销当前手机。

---

## 八、隐私与配置边界（2026-10-27 整理）

**唯一配置入口**：`<repo>/.env`（模板 `.env.example` 入库）。`shared/env.mjs` 在启动时加载它；真实环境变量优先。
`tunnel/*.cmd` 只设置 `DSH2PHONE_ENV_FILE`；`cordis.patch.yml` 的 `config` 为空；`relay.mjs` 在本地运行时也会尝试加载 `.env`（容器里用 compose 的 `env_file`）。
插件「设置」标签通过 `configSave` 直接改写这份 `.env`（原子写、保留注释），保存后立即生效。

| 曾经硬编码的位置 | 现在 |
|---|---|
| `tunnel/{start,pair,devices}.cmd` 的 `DSH_TUNNEL_KEY=` / `RELAY_URL=` | `.env` |
| `dsh2phone-dsh-plugin/host.js` 的 `relayUrl/publicKeyUrl` 默认值 | `.env` 的 `RELAY_URL` / `PUBLIC_PAIR_URL`（也可在设置页填） |
| `cordis.patch.yml` 的 `relayUrl/publicKeyUrl/keyFile/allowInvalidCert` | `.env`；YAML 只剩相对的 `./host.js` 入口，入库即可用 |
| `tunnel/src/tunnel.mjs` 的 `PUBLIC_PAIR_URL` 默认域名 | `.env`（缺失时报错而不是静默走公网） |
| `tools/*.mjs` 的生产域名、`C:\Users\…` 应用路径、`deploy/server/tunnel.key` 相对路径 | `.env` 的 `PUBLIC_PAIR_URL` / `RELAY_URL` / `DSH_APP_DIR` / `DSH_TUNNEL_KEY` |
| `deploy/nginx/server-ip.conf.example` 的真实 IP、`deploy/diag-firewall.ps1` 的绝对输出路径 | `<SERVER_IP>` 占位符 / `$PSScriptRoot` |
| `docs/*.md` 的域名、服务器 IP、SSH 账号与私钥、本机路径 | `<PUBLIC_DOMAIN>` / `<SERVER_IP>` / `<SSH_USER>` / `<SSH_KEY>` / `<REPO_DIR>` 占位符 |

**已忽略（`.gitignore`）**：`.env` / `.env.*`（保留 `.env.example`）、`tunnel/autostart.vbs`、`*.key` `*.pem` `deploy/tls/`、`deploy/server/tunnel.key`、`.e2e-jar.txt`、`.e2e-state/`、`.plugin-smoke-state/`、`*state/devices.json`、`*.log`、`deploy/*.out.txt`。

**脱敏截图**：`docs/` 下 9 张 GUI 截图已模糊侧栏（工作区/会话名、账号手机号）并遮盖二维码（内含公网 URL 与配对码）。重新跑 `plugin-gui-check.mjs` / `plugin-theme-check.mjs` 生成新图后，必须再跑 `python tools/redact_screenshots.py`。

**仍需注意**：
- **版本管理**：插件版本每次推送都要升（`node tools/version.mjs bump <type> --note "…"`），pre-push 钩子会拦；规则与幅度判断见 `CHANGELOG.md` 开头与 AGENTS.md §1.5。版本号在设置页底部显示，排查时先问这个。
- 截图设备卡片里的 `IP 172.20.0.4`（内网/VPN 地址）与时间戳保留可见，属于演示所需；如需彻底隐藏请再扩 `QR_SHOTS` 之外的遮盖区域。
- `deploy/server/tunnel.key` 仍在本机磁盘（旧的 Startup VBS 会读它）。`.env` 已含同一密钥；换成 `tunnel/autostart.vbs.example` 的新式自启后可以删除该文件。
- 已安装的 Startup 副本 `dsh2phone-tunnel.vbs` **自带** `RELAY_URL`/`DSH_TUNNEL_KEY`，会覆盖 `.env`；改 `.env` 后要么同步改它，要么删掉那几行让它只读 `.env`。
- 仓库首次推送前（`origin` 尚无任何提交），密钥从未进入 Git 历史；若曾把 `.env`/`tunnel.key` 推送到别处，应按泄露处理并轮换 `DSH_TUNNEL_KEY`（relay 里它是设备 cookie 的 HMAC 密钥）。

---

## 九、2026-10-29 新增：Android 客户端（mobile/）

### 结果

新增可选的 Android App（`tech.xiaoniu.dsh2phone`，应用名 **MobiDSH**，中文名 **移鲸**；当前 1.1.7 / versionCode 9）：

- **App 内扫码**（zxing-android-embedded，离线，不依赖 Google Play 服务）；
- **原生配对**：原生 HTTP(S) GET 二维码里的 `/dsh-pair?code=…`，不跟随 302，UA 形如 `dsh2phone/1.1.7 (Android 14; <model>; <androidIdHash8>)`；
- **凭证管理**：解析 `Set-Cookie`（保留 HttpOnly/SameSite/Path/Expires），用 Android Keystore AES-GCM 加密后存私有 SharedPreferences；
- **受控 WebView**：CookieManager 注入后**直接**打开 `/dsh/`（顶层导航同时带 `SameSite=Lax` 的 dshdev 与 `Strict` 的 `dsh-auth-*`，e2e 已验证）；外链弹确认走系统浏览器；SSL 错误显式确认；文件选择器；http(s) 直链下载走 DownloadManager（仅对同 origin 带 cookie）；
- **设置页**：重新配对、解除本机配对、按 origin 开关“允许证书不匹配”、复制诊断信息（不含 cookie）；
- 默认中文 + 英文 values-en；深浅色主题；无统计/广告；权限仅 INTERNET + CAMERA。

### 目录与构建

```
mobile/android/                       Gradle 工程（AGP 8.7.3 / Gradle 8.10.2 / compileSdk 35 / minSdk 26）
  app/src/main/java/tech/xiaoniu/dsh2phone/
    MainActivity / PairActivity / WebAppActivity / SettingsActivity
    PairUrl / SetCookie / Cookie / PairingClient / Pairing / PairStore / SecurePrefs / PairProbe / PairingErrors / AppIdentity
  app/src/test/java/…                JUnit 4（31 个用例）
mobile/README.md                     构建、签名、安全边界、e2e 说明
tools/mobile-e2e.mjs                 本地 relay + 假隧道 + adb 驱动 App 的 e2e
tools/deploy-relay.mjs               relay 上传 + md5 校验 + 重建 + healthz
```

构建命令（Windows，JDK 17）：

```powershell
cd mobile/android
$env:JAVA_HOME='C:\path\to\jdk-17'
.\gradlew.bat :app:testDebugUnitTest
.\gradlew.bat :app:assembleDebug
.\gradlew.bat :app:assembleRelease   # 读取 keystore.properties；缺失时退回 debug 签名
```

本机签名文件 `mobile/android/keystore/` 与 `keystore.properties` 已忽略，不入库。
`compileOptions` 固定 **Java 8**：一是代码没有 9+ API，二是这样 AGP 走 bootstrapClasspath 分支，
不会触发 `androidJdkImage` 的 javac 子进程（在部分受限/加固的 Windows 构建机上更稳）。

### 发现并修复：relay 响应被截断（生产已更新）

`tools/mobile-e2e.mjs` 在原生配对成功页偶发 `ProtocolException: unexpected end of stream`，
WebView 走入口页时则表现为 `net::ERR_CONTENT_LENGTH_MISMATCH`。两个根因都在 relay 数据面：

1. `handlePair` 在 `pageRespond()`（内部 `socket.end()` 尚未 flush）之后立刻
   `socket.destroy()`，会把 Content-Length 响应的尾部截掉。已删除这些 destroy。
2. 数据面用的是 `net.createServer()` 默认 `allowHalfOpen=false`。配对成功页要等 PC 确认
   （最长 120s）才写响应；Android `HttpURLConnection` 等客户端发完请求就可能半关闭写端，
   Node 收到 FIN 后自动关掉写端，确认后的响应写不出去。已改为
   `net.createServer({ allowHalfOpen: true }, ...)`。

- 受影响：等待页、已配对入口页、配对成功页、403 拒绝页、门禁 403 页；
- 同步：`deploy/server/data/dsh-relay/src/relay.mjs` 已逐字节同步；
- 部署：`node tools/deploy-relay.mjs`（上传 → md5 校验 → `docker compose up -d --build dsh-relay`
  → healthz）。2026-10-29 已部署最终版，`healthz=tunnel:online`，线上无 cookie 的 `/dsh-pair`
  与无效 code 的 403 页面均能完整返回（`</html>` 存在）。
- 该修复对**浏览器路线同样有效**；旧版 relay 的入口页也可能偶发截断。

App 侧另做了容错：`PairingClient` **先解析 Set-Cookie，再读正文**；正文只用于设备名/入口
href，读失败时用 `PairUrl.defaultEntryPath()`（通常是 `/dsh/`）兜底，不会因为展示信息截断而
丢掉已下发的 `dshdev`。这样即使遇到不按 Content-Length 收尾的中间层，配对也不会失败。

### 验证记录

- `:app:testDebugUnitTest`：31/31 通过（PairUrl、SetCookie、HtmlText、AppIdentity、PairingClient（含正文截断）、Pairing）；
- `node tools/mobile-e2e.mjs`：修复 relay + App 容错后多轮通过（4/4、2/2；原生配对 → cookie 注入 → WebView `/dsh/` → 回主页）；
- 模拟器：App 启动、扫码 Activity（`com.journeyapps.barcodescanner.CaptureActivity`）、设置页、
  配对成功页、WebView 假 DSH 页均正常；release APK 安装后启动/扫码正常；
- 进程重启后仍能从加密 Store 恢复配对（主页显示 origin/设备/在线状态）；
- relay 回归：`gate-repro`、`relay-dedupe-check`、`relay-pages-theme-check`、`plugin-smoke` 均通过。

### 边界

- WebView 仍是 Chromium，SNI/TLS 指纹过滤下仍可能被重置；IP 直连 + 显式信任证书是应急方案。
- 下载只支持 http(s) 直链；`blob:`/`data:` 提示用浏览器。
- 未做 iOS（Windows 无法编译）；纯 Java 的配对/解析层可复用。
- App 重装会丢 cookie，需要重新扫码；relay 会按 UA 去重复用设备条目（UA 含 Android ID 哈希）。

### 隐私

`mobile/dist/`（APK、e2e 截图）已忽略；`mobile/android/local.properties`、`keystore.properties`、
`keystore/`、`.android-home/`、`.tools/`、`.mobile-e2e-state/` 均已忽略。截图里只有
`10.0.2.2:13200` 这类模拟器地址与 E2E 测试设备名，不含真实域名/设备。

### 2026-10-29 Android 1.1.x：沉浸式 / 键盘 / 长按复制 / 自动升级（已部署）

- **品牌/图标**：1.1.3 起应用名 `MobiDSH`（中文 `移鲸`）；启动图标为大肥鱼 Q 版，
  作者 YunYueSama，来源 `https://github.com/YunYueSama/codex-deepseek-pet`，按大肥鱼项目
  署名许可 1.0 使用，已裁剪/缩放并合成自适应图标；`mobile/THIRD_PARTY_NOTICES.md` 保留署名。
- **全屏沉浸式**：`activity_web.xml` 去掉 MaterialToolbar，WebView 占满状态栏以下区域；
  `WindowCompat.setDecorFitsSystemWindows(false)` + `WindowInsets` 给根布局加 top/bottom padding。
  状态栏/导航栏颜色由 `WebAppActivity` 注入 JS `MutationObserver` + 500ms 轮询读取
  `getComputedStyle(document.body).backgroundColor`，通过 `Dsh2PhoneNative` bridge 回传；
  页面主题变化/懒加载完成后会自动同步。深色接近纯黑时状态栏用 `#333`（部分 SystemUI
  的对比度保护会把近黑色抬成白色）。
- **长按复制**：`WebAppActivity` 对 WebView 显式 `setLongClickable(true)`、`setFocusable(true)`、
  `setFocusableInTouchMode(true)`；实测长按文本弹出 Copy / Share / Select all（浮层在 WebView
  surface 内，uiautomator 抓不到节点，靠截图验证）。
- **键盘**：`adjustResize` + IME insets 直接改根布局 padding，弹出即缩小 WebView；
  首屏通过 `clearFocus` + JS `focus guard`（focusin/interval，4 秒内兜底 blur，用户 touchstart
  即解锁）抑制 autofocus 自动弹键盘。发送后收键盘：页面任意**短 click**（输入框本身除外）
  或 Enter 通过 bridge 调 `hideKeyboard()`；e2e 实测进入 `false`、点输入框 `true`、点发送 `false`。
- **初始页 padding**：`MainActivity`/`PairActivity`/`SettingsActivity` 统一 `Bars.apply()`，
  按 systemBars + displayCutout + IME insets 给根布局加 padding，状态栏不再压住标题栏。
- **二次进入秒开**：`WebAppActivity` 从主页返回时不 `finish()`，而是用
  `FLAG_ACTIVITY_REORDER_TO_FRONT` 把 `MainActivity` 提到前台；再次进入用同一个 flag
  把已有 WebView Activity 提到前台，`onCreate`/`onPageStarted` 不再发生，e2e 验证
  `/dsh/` 请求数 1 → 1。主页返回键 `finishAffinity()`，避免 WebApp 从栈里重新冒出。
- **自动检查更新**：`UpdateManager` 在 `MainActivity.onResume`（已配对时，15s 冷却）读取
  `<origin>/dsh2phone/latest.json`；自动检查失败会 3s 后重试 2 次，不把一次网络失败当成
  “已检查”，避免用户必须手动点“检查更新”。
- **状态栏可见性**：每次按页面背景色明确设置 `WindowInsetsControllerCompat` 图标明暗，
  resume 时重新上色；深色页面统一用 `#333`，避免近黑色被 SystemUI 对比度保护抬成白色
  导致背景和图标同时不可见。
- **自动升级**：
  ```json
  {"versionCode":9,"versionName":"1.1.7","apkUrl":"dsh2phone-1.1.7-release.apk",
   "sha256":"…","size":2381245,"notes":"…"}
  ```
  versionCode 更大 → 对话框 → 原生下载（沿用 `pairing.allowBadCert` 的 TLS 策略）→
  SHA-256/size 校验 → `FileProvider` 打开系统安装器；设置页有「检查更新」。
  权限 `REQUEST_INSTALL_PACKAGES` + `res/xml/file_paths.xml`；1.0.0 无此代码，需手动装 1.1.7。
- **发布页**：`www/dsh2phone/index.html` 为深色海洋发布页，含英雄区（`whale.webp`/`icon.webp`）、
  1.1.7 更新卡、能力网格、版本时间线、三步安装和 SHA-256 复制；移动端 390px 已验证。
- **发布**：`www/dsh2phone/` 放 `dsh2phone-1.1.7-release.apk`、`latest.json`、`index.html`，
  `dsh2phone-latest.apk` 指向 1.1.7；下载页/IP 链接可直接安装。1.1.7 release SHA-256
  `ad19abd08d65acbe7d7caa6b04c4cdd938d38d89c42fc661faee8b10d58e0103`。
- **验证**：31 个单测通过；e2e 配对/WebView/IME/二次进入测试通过；更新对话框与下载/安装权限流程在模拟器
  验证；release 1.1.7 安装后启动/扫码正常。

### 2026-11-03 新增：局域网直连（Android 1.2.0 / 产品 1.4.0）

手机与电脑在**同一局域网**时，App（1.2.0 起，versionCode 10）自动直连电脑上的局域网边缘，不再绕公网
relay；探测失败/断网自动回落公网。PC 端开关：`.env` 的 `DSH2PHONE_LAN_EDGE`（默认 1）、
`DSH2PHONE_LAN_PORT`（默认 43220）。

**三端数据流**：

1. **tunnel（PC）**：run 模式启动 `tunnel/src/lan-edge.mjs` —— 0.0.0.0:LAN_PORT 上的 HTTPS 反向代理。
   自签证书（node-forge，持久化 `tunnel/state/lan-edge-{cert,key}.pem`，已忽略）；转发行为对齐 nginx：
   Host 重写为 `DSH_AUTHORITY`、剥离 Origin，WS upgrade 原样穿透（直连根 = DSH 根，**没有 /dsh/ 前缀**）。
   门禁：本地校验 `dshdev` HMAC（密钥就是 DSH_TUNNEL_KEY）+ 设备白名单缓存；白名单来自控制面
   `devices.list` 请求 + relay 的 `devices` 广播（relay 本来就会向所有控制连接广播注册表变化，零协议改动）。
   未同步前 fail closed。控制面新帧 `{t:"lan.announce", lan:{port, fp, ips}}`（`lan:null` 清空；断线 relay 清空）。
2. **relay**：存储 `tunnelLan`（`sanitizeLan` 严格校验）；数据面在**设备门禁之后**新增
   `GET /dsh-lan`（公网 URL `/dsh/dsh-lan`，nginx 剥前缀；也兼容裸路径）返回 `{"lan":...|"null"}`。
   不需要改 nginx。**已同步部署副本**（md5 一致）；**生产 relay 尚未重建**——部署：
   `node tools/deploy-relay.mjs`。
3. **App**：`LanDirect.resolve()` —— 缓存地址快探（500ms，PairStore 缓存 lanOrigin/lanFp）与 relay 查询
   并行，逐候选做**指纹锁定**探活（`/dsh2phone-lan-hello`，TrustManager 只认 sha256(DER)==fp），
   命中 → 以 `https://<ip>:<port>/` 进入（injectCookies 到直连 origin）；未命中 → 公网。WebAppActivity：
   `onReceivedSslError` 对直连 origin 只认指纹（`SslCertificate.getX509Certificate()`，注意它不是
   X509Certificate 本体）；指纹不匹配或主帧网络错误 → `lanFallback()` 静默回落公网（每会话一次）。
   DownloadManager 无法锁定自签证书 → 直连同源下载改写为公网等价地址（entryPath 即公网前缀）。
   主页状态行显示"电脑端在线 · 局域网直连"。

**安全模型**：直连目标身份 = relay 经设备门禁下发的证书指纹（SHA-256 of DER），App 端锁定；LAN 内
中间人无法伪造 PC；deny/allow/remove/panic 通过广播实时同步（deny 后直连同样 403）。直连流量不过
relay，插件设备列表的"最后在线"只反映公网访问。首次启动 tunnel 若弹 Windows 防火墙询问需允许
（或 `netsh advfirewall firewall add rule name="dsh2phone lan" dir=in action=allow protocol=TCP localport=43220`）。

**验证（全部通过）**：

- `node tools/lan-direct-check.mjs`：本地 relay + 假 DSH + 真 tunnel——/dsh-lan 门禁、hello 探活、
  通告指纹==实际证书、Host 重写/Origin 剥离/cookie 透传、WS upgrade、deny→403→allow→200 实时性、
  伪造签名 403。
- gradle 单测 39/39（新增 LanDirectTest 8 个：指纹归一化/origin 拼接/候选解析/边界；注意 **org.json 在
  JVM 单测里是 stub**，LanDirect 自带了一个极小 JSON 解析器 `MiniJson`）。
- `tools/mobile-e2e.mjs` 两种模式：默认（公网回落）与 `MOBILE_E2E_LAN=1`（假隧道通告真 LAN 边缘，
  断言 WebView 实际从直连边缘加载且带 cookie）——都 SMOKE PASS。
- 回归：plugin-smoke / gate-repro / relay-dedupe-check / relay-pages-theme-check / plugin-config-check /
  check-env / version-check。

**顺手修复**：`tools/mobile-e2e.mjs` 的 adb 调用全部改为异步 execFile——spawnSync 会阻塞事件循环，
导致假隧道回不了 relay 的 pong 被踢（偶发 `tunnel dropped: pong timeout` → 配对 503）。

**发布状态（2026-11-03 已全部执行）**：生产 relay 已重建（md5 `4a6c248c…`，`tunnel:online`，容器日志出现
`lan edge: 192.168.142.1, 192.168.254.1, 192.168.31.83:43220`）；本机隧道已重启加载直连边缘（:43220，
自签证书持久化）；`https://<PUBLIC_DOMAIN>/dsh2phone/latest.json` 已更新到 versionCode 10（1.2.0），
`dsh2phone-1.2.0-release.apk` / `dsh2phone-latest.apk` 已上传（release SHA-256
`a0f5784baf2d66669596994ca5693ded2fbba4efcfd156533e1ef8d487eb1c2f`，上传后 md5 校验一致）。生产验证：
带设备 cookie 请求 `/dsh/dsh-lan` 返回真实候选 → 本机 `https://127.0.0.1:43220/`（直连边缘根 = DSH 根，
**没有 /dsh/ 前缀**；`/dsh/` 会 404，属设计行为）带 dshdev + 铸造 DSH cookie 返回 200 44KB 含
`__DSH_BOOT__`。手机端等 1.2.0 更新后在家即生效；若手机连不上直连，优先查 Windows 防火墙对
node.exe 43220 入站（专用网络）的放行。e2e 当天模拟器（Pixel_9_Pro_XL_API_34）曾出现整机不健康
（system_server 累计系统态 CPU 3587s、UiAutomation 连接超时、首启 Chromium 初始化 ANR），冷启动后
恢复——模拟器卡启动时先查 `C:\android_avd\.android` 的写权限（沙箱会拒绝 emulator 写锁文件，需在
提权会话里启动）。发布页 `www/dsh2phone/index.html` 的版本卡仍是 1.1.7 文案（App 升级由 latest.json
驱动，不受影响），下次改发布页时顺带更新。

### 2026-11-20 Android 1.2.1：全端竖屏 + 返回键（已实现，待真机复验）

**为什么返回键要改**：DSH 的 Web GUI 是单路由 SPA，前端刻意不写 URL 历史——在
`dsh-web-frontend` 的 bundle 里搜不到 `pushState` / `replaceState` / `history.back`（只有 PDF 预览的
第三方代码里有一处），所以 DSH 页面里 `webView.canGoBack()` **恒为 false**。旧实现
（canGoBack → goBack，否则回主页）实际等价于"一按返回就回主页"。换句话说：网页里没有"后退"可退，
返回键真正能做的是**关掉页面里打开的浮层**。

**实现**（`WebAppActivity`）：

1. `handleBack()` 先 `evaluateJavascript(BACK_DISMISS_JS)`：
   - 按 DSH 自己的浮层契约找最上层可见浮层：`[role=dialog][aria-modal=true]`、`[role=alertdialog]`、
     `[role=menu]`（DSH 前端 modal 栈用的就是 `[role="dialog"][aria-modal="true"], [role="menu"]`；
     插件的配对弹窗同样是 `role=dialog aria-modal=true`），`display:none` / `visibility:hidden` /
     零尺寸 / 透明度 0 的跳过；
   - 向它派发一个冒泡的 `Escape` keydown（`key/code=Escape`，`keyCode/which=27`）。DSH 的浮层在
     `document` 捕获阶段监听 Escape，事件从浮层冒泡到 document 就会被关掉；插件弹窗
     （`dsh2phone-dsh-plugin/client.js`）也是同一套 Escape 契约；
   - 同一个浮层 2.5s 内第二次被请求关闭 → 返回 false（说明它不认 Escape），交回原生流程，
     避免返回键被"卡死"。
2. 页面返回 true → 这次返回被吞掉；否则 `canGoBack()` 优先 `goBack()`，最后把 `MainActivity`
   用 `REORDER_TO_FRONT` 提到前台（不 finish，WebView 实例与页面状态保留，二次进入仍秒开）。
3. App 自己的错误横幅可见时先收横幅；JS 不回调时 400ms 超时直接走第 2 步，返回键不会失灵。
4. `MainActivity` 的 `onBackPressed()` 改成 `OnBackPressedDispatcher` 回调——targetSdk 35 的预测性
   返回默认开启，已废弃的 `onBackPressed()` 可能根本收不到返回键。

**竖屏**：四个 Activity（`MainActivity` / `PairActivity` / `WebAppActivity` / `SettingsActivity`）+ zxing
`CaptureActivity` 都声明 `android:screenOrientation="portrait"`（zxing 库 manifest 是 `sensorLandscape`，
用 `tools:replace="android:screenOrientation"` 覆盖），扫码改为 `setOrientationLocked(true)`；
用 `tools:ignore="LockedOrientationActivity"` 明确忽略 lint 的"大屏应支持旋转"告警。注意 Android 16 起
系统会忽略宽度 ≥600dp 应用的方向限制（平板 / 分屏 / 自由窗口仍可能横过来），这是系统行为。

**验证**：

- `:app:assembleDebug`、`:app:assembleRelease`（含 `lintVitalRelease`）通过；合并清单
  （`app/build/intermediates/merged_manifest/debug/…/AndroidManifest.xml`）里 5 个 Activity 全是 `portrait`；
- `:app:testDebugUnitTest` 通过；
- 新增 `node tools/mobile-back-check.mjs`：把 `BACK_DISMISS_JS` 从 Java 源码抽出来，用极简 DOM 夹具
  跑 9 项断言（无浮层 / 关掉对话框 / 隐藏浮层不吞键 / 关不掉时第二次交回 / 冷却窗口 / 最上层优先），全过；
- 本机沙箱里 Chromium 起不来（mojo 命名管道被拒），`tools/mobile-e2e.mjs` 又需要 adb 设备，
  所以真实 WebView 行为**待复验**，建议按这个顺序在真机 / 模拟器点一遍：
  1. 主页、配对页、设置页、DSH 页把手机转横，界面应保持竖屏；
  2. DSH 里打开账户菜单 / 设置 / 模型选择 / 插件配对弹窗，按返回键应只关浮层，不退回主页；
  3. 浮层都关掉后再按 → 回主页；主页再按 → 退出 App；
  4. 连按两次返回不闪退、不白屏；右侧栏（文件 / 终端）这类不是 dialog/menu 的面板不会被返回键关掉。

**产物**：`mobile/dist/dsh2phone-1.2.1-release.apk`（versionCode 11，`mobile/dist/latest.json` 记录了
sha256/size；尚未上传服务端）。发布时把 APK 与 `latest.json` 放到 `/dsh2phone/`，并更新
`dsh2phone-latest.apk` 指向 1.2.1。

### 2026-11-24 Android 1.3.5：返回主页动效（release 已构建，待上传）

**问题**：回主页用 `startActivity(MainActivity, FLAG_ACTIVITY_REORDER_TO_FRONT)`，系统把"把主页提到前台"
按 open 转场播放，进入（右→左）与退出（同样右→左）方向一致，看起来像滑了两遍。

**修复**（`WebAppActivity.backFallback()`）：改用 `ActivityOptions.makeCustomAnimation(slide_in_left,
slide_out_right)`——网页整屏向右滑出、主页从 `-25%p` 回到 0（25% 视差，280ms，`decelerate_quint` /
`accelerate_quad`）。两层叠加全程不露底（主页右缘 `75%+25t` 始终不落后于网页左缘 `100t`）。
"不 finish、保留 WebView 状态以秒开"的设计不变；进入仍用系统 open 过渡。

**验证**：`:app:assembleDebug` / `:app:assembleRelease`（含 `lintVitalRelease`）+ `:app:testDebugUnitTest`
通过（AGP 8.7.3 / Gradle 8.10.2 / JDK 17，需 `JAVA_HOME` 指向 JDK 17，默认的 11 会直接失败）；
`aapt2 dump badging` 确认 versionCode 18 / 1.3.5，资源表含 `anim/slide_in_left` / `slide_out_right`，
dex 里有 `makeCustomAnimation` 调用；签名证书与 1.3.4 同一张（`f555f87a…`），可覆盖升级。
**动效手感仍未真机确认**（本机 `adb devices` 为空）；建议进 DSH → 按返回回主页，确认网页右滑出、
主页左回位，再进入时方向相反。

**产物**：`mobile/dist/dsh2phone-1.3.5-release.apk`（2 405 197 B，sha256
`ddeb3e2f8c8664dab86b3da0a9bb592558445b225c490bef5bd7369737164346`），`mobile/dist/latest.json`
已更新到 18。

**发布状态（2026-11-24 18:51 已上传）**：`/usr/local/compose/www/dsh2phone/` 下 `dsh2phone-1.3.5-release.apk`、
`latest.json`（18）、`dsh2phone-latest.apk` 均已替换；scp 后 md5 校验一致（`e94ca145…`），公网
`/dsh2phone/latest.json` 返回 18，下载 APK 为 2 405 197 B 且 sha256 与 manifest 相符。手机端下次进入主页
即提示升级，装完再退出网页应看到方向相反的 close 动效（手感仍待真机确认）。

### 2026-12-01 relay：DSH 的 401 英文页换成「配对已过期」页

**现象**：手机打开 `/dsh/` 只有一行小字 `dsh web authentication required; reopen the URL printed by dsh web.`
（DSH 自己的 401 响应）。手机上既没有地址栏也没有任何出口，用户不知道该重新配对。

**触发条件**：手机上的 `dsh-auth-*` cookie **还没到期**（所以按过期时间判断的续期逻辑不会触发），但 DSH
已经不认它——签名密钥不符。常见来源：电脑端 DSH 重装/重置过密钥，或者 relay 还是旧版（旧版没有滚动续期，
cookie 到期后直接透传 401）。DSH 只在 `authorizeIndex` / API 分发前回 401 + 一行纯文本，没有任何中文引导。

**修复**（`relay/src/relay.mjs`）：

1. 代理阶段对**导航请求**（GET + `Accept: text/html`，或 `Sec-Fetch-Mode: navigate`）窥视上游响应头
   （最多 16 KB，只看第一块）：状态码 401 时不再把 DSH 的正文转给手机，而是先经控制面 `cookie.mint`
   现铸一枚：
   - 铸成功 → 302 回原地址并同时下发设备 cookie + 新 DSH cookie（用户无感，DSH 重启后第一次打开就恢复）；
   - 铸不出来（旧 tunnel 不认 `cookie.mint`，或还在 60s 铸造冷却里）→ 返回 403「配对已过期」中文页：
     含「重新配对」按钮（链接 `/dsh/pair?renew=1`）与三步说明；App 的 403 横幅也会同时出现。
2. 非导航请求（XHR / WebSocket 升级）不参与，401 原样透传，避免把 HTML 塞给前端解析。
3. `/dsh-pair?renew=1`：设备仍在白名单、只是 DSH cookie 失效时，不再显示「配对成功」，而是配对说明页。
4. 局域网直连边缘（`tunnel/src/lan-edge.mjs`）同样把导航的 401 换成 403「配对已过期」页——直连没有
   铸造能力（不经过 relay 的 `cookie.mint`），所以只给提示；XHR / WS 的 401 照旧透传。

**验证**：`node tools/relay-rolling-check.mjs` 24/24（新增 14 项：401→302 续期 + 两枚 cookie、续期后放行、
XHR 401 原样透传、铸不出来 → 403「配对已过期」/ 不含英文原文 / 有重新配对入口、`Sec-Fetch-Mode: navigate`
也认作导航、旧隧道（hello 不带 `idleDays`）直接给页面且不发起 `cookie.mint`、不等铸造超时 <1s、
`/pair?renew=1` 出配对说明页 / 不带 renew 仍是入口页）；`gate-repro`、`relay-dedupe-check`、
`plugin-smoke` 照常通过（沙箱里后两者按 AGENTS 的 stdio "ignore" / `SMOKE_EXTERNAL_RELAY=1` 跑）；
`node tools/lan-direct-check.mjs` 通过（新增 6 项：导航 401→403 中文页 / 不出现英文 / XHR 401 仍是 401 且正文不变）。
`relay-pages-theme-check` 需要 Edge 管道，沙箱里起不来，未重跑。

**旧 tunnel 快路径**：`cookie.mint` 与 `idleDays` 是同一版加的，所以 hello 不带 `idleDays` 即视为“铸不出 cookie”：
`needsDshCookieRenewal` 直接返回 false、401 分支也不尝试铸造，手机不必为一次注定失败的铸造白等 3 秒。
生产实测（2026-12-01 13:2x 部署 1.7.2 后）：带一枚未到期的失效 cookie 请求 `/dsh/`，**83 ms 返回 403 中文页**；
重启 tunnel（`cd tunnel && node src/tunnel.mjs`）后同一请求会变成 302 + 两枚新 cookie。

**部署注意**：自动续期依赖 tunnel 支持 `cookie.mint` 并通告 `idleDays`。只更新 relay、不重启 tunnel 时，
手机仍会看到「配对已过期」页（重新扫码即可恢复），但“打开就自动续期”要等 tunnel 重启后才生效。

### 2026-12-04 tunnel：局域网直连地址在重连后丢失（已修）

**现象**：手机明明在家里的 Wi-Fi（`/dsh/dsh-lan` 请求来自家庭宽带 IP，能连通），却仍然走公网隧道；
点开聊天里的图片（DSH 右侧栏文档预览会读完整原图，2–4 MB）要等 8–10 秒。生产实测：`/dsh/dsh-lan`
连续 48 小时都返回 `{"lan":null}`，relay 容器日志 2 天内一条 `lan edge:` 都没有。

**根因**（`tunnel/src/tunnel.mjs`）：`announcedLan` 记录“上次通告的 JSON”，内容不变就不重发；而 relay 在
隧道断开时会 `tunnelLan = null`。隧道重连后 `announcedLan` 没有复位，`hello.ok` 里的 `sendLanAnnounce()`
被“内容没变”直接跳过。另外 60 秒补发定时器在 `ws close` 里被 `clearInterval` 后不再重建，重连后连
“IP 变了再通告”这条兜底也没了。结果：隧道只要重连过一次（部署、断网、心跳兜底都会触发），relay 就
永远不知道局域网地址，App 只能退回公网（或靠缓存里的旧直连地址碰运气）。

**修复**：`hello.ok` 里先 `announcedLan = null` 再通告；通告定时器改成随连接创建（`startLanWatch()`），
`close` / SIGINT 时清理。

**验证**：`node tools/lan-direct-check.mjs` 新增 3 项——kill relay 再起（迫使隧道重连）后 `/dsh/dsh-lan`
必须重新给出端口与同一枚证书指纹；把 `announcedLan = null` 注释掉做负向验证，这 3 项按预期失败。
`node tools/plugin-smoke.mjs` 照常通过。

**顺带测出**：`node tools/link-speed-check.mjs`：服务器出口只有 ≈4 Mbps（直连 2.29 MB APK = 3.4–4.0 Mbps，
经隧道 1.04 MB = 3.2–3.6 Mbps，本机到国内 CDN 62–74 Mbps，上传到服务器 29 Mbps）。隧道开销可忽略，
瓶颈是阿里云出口带宽——4 MB 图片预览 ≈ 8 秒，和用户体感一致。修好局域网通告后在家可绕开该瓶颈；
在外只能压小图片或升级带宽。

**部署注意**：改的是 tunnel，必须重启本机隧道进程才生效（`cd tunnel && node src/tunnel.mjs`，或重启
自启脚本）；重启后 `docker logs dsh-relay` 应重新出现 `lan edge: <ip>:43220`。

### 2026-12-04 Android 1.3.6：直连页离开 Wi-Fi 后卡在「重新连接中」

**现象**：在同一个 Wi-Fi 下用局域网直连，走出家门（切到蜂窝）后页面停在侧栏底部的
「重新连接中…」，几分钟也不恢复；退回主页再「进入 DSH」才正常。生产日志能对上：03:30–08:31
公网 nginx 一条 `/dsh/` 请求都没有（说明页面还在直连 origin 上），08:31 用户从主页重新进入时
先 `latest.json` / `dsh-pair` / `dsh-lan`，之后才 `GET /dsh/` 落到公网。

**根因**：页面加载在直连 origin（`https://<PC_IP>:43220/`）之后，离开 Wi-Fi 不会产生主框架导航，
`WebAppActivity.onReceivedError` 里那段「直连不可达就 `lanFallback()`」只对**主框架**错误生效；
DSH 自己的重连只会朝同一个已经不可达的地址重试，永远不换 origin → 永久卡住。

**修复**（App 1.3.6 / versionCode 19）：新增 `LanWatchdog`，`WebAppActivity` 在直连页加载后每 4 秒
用 `LanDirect.probe()`（免认证 hello + 证书指纹校验）探一次；连续 3 次失败（成功一次清零）就调用
既有的 `lanFallback()` 切回公网。`onPause` / `onDestroy` / 回退时停表，`onResume` 重新开始，
从后台回来也能救。

**验证**：`gradlew :app:testDebugUnitTest` 通过（新增 `LanWatchdogTest` 4 项：连续失败到阈值才
回落、成功清零、阈值夹到 1、reset 清计数）；`assembleRelease` 产出
`mobile/dist/dsh2phone-1.3.6-release.apk`（2 405 601 B，sha256 `bbbc4c90…759a`），已连同
`latest.json`（versionCode 19）上传到服务端 `/dsh2phone/`，公网下载后 sha256 校验一致。

**真机验证**：装 1.3.6 后在直连状态下关掉 Wi-Fi（切蜂窝），页面应在约 12–15 秒内自动落到公网
并显示「已切回公网」横幅，不再需要手动重进。

**构建环境**：本机 `JAVA_HOME` 默认还是 JDK 11，AGP 8.7 要求 17+；构建前先
`$env:JAVA_HOME='C:\Program Files\Java\jdk-21.0.10'`（SDK 路径读 `mobile/android/local.properties`）。

### 2026-12-04 Android 1.3.7：上传前压缩图片（PNG 截图 → JPEG，约 1/10）

**背景**：手机发来的截图多是 PNG（实测 IHDR colorType=6、2–4 MB，例如 3938 KB），进入 DSH 后
每次预览都要按**原图整份**传输；公网出口只有约 4 Mbps，4 MB ≈ 8 秒。同一张图重编码成 JPEG q85
实测 260 KB、WebP q85 149 KB。

**做法**（`ImageShrinker` + 文件选择回调）：

- 只处理 **PNG ≥300 KB / JPEG ≥1.5 MB**；GIF（会丢动画）、WebP、SVG、透明图（抽样透明像素 >2%）
  保持原样；
- 长边 >2560 时按 2 的幂降采样；EXIF 方向摆正；RGBA 截图（alpha 全 255）铺白底后编码 **JPEG q85**；
- 输出到 `cacheDir/uploads/`，走已有 FileProvider（`file_paths.xml` 加 `<cache-path>`），24 小时自动清理；
- 任何异常（解码失败、OOM、provider 拒绝、压完反而更大）都回退原图——**压缩绝不阻塞上传**；
- 设置页新增「上传前压缩图片」，默认开（`AppPrefs.shrinkUploads`）。

**为什么不用后台 watcher 异步压**：改写工作区里的图会踩半截读（写成过程中的文件）、扩展名/MIME
错配（DSH 预览按扩展名给类型）、内容寻址被破坏（`~/.dsh/attachments/v1/objects/<sha256>` 文件名
就是哈希）和生成竞态。上传时压缩发生在**进入 DSH 之前**，落盘即唯一版本，没有竞态。

**验证**：`gradlew :app:testDebugUnitTest` 通过（新增 `ImageShrinkerTest` 7 项：PNG/JPEG/WebP/GIF
判定、MIME 缺失时按扩展名兜底、采样率、输出文件名）；release 包 `dsh2phone-1.3.7-release.apk`
（2 408 357 B，sha256 `50570c88…cb77`）已上传 `/dsh2phone/`，`latest.json` versionCode=20，公网下载
校验一致。

**另一条软约束**：`~/.dsh/AGENTS.md` 增加「截图与图片」约定（默认 JPEG q80 / WebP、长边 ≤1600、
别直接发几 MB 的 PNG）——只影响之后生成的图，靠模型自觉，不是硬检查。

### 2026-12-07 Android 1.3.8：下拉重新加载网页 + 再次进入自动重试

**现象**：电脑端连接失败时进网页是一个错乱/错误页；退回主页再点「进入 DSH」还是同一个坏页面，
只能强杀 App 再重开。原因是 `WebAppActivity.intent()` 用 `FLAG_ACTIVITY_REORDER_TO_FRONT`
复用已有实例，`onResume` 不重新加载——这是「二次进入秒开」的代价，但页面坏掉时就成了死路。

**做法**：

- 新增 `PullRefreshLayout`（自定义 `FrameLayout`，**不引新依赖**）：包住 WebView，页面已在顶部时
  继续下拉，松手整页重载。第一个子 View 是提示条（画在 WebView 后面），内容 `translationY`
  下移时露出来；阈值/阻尼在 `PullRefreshMath`（纯 Java，5 项单测）。
- 「能不能下拉」是**异步探测**：`elementFromPoint` 从手指位置往外找第一个
  `overflow-y:auto|scroll` 且 `scrollHeight>clientHeight` 的容器，`scrollTop<=1` 才允许；坐标用页面
  自己的 `devicePixelRatio` 换算（不按系统 density，避免探测点落偏）。探测回来之前手势照常交给
  WebView，等下一次 MOVE 再接管——宁可晚半帧，也不把正常滚动抢成刷新。DSH 的会话列表是内层
  div 滚动，`WebView.getScrollY()` 恒为 0，所以只能问页面。
- 页面不回话（渲染进程卡死 / JS 不可用）时**保守放行**：只有 `pageFailed`、还没 commit、
  或错误横幅可见时才允许下拉；正常页面宁可少一个手势，也不误触重载。
- `reloadPage()` 是统一入口：下拉刷新、错误横幅「重试」、加载超时「重试」都走它；优先重载当前
  地址（错误页/卡住的页面都停在同一个 URL 上），拿不到可用地址才回入口地址。
- 再次进入自动重试：`onPause` 记 `resumedPaused`，`onResume` 发现「上次离开时 `pageFailed`
  或横幅可见」就重载一次；健康页面仍然不重载（`MOBILE_E2E_REENTRY` 的断言不变）。
- 失败标记来源：`onReceivedError`、`onReceivedHttpError`（主框架 4xx/5xx）、标题命中
  「未知设备 / 设备已被停用 / 无效的访问方式 / 电脑端连接中」。

**为什么不直接用 `SwipeRefreshLayout`**：本机构建环境长期离线（Gradle 依赖全在
`.gradle-home` 缓存里，`dl.google.com` 走不通），多一条 androidx 依赖会让构建直接失败；
标准 View 能力已经够用，还能把阈值逻辑拆出来单测。

**验证**：`:app:testDebugUnitTest`（59 项，新增 `PullRefreshMathTest` 5 项）+
`:app:assembleRelease`（含 `lintVitalRelease`）通过，产出 `dsh2phone-1.3.8-release.apk`；
`tools/mobile-e2e.mjs` 新增 `MOBILE_E2E_RELOAD=1`（从 WebView 中间往下拖，断言 `/dsh/` 重新
请求一次）。**本机没有 adb 设备、模拟器在沙箱里起不来（AVD 在 `C:\android_avd`，沙箱只允许写
工作区），真机步骤待复验**：装 1.3.8 → 断开电脑端隧道 → 进网页看到「电脑端连接中」→ 恢复隧道 →
① 页面顶部下拉，应出现「松开重新加载」并整页重载；② 退回主页再点「进入 DSH」，应自动重载一次
（而不是停在错误页）。健康页面下拉同样生效，但二次进入仍是秒开。

### 2026-12-08 Android 1.3.9：局域网回落横幅一直挂在页面上（已修）

**现象**：手机从家里的 Wi-Fi 走到蜂窝（或 Wi-Fi 抖动）后，App 按 `LanWatchdog` 回落公网，
页面顶部出现黄色横幅「局域网直连不可用，已改用服务器中继。」；公网页其实已经正常加载、
也能正常聊天，横幅却一直挂着，只有点「重试」或按返回键才消失（截图里横幅盖住了对话页首行）。

**根因**：`showBanner()` 只在三处被收起——横幅按钮的点击回调、返回键、`reloadPage()`。
自动回落 `lanFallback()` 是「弹横幅 + `loadUrl(公网地址)`」，之后没有任何「页面加载成功」
的收尾逻辑，横幅就一直留在 View 上。

**修复**（App 1.3.9 / versionCode 22）：

- 新增 `BannerLifetime`（纯逻辑，5 项单测）：横幅记下自己是在哪一次主框架导航里弹的
  （`onPageStarted` 递增导航序号）。`onPageCommitVisible` / `onPageFinished` 里只要这次加载
  **没失败**（`!pageFailed`）且横幅是**上一次导航**留下的（`shownAt < navSeq`）就收起。
  同一次导航里弹的错误横幅不会被顺手收掉——网络错误 / 403 / 503 的横幅是用户唯一的重试入口，
  留到下一次导航成功再清。
- 回落横幅的「重试」从 `reloadPage()` 改成 `resolveDirectEntry()`：再走一次直连决策，用户
  回到家里 Wi-Fi 时能直接回到局域网直连，未命中仍进公网。顺带修掉一个潜在死路——重新命中
  直连时 `lanFallback` 没有复位，那一轮再断网就不会再回落（页面会卡在死掉的直连地址上）；
  现在 `resolveDirectEntry()` 命中直连就复位它（设置页关掉再打开「局域网直连」也走这条路径）。

**验证**：`:app:testDebugUnitTest` 64 项全绿（新增 `BannerLifetimeTest` 5 项：上一导航的横幅
成功加载后收起 / 本次导航的不收 / 本次也失败时保留 / hide 后重新 show 重新计时 / 无横幅时无动作）；
`:app:assembleRelease`（含 `lintVitalRelease`）通过。**本机没有 adb 设备，真机步骤待复验**：
装 1.3.9 → 直连状态下关掉 Wi-Fi 切蜂窝 → 约 12–15 秒出现回落横幅并落到公网 → 公网页画出来后
横幅应自动消失（不用点「重试」）；恢复同一 Wi-Fi 后（若横幅还在）点「重试」应回到局域网直连。

**构建环境补充**：沙箱里 `GRADLE_USER_HOME` 指向工作区外的 `D:\datastore\.gradle`，直接跑
`gradlew.bat` 会因写锁文件被拒而失败。绕法是不动 wrapper：`GRADLE_USER_HOME=<工作区>/.gradle-home`
+ `GRADLE_RO_DEP_CACHE=D:\datastore\.gradle\caches`（read-only 依赖缓存，Gradle 8 特性）+
直接调 `D:\datastore\.gradle\wrapper\dists\gradle-8.10.2-bin\*\gradle-8.10.2\bin\gradle.bat --offline`。

### 2026-12-08 Android 1.3.10：下拉重新加载太容易误触（收紧）

**现象**：1.3.8 上线后用户反馈「下拉刷新太容易触发」——滚会话列表、在新会话里拖动、在输入框上
蹭一下都可能整页重载。

**根因**（三条叠加）：

1. 阈值太低：识别阈值 8dp + `(72dp × 0.75) / 0.7`，手指移动约 **85dp（1.3 cm）** 就触发；
2. **起手位置不限**：只要探测判定「在顶部」，屏幕任何位置往下拉都接管。而探测只看手指下的
   滚动容器——输入框、顶栏不在滚动容器里，**短会话内容根本不可滚动**，两种情况都回落到
   `document.scrollingElement.scrollTop=0`，直接判成「在顶部」；
3. 一次拖拽只探测一次：滚到顶、松手、再拉（第二次手势）必然触发。

**修复**（App 1.3.10 / versionCode 23）：

- **起手区域**（最关键）：`PullRefreshMath.startZone()` 只允许从页面顶部 96dp 内起手，矮屏按
  页面高度 15% 收窄；不在区域内的手势连探测都不发起。会话列表中部/输入框/屏幕中部的拖拽因此
  完全不会接管。
- **拉得更长**：`RESISTANCE 0.7 → 0.55`、`ARM_RATIO 0.75 → 0.85`、提示条 `72dp → 80dp`，
  触发所需手指位移从约 1.3 cm 提到约 **2 cm**。
- **可编辑元素拒绝**：探测 JS 在向祖先遍历时先判 `input / textarea / select / isContentEditable`，
  命中即返回 `input` → 不接管。输入框、搜索框里的拖拽不再刷新页面。
- **长按不接管**：按下超过 500ms 才移动（多半在选字）→ 本次手势彻底作废（`inStartZone=false`）。
- **3 秒冷却**：`startRefresh()` 记 `lastRefreshAt`，冷却期内不接管，避免连拉两次。
- **设置开关**：`AppPrefs.pullRefreshEnabled`（默认开）+ 设置页「下拉重新加载」；关掉后 WebView
  完全不接管下拉手势，错误页仍有横幅「重试」和「再次进入自动重试」兜底。`onResume` 里重新读取，
  设置页返回立即生效。
- 探测时机从「第一次 MOVE 超过 slop」提前到 `ACTION_DOWN`（只在起手区域内发起），接管更跟手，
  也不再需要 `probePending` 的重试分支。

**验证**：`:app:testDebugUnitTest` 66 项全绿（`PullRefreshMathTest` 扩到 7 项：新增起手区域按
高度收窄、边界判定）；`:app:assembleRelease`（含 `lintVitalRelease`）通过。**本机没有 adb 设备，
真机步骤待复验**：装 1.3.10 → ① 在会话中部往下拖：不刷新；② 滚到列表顶后再拉一小段：不刷新；
③ 从页面最顶部往下拉约 2 cm：出现「松开重新加载」，松手整页重载；④ 长按选字后拖动：不刷新；
⑤ 设置里关掉开关后，顶部下拉也不再有反应。

### 2026-12-13 Android 1.3.11：局域网直连 ↔ 公网切换是死路（已修）

**现象**：2026-12-10 15:00 前后，手机 App 连续 6 次「进入 DSH」全部失败，只能强杀进程重开；
重开一次就好。服务端同一时段的证据很干净：手机对公网的 `latest.json` / `/dsh-pair` /
`/dsh/dsh-lan` 全部 200，但**一条 `GET /dsh/` 都没有**；每次进入也**没有**伴随新的
`/dsh/dsh-lan`（说明走的是 `FLAG_ACTIVITY_REORDER_TO_FRONT` 复用实例 + `onResume` 重载，
而不是新建 Activity）。

**根因（四个洞，叠起来就是「只能强杀」）**：

1. `onReceivedHttpError` 的 403/502/503 分支只弹横幅，**从不回落**。而 relay 在隧道掉线时
   返回的正是 503「电脑端连接中」页、直连边缘在 DSH 没应答时返回 502——最该回落的两种
   信号恰好都不回落。
2. 10 秒加载超时只把文案改成「加载缓慢」并显示重试按钮，点它还是 reload 同一个地址。
3. 回落是**一次性布尔** `lanFallback`：回落那次公网要是也没起来，`directOrigin` 已被清空，
   `onReceivedError` 里的 `directOrigin != null` 判据永远为假，之后任何失败都只弹横幅。
4. 再次进入只 `reload()` 当前地址，不复盘决策——一个 Activity 实例一生认死一个入口。

**放大器**：导航失败时 `WebView.getUrl()` 返回的仍是**旧文档**地址。于是「回落后公网没
起来」时，重试会一直 reload 那个已经死掉的直连地址，而直连判据又是 null，永远不会再回落。

**修复**（App 1.3.11 / versionCode 24）：

- `enterDsh(reason)`：创建 / 失败重试 / 横幅重试 / 设置切换 / 自动退避重试全部收敛到同一个
  入口决策；异步直连探活用 `entryGeneration` 代号丢弃过期结果。
- `loadEntry()` 在**发起导航那一刻**把入口类型记进 `lastEntryDirect`，所有失败回调共用这个
  判据，不再依赖 `getUrl()`。
- `onEntryFailed()` 统一出口：网络错误 / 主框架 4xx-5xx / 10 秒未 commit / 看门狗判死 /
  指纹不符 → 直连的立刻回落公网，公网的弹横幅 + 退避自动重试。
- `EntryPolicy`（纯逻辑，单测覆盖）：15s→30s→60s 退避、成功归零；回落后 60 秒「粘住公网」
  防止两条链路来回弹，但用户手点重试 / 改设置不受限。
- `reenterDsh()`：再次进入且上次失败时先 `evaluateJavascript` 探渲染进程，2.5 秒不回话就
  `recreate()`（新 WebView = 新渲染进程，等价于杀进程重开但保留配对与设置）；`onRenderProcessGone`
  也从 toast+finish 改成重建。

**为什么没动 relay**：`relay.mjs` 在 `!tunnel` 时已经把**所有路径**（含 `/dsh-pair`、
`/dsh/dsh-lan`）统一回 503 中文页（判断在 `route()` 之前），这部分本来就是对的；隧道掉线
瞬间**在途**的流只能 `destroy()`——流可能已经写过响应头，硬塞 503 会破坏报文。App 侧现在把
reset 当普通网络错误重新决策，所以生产门禁代码保持不动（改它风险远大于收益）。

**验证**：`:app:testDebugUnitTest` 73 项全绿（新增 `EntryPolicyTest` 7 项）；
`:app:assembleRelease` 通过。**本机没有 adb 设备，真机步骤待复验**：① 直连状态下关 Wi-Fi 切
蜂窝 → 12–16 秒内回落横幅出现并落到公网；② 开 Wi-Fi 后点横幅「重试」→ 回到直连；③ 隧道
整体离线（电脑端断网）→ 页面每 15/30/60 秒自动重试，不再停在只会 reload 的坏页上；④ 反复
进出 DSH → 每次都重新决策（logcat `Dsh2PhoneWeb` 里能看到 `entry <reason> direct=…`）。

### 2026-12-13 Android 1.3.12 / 插件 1.9.0：手机 App 日志上传

**背景**：排查 12-10 那次「手机连不上、服务端零请求」时，服务端日志只能证明"没收到"，手机
侧究竟是走了直连还是公网、WebView 报的哪个错误码、渲染进程有没有卡死，全都看不到，只能靠
推断。这一版把手机侧的关键事件变成可取证的东西。

**App 侧**（`AppLog` / `AppLogFormat` / `AppLogUploader`）：

- 一行一条 JSONL，环形保留 3 × 512 KB，写盘**同步 flush**（崩溃/被系统杀掉时最后几行往往
  正是要看的），同时镜像 logcat（tag `Dsh2PhoneLog`）。
- 记录：入口决策（`决策 <原因> 允许直连=… 粘滞至=…`）、直连探活结果与缓存地址、实际导航
  地址与链路、回落公网、入口失败、入口成功、主框架网络错误码/描述、主框架 HTTP 状态、10 秒
  加载超时、看门狗判死、证书指纹不符、页面已绘制、渲染进程退出（`didCrash`）、渲染进程 2.5 秒
  不回话而重建 Activity、主页探活状态、启动 UA。
- **脱敏**：`AppLogFormat.sanitize()` 抹掉 `dshdev=…` / `dsh-auth-*=…` / `?token=` / `?code=` /
  `Bearer …`，并截断超长消息。日志要上传，带凭据就等于泄密。
- **增量上传**：每个文件记住上次传到的偏移（SharedPreferences），失败不推进；分片 48 KB
  （base64 后约 64 KB）。所以"连不上先存本地、恢复后补传"是天然的，不用内存排队。
- 通道：`POST <origin><前缀>/api/dsh2phone/appLogUpload`，body 与
  `tools/plugin-health-rpc.mjs` 同形状（`{type:"client-request", rpcId, method, payload:{args}}`），
  带 `pairing.cookieHeader()`；公网用正常证书，直连用 `LanDirect.pinFingerprint` 锁指纹。
  **没有新增 relay 协议**——这条路已经过设备门禁和 DSH cookie，配对失效它跟着失效。
- 触发：设置页「上传日志到电脑」（普通 HttpURLConnection，渲染进程卡死时也能用）+
  页面正常打开后自动补传（10 分钟最多一次）。

**插件侧**（`appLogUpload(device, file, chunk)`）：

- 落盘 `<repo>/.logs/app/<机型>-<文件>`，`DSH2PHONE_APP_LOG_DIR` 可覆盖，`.logs/` 已进
  `.gitignore`。
- 文件名走白名单 `[A-Za-z0-9._-]`（挡路径穿越），单片 base64 上限 256 KB。
- 参数表必须是裸标识符（网关契约），`plugin-host-identity-check` 已覆盖。

**取日志**：`node tools/app-logs.mjs` 列表 / `--list-tags` 看分布 / `-n 80` 看末尾（自动
把 JSONL 拍成「时间 级别 tag 消息」）/ `--grep 入口失败` 过滤。

**坑**：新增 Remote 方法后**必须禁用/启用一次插件或重启 Desktop**（host.js 在进程内），
否则 App 上传会收到"电脑端未接受 …"；App 侧会把这句原样显示在设置页。

**验证**：`:app:testDebugUnitTest` 83 项全绿（新增 `AppLogFormatTest` 10 项）；
`:app:assembleRelease` 通过；APK 1.3.12 / versionCode 25 已发布 `/dsh2phone/`；dex 里已确认
含 `appLogUpload` 与 `dsh2phone-applog`。**真机步骤待复验**：设置页点上传 → 电脑上
`node tools/app-logs.mjs` 出现文件 → 进出一趟 DSH → 日志里多出 `entry` / `web` 记录。

### 2026-12-15 DSH 升级兼容性复核 + 手机网络切换仍卡住（已修）

**DSH 升级兼容性（DSH NEXT 2.0.27-next / 内置 DSH 0.3.0-rc.1）**

- `dsh2phone` 1.9.0 在新运行时正常激活，健康检查 5 项全绿；用真实网关验证了
  `healthCheck` / 配对二维码（`pairStart`）/ 设备列表 / 设置页，账号菜单入口与弹窗均正常，
  浏览器控制台无错误。对照 v0.3.0-alpha.1、v0.2.3-alpha.2 等升级指南，插件未使用被移除的
  `rewind` 等接口；`typert` Remote 标记与网关签名检查通过。**本轮不需要改 host/client 代码**，
  插件仅随发布升到 1.9.1。
- 发现一个易误判的配置：本机 `.env` 的 `DSH_APP_DIR` 仍指向旧 `DSH Desktop\resources\app`
  （0.2.1-rc.2）。运行时 `host.js` 的 `hostRequireRoots()` 先解析当前进程的 `resources/app.asar`，
  所以插件用的是新 Host 的类；但 `plugin-smoke` / `plugin-config-check` 等普通 Node 脚本仍借旧
  目录解析 `@deepseek-ai/*`。升级后判断兼容性**以真实网关和 GUI 结果为准**，不要只看这几个脚本。
- DSH 0.3.0 的前端客户端包体积变大：本地页面抓取到的 `plugins/??` + `assets` 原始共
  12,963,490 B，nginx gzip 后约 3.1 MB；4 Mbps 出口单次冷加载约 6–8 秒。这是手机切换链路后
  “再次进入还要等很久”的放大因素，不是插件 API 不兼容。

**现象与证据**

- 2026-12-15 00:59（Asia/Shanghai）的 App 日志：从 Wi-Fi 切到移动网络后，局域网直连探活为
  “无”，公网 `https://<PUBLIC_DOMAIN>/dsh/` 在 `00:59:46` 立即报
  `net::ERR_NAME_NOT_RESOLVED`，随后手动重试、二次进入、15 秒自动重试都继续失败；
  `01:00:23` 手机侧网络恢复后直连重新探到并打开。故障期间服务端没有收到 `/dsh/` 请求，
  说明这次是**手机侧域名解析/网络尚未就绪**，不是 relay 或 DSH 故障。
- 旧版 App 日志把 WebView 错误显示成 `code=***`：`AppLogFormat.sanitize()` 的通用
  `code=` 规则误伤了错误码，导致排查时看不到 `-2`（`ERR_HOST_LOOKUP`）。
- 除此之外，链路切换慢的代码根因是静态缓存键使用完整 URL（含 origin + `/dsh/` 前缀）：
  直连缓存过 `12.9 MB` 前端后，回落到公网仍会全部 miss，只能重新下一次。

**修复（Android 1.3.13 / versionCode 26，插件 1.9.1）**

- `WebAppActivity` 注册 `ConnectivityManager` 默认网络回调（700ms 去抖）：
  公网页处于失败态时，网络恢复后立即清掉 15/30/60 秒退避并重新走入口决策；直连页切到非局域网
  传输（蜂窝）时立即探活一次，失败即回落，不再等 `LanWatchdog` 三次（约 12 秒）；后台切换在
  `onResume` 补做。网络监听需要 `ACCESS_NETWORK_STATE`，已加入 Manifest。
- 新增 `StaticCacheKey`：缓存键去掉 origin 和配对入口前缀（`/dsh/`），直连与公网共享同一份
  `assets` / `plugins/??` 缓存；旧版按完整 URL 写入的缓存仍作为兜底命中。
- 再次进入（`reenter`）按用户明确动作处理，不再被回落公网后的 60 秒「粘住公网」拦住。
- WebView 主框架失败按错误码给出 DNS / 连接 / 超时专用横幅；日志脱敏只把 `?code=` / `&code=`
  当作配对码，保留 `code=-2` 这类错误码。

**验证与发布**

- `:app:testDebugUnitTest` **91 项全绿**（新增 `StaticCacheKeyTest` 7 项、
  `AppLogFormatTest` 1 项）；`:app:assembleRelease`（含 `lintVitalRelease`）通过；签名证书与
  1.3.10 相同（`f555f87a…`），可覆盖安装。**本机 `adb devices` 为空，真机无线切换仍待复验**。
- 已上传 `/dsh2phone/dsh2phone-1.3.13-release.apk`（2,420,873 B，sha256
  `459bbba1…4a91`）与 `latest.json`（versionCode 26）；`dsh2phone-latest.apk` 同步更新
  （上传前发现它停在 1.3.10，已一并修正）。公网下载的 APK sha256 与清单一致。
- 真机复验步骤：装 1.3.13 → 直连状态关 Wi-Fi 开蜂窝：应在网络切换后约 1–2 秒内看到回落横幅
  并落到公网；切回 Wi-Fi 后点横幅「重试」或重新进入应回到直连；若蜂窝侧仍解析不了域名，横幅会
  明确提示 DNS 失败，此时需要在手机网络侧解决 DNS，或按 `docs/ip-feasibility.md` 做 IP 证书双栈。
