# 更新日志

本文件记录 **dsh2phone 插件**（`dsh2phone-dsh-plugin`）的版本变化。版本号同时写入
`dsh2phone-dsh-plugin/package.json` 与根 `package.json`。

**规则：每次推送前必须升级版本号**，由 `tools/version-check.mjs` 在 pre-push 阶段强制检查
（安装钩子：`npm run prepare`，或直接 `node tools/install-git-hooks.mjs`）。
升级用 `node tools/version.mjs bump <major|minor|patch>`，它会同时更新版本号并在此文件插入条目。

版本号语义（判断标准见 [AGENTS.md](AGENTS.md#版本管理强制)）：

- **major** — 已配对设备或部署需要人工干预：cookie 格式变了、relay 协议不兼容、配置键重命名/删除、patch 行或目录结构变更导致必须重装。
- **minor** — 新增向后兼容的能力：新标签/新 Remote 方法/新设置项/新的默认行为。
- **patch** — 修复、UI 打磨、依赖升级、文档与工具调整。

## [1.9.1] - 2026-12-15

### 变更

- fix(mobile)：**网络切换即时重试 + 直连/公网共享静态缓存**（Android 1.3.13 / versionCode 26）。
  - 起因：2026-12-15 00:59 的 App 日志显示，手机从 Wi-Fi 切到蜂窝后走公网，`https://<PUBLIC_DOMAIN>/dsh/`
    连续报 `net::ERR_NAME_NOT_RESOLVED`；当时局域网直连也探不到，App 只能每 15 秒退避重试，
    用户再次进入仍是同样的长加载。服务端该时段没有任何 `/dsh/` 请求，DNS 失败发生在手机侧。
  - 新增 `ConnectivityManager.registerDefaultNetworkCallback`（700ms 去抖）：默认网络恢复后若公网页
    处于失败态，立即取消 15/30/60 秒退避并重新决策；直连页切到非局域网传输（蜂窝）时立即探活，
    一次失败即回落公网，不再等看门狗三次；后台发生的切换在回到前台时补做。
  - 新增 `StaticCacheKey`：静态资源缓存键去掉 origin 与 `/dsh/` 入口前缀，直连与公网共用同一份
    `assets` / `plugins/??` 缓存（DSH 0.3.0 实测前端原始约 12.9 MB、gzip 约 3.1 MB），切换链路
    不必重新下载整包；升级后仍兼容 1.3.12 及以前按完整 URL 写入的旧缓存条目。
  - 再次进入（`reenter`）按用户明确动作处理，不再被回落公网后的 60 秒「粘住公网」挡住。
  - WebView 主框架失败按错误码使用 DNS / 连接 / 超时文案，不再一律「网络请求失败」。
  - 修正 `AppLogFormat.sanitize()` 把 `code=-2` 这种 WebView 错误码误当配对码脱敏成 `code=***`
    的问题；`?code=…` / `&code=…` 仍会脱敏。
  - 验证：`:app:testDebugUnitTest` **91 项全绿**（新增 `StaticCacheKeyTest` 7 项、
    `AppLogFormatTest` 1 项）；`:app:assembleRelease`（含 `lintVitalRelease`）通过；APK 签名证书
    与 1.3.10 一致（`f555f87a…`），可覆盖安装。真机无线切换仍待复验（本机 `adb devices` 为空）。
  - 发布：`dsh2phone-1.3.13-release.apk`（2 420 873 B，sha256 `459bbba1…4a91`）与 `latest.json`
    （versionCode 26）已上传 `/dsh2phone/`，`dsh2phone-latest.apk` 同步更新（此前它停在 1.3.10）；
    公网下载后 sha256 校验一致。

### 兼容性复核（DSH NEXT 2.0.27-next / DSH 0.3.0-rc.1）

- `dsh2phone` 1.9.0 在新运行时正常激活：健康检查 5 项全绿；经真实网关调用 `healthCheck` /
  配对二维码 / 设备列表 / 设置页均正常，账号菜单入口与弹窗无控制台错误。
- 对照 v0.3.0-alpha.1、v0.2.3-alpha.2 等升级指南，插件未使用被移除的 `rewind` 等接口；
  `typert` Remote 标记与网关签名检查通过。本轮不需要改 host/client 代码，仅随发布升到 1.9.1。
- 注意：`.env` 的 `DSH_APP_DIR` 仍指向旧 DSH Desktop 的 `resources/app`（供普通 Node 测试脚本
  解析 `@deepseek-ai/*`）；运行中的应用优先解析自身的 `resources/app.asar`，两者不影响。

## [1.9.0] - 2026-12-13

### 变更

- feat(mobile)：**手机 App 日志 + 上传到电脑**（Android 1.3.12 / versionCode 25）。起因是
  上一轮排查「手机连不上、服务端零请求」时，服务端日志只能证明「没收到」，手机侧到底走了哪条
  链路、WebView 报了什么错、渲染进程是不是卡死，全都看不到。
- App 端新增 `AppLog`：一行一条 JSONL，环形保留 3 × 512 KB，**同步 flush**（崩溃/被杀时最后
  几行往往正是要看的），同时镜像到 logcat。记录的事件：
  - 入口：`决策 <原因> 允许直连=… 粘滞至=…`、`直连探活结果=… / 缓存地址=…`、
    `导航 <原因> 直连=… → <地址>`、`直连不可用，回落公网`、`入口成功`；
  - 失败：主框架网络错误（错误码 + 描述）、主框架 HTTP 状态、10 秒加载超时、看门狗判死、
    直连证书指纹不匹配；
  - WebView：页面已绘制、渲染进程退出（`didCrash`）、渲染进程 2.5 秒不回话而重建 Activity；
  - 主页探活状态、每次启动的 UA（含机型与 App 版本）。
- 脱敏：`AppLogFormat.sanitize()` 在写盘前抹掉 `dshdev=…` / `dsh-auth-*=…` / `?token=` /
  `?code=` / `Bearer …`，并截断超长消息。日志要上传，绝不能带凭据。
- 新增 `AppLogUploader`：把本地日志**增量**传给电脑。每个文件记住上次传到的偏移，失败不推进
  ——所以「连不上时先存本地、恢复后自动补齐」是天然的，不需要在内存里排队；分片 48 KB（base64
  后约 64 KB）。上传走 DSH 的 `/api/dsh2phone/appLogUpload`（插件新 Remote 方法
  `appLogUpload`），公网中继与局域网直连都能用（直连按指纹锁证书，复用 `LanDirect.pinFingerprint`），
  不新增 relay 协议、不改生产门禁。
- 触发方式：App「设置」页新增**「上传日志到电脑」**（带本机日志大小与结果提示）；另外页面每次
  正常打开后自动补传一次（10 分钟内最多一次）。
- 电脑端落盘：`<repo>/.logs/app/<机型>-app.log`（可用 `DSH2PHONE_APP_LOG_DIR` 覆盖，已进
  `.gitignore`）。新增 `tools/app-logs.mjs`：列文件 / `--list-tags` 看 tag 分布 / `-n 80` 看
  末尾（自动把 JSONL 格式化成「时间 级别 tag 消息」）/ `--grep 关键字`。
- 注意：新增 Remote 方法后**要禁用/启用一次插件（或重启 Desktop）**手机才传得进来；App 侧
  上传是普通 `HttpURLConnection`，所以渲染进程卡死时也能手动传。
- 验证：`:app:testDebugUnitTest` **83 项全绿**（新增 `AppLogFormatTest` 10 项：JSONL 形状、
  时间戳格式、转义、cookie/查询串/Bearer 脱敏、超长截断、栈压成单行）；
  `plugin-host-identity-check` 通过（`appLogUpload` 参数表 `device, file, chunk` 合规）；
  `check-env` 与 `tools/app-logs.mjs` 正常。**真机步骤待复验**：进设置页点「上传日志到电脑」→
  电脑上 `node tools/app-logs.mjs` 应出现 `<-机型>-app.log`；之后随便进出一次 DSH，日志里应多出
  `entry` / `web` 两类记录。

## [1.8.1] - 2026-12-13

### 变更

- fix(mobile)：**局域网直连 ↔ 公网中继的切换改成「入口决策状态机」**（Android 1.3.11 /
  versionCode 24）。原来只有「主框架网络错误」这一条路会回落，而且**每个 Activity 只回落
  一次**，于是下面几种情况全都变成死路，只能强杀 App：
  1. 主框架 **403/502/503** 只弹横幅、从不回落（[WebAppActivity](mobile/android/app/src/main/java/tech/xiaoniu/dsh2phone/WebAppActivity.java)
     原来的 `onReceivedHttpError` 分支）；
  2. **10 秒没 commit** 只把文案改成「加载缓慢」并给一个重试按钮，重试还是同一个地址；
  3. 回落用的是**一次性布尔**：回落那次的公网页要是也没起来，`directOrigin` 已被清空，
     此后任何失败都只弹横幅，回不来也过不去；
  4. **再次进入只 `reload()` 当前地址**，不复盘决策（`FLAG_ACTIVITY_REORDER_TO_FRONT`
     复用实例），一个实例一生认死一个入口。
- 根因细节：**导航失败时 `WebView.getUrl()` 返回的仍是旧文档地址**，所以「现在停在哪条
  链路上」不能用它判断——回落后公网没起来时，`reload()` 会一直撞那个已经死掉的直连地址。
  现在入口类型在**发起导航那一刻**记进 `lastEntryDirect`，所有失败回调共享这一判据。
- 新结构：
  - `enterDsh(reason)`：创建 / 失败重试 / 横幅重试 / 设置切换 / 自动退避重试**全部收敛**到
    这一个入口决策；异步直连探活带 `entryGeneration` 代号，过期的结果直接丢弃。
  - `onEntryFailed()`：网络错误、主框架 4xx-5xx（含 relay 的 503「电脑端连接中」页和
    502「DSH 没应答」页）、10 秒未 commit、看门狗判死、证书指纹不符，统统汇到这一个出口。
    直连入口失败 → 立刻回落公网；公网也失败 → 可点横幅 + 退避自动重试。
  - `EntryPolicy`（新，纯逻辑）：失败后 15s→30s→60s 退避，成功后归零；回落到公网后
    **60 秒内自动决策只看公网**（避免「直连边缘连着但 DSH 自己没起来」时两条链路来回弹），
    用户手点「重试」/ 改设置不受这条限制（那多半是他刚走回家）。
  - `reenterDsh()`：再次进入且上次停在失败态时，先 `evaluateJavascript` 探一次渲染进程；
    2.5 秒不回话就 `recreate()`（新的 WebView = 新的渲染进程，等价于杀进程重开，但配对和
    设置都保留）。`onRenderProcessGone` 也从「toast + finish」改成重建。
- 为什么这次不改 relay：`relay.mjs` 在 `!tunnel` 时已经把 **所有路径**（含 `/dsh-pair`、
  `/dsh/dsh-lan`）统一回 503「电脑端连接中」页，而隧道掉线瞬间**在途**的流只能 reset/
  destroy（流可能已经写过响应头，塞 503 会破坏报文），App 侧现在把 reset 当普通网络错误
  处理并重新决策——所以生产门禁代码保持不动。
- 验证：`:app:testDebugUnitTest` **73 项全绿**（新增 `EntryPolicyTest` 7 项：首次退避、
  重复失败不缩短排程、15/30/60 翻倍封顶、成功归零、粘滞期内自动不回直连但手动可以）。
  **真机步骤待复验**：在家直连状态下关 Wi-Fi 切蜂窝 → 12–16 秒内出现回落横幅并落到公网；
  再打开 Wi-Fi 点横幅「重试」→ 应回到局域网直连；隧道整体离线时页面应每 15/30/60 秒
  自动重试而不是停在一个只会 reload 的坏页上。


## [1.8.0] - 2026-12-10

### 变更

- feat(plugin)：**健康检查改成常驻巡检，全绿也不停**。原来只在 Host 启动 5s 后跑一次、客户端
  页面加载时读一次，之后就一直用那份快照；隧道半夜掉线、开机晚起都只能靠手动刷新才看得到。
  现在两条线都常驻：
  1. **Host**：开机按 `5s/15s/30s/60s/2m/5m/10m` 退避（`HEALTH_BACKOFF_MS`），**全绿后每 30 分钟**
     再查一次（`HEALTH_IDLE_INTERVAL_MS`），发现异常自动退回快节奏；每轮都覆盖缓存。
  2. **客户端**：同节奏——全绿 30 分钟一次，异常从 15s 起指数退避、封顶 30 分钟（隧道开机晚起
     能快速自愈，真断了也不会每 15s 打一次 relay）；打开弹窗仍强制复核一次，并按最新结论重排节奏。
- 代价：稳态下每 30 分钟多一次自检（两个本机 TCP 探活 + 一次 relay 管理面连接，已配对设备不变）。
- 验证：`plugin-host-identity-check` / `plugin-config-check` / `plugin-smoke` / `plugin-health-refresh-check`
  全过；另用 Playwright 改写客户端 bundle 里的间隔常量（30min→2s、退避首档→1.2s）实测——
  注入一条假失败后先在退避档重试、转全绿后仍继续每 2s 巡检（RPC 次数 6s:3 → 13s:7），确认「不停」生效。

## [1.7.12] - 2026-12-09

### 变更

- fix(plugin)：**健康检查失败一次就永久挂 ⚠**。Desktop 和隧道是两条独立的开机启动链，本机实测
  `23:38:54` Desktop 起来、`23:39:34` 隧道才监听 43220，而插件只在 Host 启动 5s 后自检一次、
  客户端也只在页面加载时读一次快照 → 那一次 `ECONNREFUSED` 变成账号菜单的「配对手机 ⚠」和弹窗横幅，
  直到手动刷新页面才消失（日志里 `23:39:26/29` 两次 fail、`23:50` 之后全 ok，界面却还是 fail）。
  兜法分两层：
  1. **Host** 启动自检按 `5s / 15s / 30s / 60s` 退避重试直到全绿（`STARTUP_HEALTH_DELAYS_MS`），
     每次结果都覆盖缓存，隧道晚起也能自己转 ok；
  2. **客户端** 只要还有 warn/fail 就每 15s 重读一次报告（Host 缓存 1min，不会打爆 relay，
     上限约 10 分钟），并且**每次打开弹窗都复核一次**（已异常时强制全量，正常时读缓存）。
- fix(plugin)：`[dsh2phone] health` 日志同一结论只记一次（失败→恢复各一行），
  不再被重试/轮询刷屏；排查时看到最后一条是 `health fail` 才说明真的没恢复。
- docs：HANDOFF「踩过的坑」新增第 10 条，记录这次的时间线与两层兜底。
- 验证：`plugin-host-identity-check` / `plugin-config-check` / `plugin-smoke` / `check-env` 全过；
  另外用 Playwright 拦截首个 `healthCheck` 响应伪造「局域网直连通道 ECONNREFUSED」，
  确认菜单行出现 ⚠ 后——① 后台轮询在第 2 次 RPC 后自动清除；② 打开弹窗会立刻重新取报告并清掉横幅。

## [1.7.11] - 2026-12-08

### 变更

- Android 构建：Gradle wrapper 发行包改用腾讯云镜像

## [1.7.10] - 2026-12-08

### 变更

- fix(mobile)：**下拉重新加载太容易误触**，按下面五条收紧：
  1. **起手区域**：只有按在页面最顶部 96dp（矮屏按 15% 高度收窄）内才允许下拉；聊天列表中部
     的拖拽、滚到顶后的“顺手一拉”都不再接管。这是压误触最关键的一条；
  2. **拉得更长**：阻尼 0.7→0.55、触发阈值 0.75→0.85、提示条 72→80dp，触发所需手指位移从
     约 1.3 cm 提高到约 2 cm；
  3. **可编辑元素上不接管**：`input` / `textarea` / `select` / `contenteditable` 上起手直接放弃
     （输入框、搜索框里的拖拽不该刷新页面）；
  4. **长按不接管**：按下超过 500ms 才移动（多半在选字）→ 本次手势彻底作废；
  5. **3 秒冷却**：刚刷过一次不会再被连拉。
- feat(mobile)：设置页新增「下拉重新加载」开关（默认开）。关掉后 WebView 完全不接管下拉手势，
  错误页仍有横幅「重试」和再次进入自动重试兜底。
- fix(mobile)：探测改到 `ACTION_DOWN` 就发起（原来等第一次 MOVE），起手区域内的手势能更早拿到
  结论，接管更跟手；探测结果仍然只对本次手势有效。
- test(mobile)：`PullRefreshMathTest` 扩到 7 项（新增起手区域按高度收窄、边界判定）。
- Android 1.3.10（versionCode 23）：`:app:testDebugUnitTest` 与 `:app:assembleRelease`
  （含 `lintVitalRelease`）通过；本机没有 adb 设备，真机复验步骤见 `docs/HANDOFF.md`。

## [1.7.9] - 2026-12-08

### 变更

- fix(mobile)：局域网直连回落后，「局域网直连不可用，已改用服务器中继」横幅在公网页加载成功后
  **自动收起**。此前只有点「重试」或按返回键才会消失，横幅会一直挂在页面顶上挡住内容。现在
  横幅记住自己是在哪一次主框架导航里弹的（新增 `BannerLifetime`），之后任意一次成功加载
  （`onPageCommitVisible` / `onPageFinished`）就收掉上一次导航留下的旧横幅；同一次导航里弹的
  网络错误 / 离线中转 / 认证失效横幅不会被顺手收掉（那是用户唯一的重试入口）。
- fix(mobile)：回落横幅的「重试」改为再走一次直连决策（`resolveDirectEntry`）——用户可能已经
  回到家 Wi-Fi，不必强杀 App 才能回到局域网直连；未命中仍进公网。重新命中直连时会复位
  「每会话只回落一次」的闸门，否则新一轮再断网就不会再回落，页面会卡在死掉的直连地址上
  （设置页关掉再打开「局域网直连」也走这条路径）。
- test(mobile)：新增 `BannerLifetimeTest` 5 项（上一导航的横幅成功加载后收起 / 本次导航的不收 /
  本次也失败时保留 / hide 后重新 show 重新计时 / 没有横幅时无动作）；单测 64 项全绿。
- Android 1.3.9（versionCode 22）：`:app:testDebugUnitTest` 与 `:app:assembleRelease`（含
  `lintVitalRelease`）通过；本机没有 adb 设备，真机复验步骤见 `docs/HANDOFF.md`。

## [1.7.8] - 2026-12-07

### 变更

- feat(mobile)：下拉重新加载网页（页面在顶部再往下拖，松手整页重载）。原生实现、不依赖页面
  自己的 JS 是否还能跑，错误页/错乱页/渲染卡住都能自救；`PullRefreshLayout` 自带，
  **没有新增第三方依赖**（离线构建环境加不了 androidx 依赖）。
- fix(mobile)：再次点「进入 DSH」不再把坏页面原样提回前台——上次加载失败（网络错误 / 4xx /
  5xx / 认证页 / 离线中转页）或错误横幅还挂着时，自动重载一次；健康页面仍然秒开不重载。
- fix(mobile)：错误横幅的「重试」和加载超时的「重试」统一走 `reloadPage()`，会先收横幅、
  显示加载态；以前只在后台重新 loadUrl，横幅一直留在页面上。
- test(mobile)：`PullRefreshMathTest` 5 项（触摸阈值内不动、阻尼缩放、封顶、75% 才触发、
  刷新停留位置）；`mobile-e2e.mjs` 新增 `MOBILE_E2E_RELOAD=1` 下拉重载断言。
- Android 1.3.8（versionCode 21）release 包已发布到 `/dsh2phone/`：2 410 805 B，sha256
  `27a177ba…57a9`，`latest.json` versionCode=21；服务端自测两条 APK 链接均 200 且大小一致。
  真机验证步骤见 `docs/HANDOFF.md`（本机无 adb 设备，尚未复验）。

## [1.7.7] - 2026-12-04

### 变更

- feat(mobile)：上传前压缩图片（默认开，设置可关）。手机截图 2–4 MB 的 PNG 压成 JPEG
  （长边 ≤2560、q85），通常只剩 200–400 KB，上传和之后在 DSH 里打开都快一个数量级。
  只在选图后压一次、失败自动回退原图，不碰工作区文件，因此没有“agent 读到半截/类型错配”的竞态。
- test(mobile)：`ImageShrinkerTest` 7 项（PNG/JPEG/WebP/GIF 判定、MIME 缺失按扩展名、采样率、文件名）。
- Android 1.3.7（versionCode 20）release 包已发布到 `/dsh2phone/`，`latest.json` 同步。
- docs：HANDOFF 记录做法与“为什么不用后台 watcher”。

## [1.7.6] - 2026-12-04

### 变更

- fix(mobile)：直连页离开 Wi-Fi / 直连断网后卡在「重新连接中」不恢复。新增 `LanWatchdog`：
  直连页加载后每 4 秒探活一次（免认证 hello + 证书指纹），连续 3 次失败自动 `lanFallback()`
  切回公网；`onPause` 停表、`onResume` 重新开始。
- test(mobile)：`LanWatchdogTest` 4 项（连续失败到阈值才回落、成功清零、阈值夹到 1、reset）。
- Android 1.3.6（versionCode 19）release 包已发布到 `/dsh2phone/`，`latest.json` 同步。
- docs：HANDOFF 记录该故障的现象、根因、修复与真机验证步骤。

## [1.7.5] - 2026-12-04

### 变更

- fix(tunnel)：断线重连后重新通告局域网直连边缘（`announcedLan` 复位 + 通告定时器随连接重建），
  修复"隧道重连过一次，手机在家也一直被退回公网"的问题
- test：`lan-direct-check.mjs` 新增 3 项——重启 relay 触发隧道重连后，`/dsh-lan` 必须重新给出
  端口/指纹（负向验证过：去掉修复即失败）
- feat(tools)：`link-speed-check.mjs`——分别测"直连服务器"与"经隧道"的下载速度，判断瓶颈是
  服务器出口带宽还是 relay/tunnel 本身

## [1.7.4] - 2026-12-01

### 变更

- feat(tunnel)：局域网直连边缘也把 DSH 的英文 401 换成「配对已过期」中文页（只换导航，XHR/WS 原样）
- test: `lan-direct-check.mjs` 新增 6 项（导航 401→403 中文页 / 不出现英文 / XHR 401 仍是 401 且正文不变）

## [1.7.3] - 2026-12-01

### 变更

- test(relay)：补充 /pair?renew=1 的回归（24/24）
- test: `relay-rolling-check.mjs` 新增两项——`/pair?renew=1` 显示配对说明页、不带 renew 仍是入口页

## [1.7.2] - 2026-12-01

### 变更

- fix(relay)：旧隧道（hello 不带 idleDays）不再为 cookie.mint 白等 3 秒——检测到铸不出 cookie 就直接给「配对已过期」页
- fix(relay): `cookie.mint` 与 `idleDays` 是同一版加的，hello 不带 `idleDays` 即视为“铸不出 cookie”：续期与 401 现铸都跳过，手机不再为注定失败的铸造等 3 秒超时
- test: `relay-rolling-check.mjs` 增加到 22 项（旧隧道直接出页 / 不发起 mint / <1s）

## [1.7.1] - 2026-12-01

### 变更

- fix(relay)：DSH 拒绝手机 cookie 时不再显示那行英文 401，先尝试现铸续期（302），续不上就显示「配对已过期，请重新配对」中文页
- feat(relay): 导航请求窥视上游响应头，401 时经 `cookie.mint` 现铸一枚——**没到期但已被 DSH 拒绝**的旧 cookie（DSH 重装/换密钥）也能救回来
- fix(relay): XHR / WebSocket 的 401 保持原样透传，不把提示页塞给前端解析
- feat(relay): `/dsh-pair?renew=1` 在设备仍是 allow、只是 cookie 失效时显示配对说明页，而不是“配对成功”
- test: `relay-rolling-check.mjs` 新增 6 项 401 场景（401→302 续期 / 续期后放行 / XHR 透传 / 铸不出来→中文页 / Sec-Fetch-Mode 兜底），19/19 通过

## [1.7.0] - 2026-12-01

### 变更

- feat: 配对有效期改成**滚动窗口**——设备闲置超过 `DSH2PHONE_TTL_DAYS`（默认 30 天）才失效，期间用过一次就自动续期，不用重新扫码
- feat(relay): 导航请求带快过期（或缺失）的 DSH cookie 时，经控制面 `cookie.mint` 让 PC 现铸一枚，302 回原地址并同时续上设备 cookie；XHR / WebSocket 升级 / 探活请求不参与续期
- feat(relay): 设备 cookie 的 Max-Age 跟着窗口走（窗口 + 1 天），闲置过期返回 403「设备已闲置过期」
- feat(protocol): `hello` 增加可选 `idleDays`（旧 tunnel 不带时按 30 天，行为不变）；新增 `cookie.mint` → `cookie` 控制面帧
- fix(tunnel): 配对/续期铸造都用配置的 `ttlDays`（此前忽略该设置，恒为 30 天）
- feat(ui): 设置项改名「闲置失效（天）」并加说明；健康检查失败时带上网关原始原因
- test: 新增 `relay-rolling-check.mjs`（闲置过期 / 302 续期 / 续期后放行 / XHR 与 WS 不被打断）；`gate-repro.mjs` 改用端口探活，沙箱里也能跑

## [1.6.12] - 2026-11-30

### 变更

- test: 签名校验改成两道——正则规则 + 直接调用 DSH 网关自己的 `srcDescriptor()`（拿不到网关实现时跳过）

## [1.6.11] - 2026-11-30

### 变更

- fix: Remote 方法去掉默认值参数（`healthCheck` / `configSave`），修复新版 DSH 网关上 `gateway/signature-invalid` 导致健康检查与保存全挂
- feat(ui): 健康检查失败时把网关原始原因显示在横幅里，不再只有一句"宿主插件未就绪"
- test: `plugin-host-identity-check.mjs` 增加网关签名规则校验；新增 `plugin-health-rpc.mjs` 直接调网关看健康报告

## [1.6.10] - 2026-11-25

### 变更

- docs: QQ 机器人明确不可用作推送（官方已停主动推送）

## [1.6.9] - 2026-11-25

### 变更

- docs: 补充一加/OPPO 系统推送通道（HeyTap MCS / OPPO PUSH）调研

## [1.6.8] - 2026-11-25

### 变更

- docs: 新增对话回复推送可行性评估（触发点、通道对比、自建 ntfy 方案）

## [1.6.7] - 2026-11-24

### 变更

- Android 1.3.5 已上传生产 `/dsh2phone/`：`dsh2phone-1.3.5-release.apk`、`latest.json`（versionCode 18）、`dsh2phone-latest.apk` 均已替换，本机与远端 md5 一致（`e94ca145…`）。
- 公网验证：`/dsh2phone/latest.json` 返回 18；下载 APK 为 2 405 197 B，sha256 与 manifest 相符；`dsh2phone-latest.apk` 同步指向 1.3.5。已装 1.3.4 及更早版本的手机进入主页即会提示升级。
- 动效手感仍待真机复验：升级后按返回回主页，确认网页向右滑出、主页从左侧回位，再次进入方向相反。

## [1.6.6] - 2026-11-24

### 变更

- Android 1.3.5（versionCode 18）release APK 已打出：`mobile/dist/dsh2phone-1.3.5-release.apk`（2 405 197 B，sha256 `ddeb3e2f…`），签名与 1.3.4 同一张证书，可覆盖升级。
- `mobile/dist/latest.json` 更新到 1.3.5 / 18；`mobile/README.md` 的版本号与 manifest 示例同步。
- 构建验证：`:app:assembleRelease`（含 `lintVitalRelease`）通过；`aapt2 dump badging` 为 versionCode 18 / versionName 1.3.5，资源表含 `anim/slide_in_left`、`anim/slide_out_right`，dex 里有 `makeCustomAnimation` 调用。
- 动效手感仍未真机确认（本机 `adb devices` 为空）；本条目提交时 release 产物尚未上传，线上 `/dsh2phone/latest.json` 还是 1.3.4（当天随后完成上传，见 1.6.7）。

## [1.6.5] - 2026-11-24

### 变更

- Android 1.3.5（versionCode 18）：**修正进出 DSH 网页的动效方向**。返回主页原本用 `startActivity(MainActivity, FLAG_ACTIVITY_REORDER_TO_FRONT)`，系统把「把主页提到前台」按 open 转场播放，于是进入（右→左）和退出（同样右→左）方向一致，看着像滑了两遍。
- 现在返回主页改用 `ActivityOptions.makeCustomAnimation(slide_in_left, slide_out_right)`：网页向右整屏滑出、主页从左侧回位（只走 25% 做视差，避免和整屏滑出抢注意力）；新增 `res/anim/slide_in_left.xml`、`res/anim/slide_out_right.xml`（280ms，`decelerate_quint` / `accelerate_quad`）。
- 「不 finish、保留 WebView/页面状态以便下次直接复用」的设计保持不变，只替换这一次过渡的动画；进入方向仍用系统 open。
- 验证：`:app:assembleDebug` + `:app:testDebugUnitTest` 通过（AGP 8.7.3 / Gradle 8.10.2 / JDK 17）。动效手感需真机确认——本机 `adb devices` 为空，未跑 `tools/mobile-e2e.mjs`。

## [1.6.4] - 2026-11-23

### 变更

- Android 1.3.4（versionCode 17）：修复插件 bundle 没进缓存的问题。DSH 的 URL 形如 `/plugins/??pkg/client.js&rev=…`，第一个 `?` 会被 `Uri` 当作 query 分隔符，`getPath()` 只剩 `/plugins/`，导致 1.9 MB 的插件包每次冷启动都重新下载；改为用完整 URL 匹配 `/plugins/??`。
- 设置页「关于」新增**页面缓存大小/文件数**（`页面缓存：2.4 MB · 12 个文件`），复制诊断信息里也带上 `cache=`，便于确认命中情况。
- 实测依据：1.3.3 的 `index.js` 在三次冷启动中只请求了一次（资源缓存已生效），但三个插件 bundle 每次都下载；修复后两者都应命中。
- 验证：`assembleDebug` + `testDebugUnitTest`（43 用例）通过。

## [1.6.3] - 2026-11-23

### 变更

- Android 1.3.3（versionCode 16）：**App 侧静态资源磁盘缓存**。`shouldInterceptRequest` 只拦同 origin 的 `/assets/*`、`/plugins/??*`、图标等静态资源，按完整 URL（含 `rev`）存到 `filesDir/webcache`；DSH 升级 rev 变化自动 miss，30 天 TTL + 64 MB LRU 兜底，解除配对时清空，设置页新增「清除页面缓存」。
- 缓存未命中时由 App 同步抓取（带 cookie、支持 gzip/直连证书锁定），失败/非 200/非静态 MIME 一律回退给 WebView，保证不会因为缓存层白屏。
- 新增 `StaticCacheTest` 4 个用例：读写、超限淘汰、TTL 过期、清空。
- 验证：`:app:assembleDebug`、`:app:testDebugUnitTest` 通过（全部 43 个用例，含新增 4 个）；二次冷启动的实际收益需要真机验证。

## [1.6.2] - 2026-11-23

### 变更

- Android 1.3.2（versionCode 15）：进入 DSH 时显示品牌加载覆盖层（图标 + 「正在进入 DSH…」+ 进度），页面 commit 后淡出；超过 10 秒显示「网络似乎有点慢」和重试按钮，不再出现无反馈白屏。
- 从后台回到前台时 `resumeTimers()` + `invalidate()`，并探测一次 `document.body` 文本；发现空白 surface 时 15 秒内最多自动重载一次。
- 主框架 4xx/5xx/网络错误时隐藏加载层，交给原有的错误横幅/重试逻辑。
- 验证：`:app:assembleDebug` 通过；白屏分支（冷启动慢、后台回来空白）需要在真机上复验。

## [1.6.1] - 2026-11-23

### 变更

- Android 1.3.1：设置页禁用态开关配色，修复无配对时开关看起来仍可点

## [1.6.0] - 2026-11-23

### 变更

- Android 1.3.0（versionCode 13）：**视觉重构**——统一中性灰阶 + 品牌蓝的设计令牌，主页改为「品牌区 + 状态卡 + 主操作」的层级；设置页改为分组卡片 + 图标行 + 开关；配对页改为柔和光晕 + 状态文案；深色模式同步适配。
- 主页已配对时隐藏重复的扫描/步骤入口，重新配对收进卡片内；未配对时保留三步引导。
- 修复更新清单：线上 `dsh2phone/latest.json` 之前停在 1.2.0（versionCode 10），导致 1.2.0 客户端检查更新永远显示“已是最新版”；本次发布 1.3.0（versionCode 13）并同步 APK。
- 保留 1.2.2 的「局域网直连」开关：关闭后同网也强制走公网，便于测试。
- 验证：`:app:assembleDebug`、`:app:assembleRelease`（lintVital/R8）通过；模拟器（Pixel 9 Pro XL API 34）实机截图检查了首页浅色/深色、设置页浅色/深色与已配对/未配对两种状态。

## [1.5.3] - 2026-11-23

### 变更

- Android 1.2.2（versionCode 12）：设置页新增 **「局域网直连」开关**。默认开启；关闭后即使手机和电脑在同一局域网也强制走公网中继，便于验证公网链路或对比两条链路的性能。
- `WebAppActivity` 在 `onResume` 检测开关变化：关闭时立刻从直连切回公网，重新打开时重新做一次直连决策；不需要杀进程。`MainActivity` 的状态探测在开关关闭时也不再做直连探测。
- 验证：`:app:assembleDebug`、`:app:testDebugUnitTest` 通过；真机行为（同网关闭开关后走公网）待复验。

## [1.5.2] - 2026-11-22

### 变更

- **公网 gzip**：服务器 nginx 的 `gzip_types` 补上 JS/CSS/JSON（`gzip_proxied any`、`gzip_comp_level 5`、`gzip_min_length 1024`）；真机实测 `/dsh/` 首次冷启动传输 **2.48 MB**（原 10.2 MB，4.1x），公网冷启动从约 20s 降到约 8s。
- 新增 `tools/public-link-check.mjs`：只读测量服务器出口带宽、静态 JS 的压缩比与线上字节。
- 新增 `tools/public-traffic-check.mjs`：从 nginx 日志汇总一次冷启动实际下载了多少 MB，判断 gzip 与 WebView 缓存是否命中。
- 新增 `tools/mobile-coldstart.mjs`：本机模拟手机 CPU（`--cpu`）与蜂窝网络（`--rtt/--down`），测量 DSH 页面到可输入的耗时。
- 新增 `docs/native-android-evaluation.md`：冷启动实测、瓶颈拆分（局域网 CPU / 公网带宽）、三条路线（WebView 优化 / 原生快车道 / 全量 native）的成本与决策触发器。
- Android debug 包新增 `Dsh2PhonePerf` 日志（pageStarted / commitVisible / pageFinished / settled + transferKb / decodedKb / cached），仅 debug 生效。
- AGENTS.md 增加约定：**每次修改完成后必须提交并推送**。

## [1.5.1] - 2026-11-20

### 变更

- Android 1.2.1（versionCode 11）：**全端竖屏** —— `MainActivity` / `PairActivity` / `WebAppActivity` / `SettingsActivity` 与 zxing 扫码页统一 `screenOrientation="portrait"`，扫码改为 `setOrientationLocked(true)`；平板 / 分屏 / 自由窗口（宽度 ≥600dp）的方向由系统决定，Android 16 起系统会忽略这类限制，属系统行为。
- Android 1.2.1：**返回键先由页面处理** —— DSH 的 Web GUI 是单路由，前端不写 URL 历史（没有 `pushState`/`replaceState`，`canGoBack()` 恒为 false），所以按下返回键的顺序是：① 页面有浮层（`[role=dialog][aria-modal=true]` / `[role=alertdialog]` / `[role=menu]`）时按 DSH 自己的 Escape 契约关掉最上层；② 有真实网页历史则 `goBack()`；③ 否则回主页（WebView 实例保留，二次进入仍秒开）。同一浮层连按两次仍关不掉时交回 ②③，避免返回键被卡死；App 的错误横幅也先收掉。`MainActivity` 的主页返回改走 `OnBackPressedDispatcher`——targetSdk 35 的预测性返回默认开启，已废弃的 `onBackPressed()` 可能收不到返回键。
- 新增 `tools/mobile-back-check.mjs`：从 `WebAppActivity.java` 抽出返回键 JS，用极简 DOM 夹具验证 9 个分支（无浮层 / 关掉对话框 / 隐藏浮层不吞键 / 关不掉时第二次交回 / 冷却窗口 / 最上层优先）。
- 验证：`:app:assembleDebug`、`:app:assembleRelease`（含 lintVital）通过，合并清单里 5 个 Activity 全为 `portrait`；`:app:testDebugUnitTest` 通过；`node tools/mobile-back-check.mjs` 9/9 通过。真实 WebView 的 Escape 冒泡与竖屏行为需在真机/模拟器复验（步骤见 HANDOFF 的 Android 1.2.1 小节）。

## [1.5.0] - 2026-11-19

### 变更

- 新增启动健康检查（DSH 端口 / 隧道边缘 / 配置 / 会话密钥 / 中继五路自检），异常时在账号菜单与设置页提示
- 兼容策略改成“自检 + 降级壳”：peer 范围不再设上限（`>=0.2.1-rc.2`），DSH 升级后不会被 `incompatible-version` 整包拦下；`apply()` 先做 Host API 结构探测，激活失败时只注册一个仅含 `healthCheck` 的诊断壳并写 `[dsh2phone]` 日志，界面能看到原因而不是入口消失；Host 包树优先用运行中的 `app.asar`，再回落到 `.env` 的 `DSH_APP_DIR`；移除 DSH 0.2.2 已不存在的 `dsh-client-ui-slots` 客户端依赖

## [1.4.0] - 2026-11-03

### 变更

- 局域网直连：tunnel 新增局域网 HTTPS 直连边缘（自签证书 + 白名单门禁 + Host/Origin 重写，WS upgrade 穿透），relay 经控制面 `lan.announce` 转介、数据面 `/dsh-lan`（公网 URL `/dsh/dsh-lan`，设备门禁后）供已配对设备查询；Android 1.2.0（versionCode 10）检测同网电脑端时自动直连（证书指纹锁定，deny/panic 经白名单广播实时生效），失败自动回落公网。新配置 `DSH2PHONE_LAN_EDGE` / `DSH2PHONE_LAN_PORT`。
- 新工具 `tools/lan-direct-check.mjs`：本地 relay + 假 DSH + 真 tunnel 全链路验证直连边缘。
- `tools/mobile-e2e.mjs`：adb 调用全部改为异步（修复脚本阻塞事件循环导致假隧道被 relay 判 pong 超时的偶发失败）；新增 `MOBILE_E2E_LAN=1` 模式，用真 LAN 边缘验证 App 实际走直连。
- 验证：`lan-direct-check` 全链路通过；gradle 单测 39/39；`plugin-smoke` / `gate-repro` / `relay-dedupe-check` / `relay-pages-theme-check` / `plugin-config-check` 回归通过；模拟器 e2e 两种模式（公网 / 局域网直连）均 SMOKE PASS。

## [1.3.0] - 2026-10-29

### 新增

- Android 1.1.3：App 更名为 `MobiDSH`（中文 `移鲸`），启动图标改为大肥鱼 Q 版（YunYueSama，署名许可 1.0）。
- Android 1.1.7：修复模型选择菜单点击后瞬间关闭：菜单/按钮 click 不再触发收键盘，`hideKeyboard` 不再 `clearFocus`；focus guard 在触摸时立即停止。
- Android 1.1.6：状态栏改为 AndroidX EdgeToEdge 最佳实践（透明系统栏 + 根布局铺底 + 明确图标明暗），不再依赖 setStatusBarColor；增强页面背景取样（顶部元素/祖先），深色页面不再白底白字。
- Android 1.1.5：进入 App/从后台恢复时自动检查更新（15s 冷却，失败自动重试 2 次）；DSH 状态栏明确设置图标明暗，深色用 `#333`，避免状态栏和图标同时变白。
- Android 1.1.4：返回主页时保留 WebView Activity，再次进入只把已有实例提到前台，不重建、不重新请求 `/dsh/`；二次进入秒开。
- Android 1.1.x：WebView 移除原生 header，全屏沉浸式；状态栏/导航栏颜色读取 DSH 页面背景并自适应图标明暗。
- Android 1.1.x：自动升级。进入主页读取同源 `/dsh2phone/latest.json`，`versionCode` 更大时 App 内下载、校验 SHA-256/size，再交给系统安装器；设置页可手动检查更新。
- 服务端 `www/dsh2phone/latest.json` + APK 发布；下载页更新到 1.1.7。
- `www/dsh2phone/` 下载页重做为 MobiDSH / 移鲸 发布页（深色海洋视觉、版本/更新/能力/时间线/安装/SHA 复制），新增 `icon.webp`、`whale.webp` 页面素材。

### 修复

- 键盘：进入会话不再自动弹出软键盘（clearFocus + JS focus guard，用户触摸后解除）；IME 弹出时通过 WindowInsets 立即缩小 WebView，不等输入文字。
- WebView 返回键、SSL/外链/下载逻辑保持不变；下载仅对同 origin 带 cookie。
- 长按选择复制：WebView 显式 `setLongClickable(true)` / focusable，恢复文本选择 ActionMode（Copy / Share / Select all）。
- 初始页状态栏 padding：主页/配对/设置统一 `Bars.apply()`，按 systemBars/cutout/IME insets 调整根布局。
- DSH 页状态栏随页面变化：JS `MutationObserver` + 轮询把 `body` 背景通过 bridge 回传，页面加载/切主题后自动重刷；近黑色用 `#333` 规避 SystemUI 对比度保护。
- 发送后收键盘：页面任意短 click（输入框除外）或 Enter 调 bridge `hideKeyboard()`。

### 说明

- 1.0.0 包没有升级代码，需手动安装一次 1.1.7；1.1.0 起可自动升级到 1.1.7。
- 1.1.7 release APK SHA-256：`ad19abd08d65acbe7d7caa6b04c4cdd938d38d89c42fc661faee8b10d58e0103`。

## [1.2.0] - 2026-10-29

### 新增

- Android 客户端 `mobile/`（包名 `tech.xiaoniu.dsh2phone`，应用名「DSH 随身」）：App 内扫码、原生配对、Android Keystore 加密凭证、受控 WebView、设置页与诊断信息。
- `tools/mobile-e2e.mjs`：本地 relay + 假隧道 + adb 驱动 App 的端到端验证。
- `tools/deploy-relay.mjs`：relay 源码上传 + md5 校验 + 容器重建 + healthz。

### 修复

- relay：`pageRespond()`/`httpRespond()` 后立即 `socket.destroy()` 会截断 `Content-Length` 响应；数据面默认 `allowHalfOpen=false` 会在等待 PC 确认的客户端半关闭时提前关掉写端。已删除 destroy、改为 `net.createServer({ allowHalfOpen: true })`，并同步部署副本；生产 relay 已重建。
- Android：`PairingClient` 先解析 Set-Cookie 再读正文，正文截断时用 `/dsh/` 兜底；WebView 直接进入 `/dsh/`（不再绕 relay 入口页）；下载只对已配对 origin 携带 cookie。

### 验证

- `mobile/android`：31 个 JVM 单元测试通过；debug/release APK 构建通过；模拟器扫码、配对、WebView、设置页、进程重启恢复均验证。
- relay 回归：`gate-repro`、`relay-dedupe-check`、`relay-pages-theme-check`、`plugin-smoke` 通过；生产 `healthz=tunnel:online`，入口页/403 页完整。

## [1.1.1] - 2026-10-28

### 修复

- 版本检查器：工作区与基线一致时不再误报「只有 CHANGELOG.md 变化」，改为明确的「没有需要发版的改动」。

## [1.1.0] - 2026-10-28

### 新增

- 版本管理机制：`tools/version.mjs`（升级 + 生成日志条目）、`tools/version-check.mjs`（pre-push 强制校验）、`tools/install-git-hooks.mjs`（装钩子）。
- 插件「设置」页显示当前插件版本，便于排查"用户装的是哪一版"。
- `npm run version:check` / `npm run version:bump -- <type>` 脚本入口。

### 说明

- 1.0.0 期间「设置」标签（commit `71a8465`）在未升级版本号的情况下已发布——本机制就是为此加的。

## [1.0.0] - 2026-10-27

### 新增

- relay：设备白名单门禁、配对端点、控制面 WSS、TCP 多路复用（Docker 部署）。
- tunnel：本机出站隧道（run/pair/devices/allow/deny/remove/panic）、心跳看门狗、离线铸造 DSH cookie。
- 插件：账号菜单里的「配对手机」入口、配对二维码弹窗、设备管理（允许/停用/移除/全部吊销）。
- 插件「设置」标签：连接信息表单（写回 `.env`）、三段连通性测试、可复制的部署命令；配置缺失时自动跳转并高亮字段。
- 文档：README、交接文档、IP 应急方案、可行性评估（均已脱敏），截图脱敏脚本。
