# 出口 IP 选择（Android / MihomoExit）

MihomoExit 是在 [Clash Meta for Android](https://github.com/MetaCubeX/ClashMetaForAndroid)（CMFA v2.11.39，GPL-3.0）基础上 fork 的 Android 客户端，新增「出口 IP 功能」（与同源 Windows 版 MihomoExit 的算法一致）：当节点 `server` 是域名、且该域名被 alidns 权威 NS 轮询返回多个出口 IP 时，枚举出口 IP 池、并行探测每个出口 IP，并把选中的出口 IP 固定下来（写进运行时配置的 `hosts`）。此外包含多站点探测目标与自定义预设、Cloudflare 拦截判定、自动扫描/定时巡检/自动切换、应用内自动更新、release 变体与 CI 发布。

本仓库另外做了应用身份调整（显示名 `MihomoExit`、`applicationId = org.mihomoexit.android`）。算法移植为 Kotlin 纯函数（带 JVM 单测）+ Go 内核桥接层（`core/src/main/golang/native`，自研代码，不修改 mihomo 子模块）。

## 1. 架构与代码分布

### 1.1 进程模型

- UI（`app` 进程）通过 kaidl binder `IClashManager` 调用 `:background` 进程里的 `ClashManager`；内核 `libclash.so` 运行在 `:background` 进程。
- `ExitIpManager` 是 `:background` 进程级单例（`ExitIpRuntime` 提供 `SupervisorJob + Dispatchers.IO` 作用域），由 `ClashManager` 绑定或 `TunService`/`ClashService` 启动时创建并 `ensureScheduler`。巡检调度循环也在该进程。
- 所有 `exitIp*` IPC 的入参与返回都是 JSON 字符串；统一返回 `ExitIpResult{ok, error, snapshot, inspect, home, candidates, nodePicker}`，避免为复杂类型生成 Parcelable。
- 刷新节奏：`MainActivity` 的 ticker 每 1 s，每 3 s 调 `exitIpHome()`（当前出口 IP 走 10 s 缓存），弹层扫描中每秒调 `exitIpCandidates()`；`ExitIpActivity` ticker 500 ms，扫描/自动扫描/巡检中每秒刷新快照、Auto 模式每 3 s 刷新。

### 1.2 代码分布

`service/src/main/java/com/github/kr328/clash/service/exitip/`：

| 文件 | 职责 |
| --- | --- |
| `ExitIpModels.kt` | 全部 `@Serializable` 模型与请求/响应类型（snapshot/job/pin/target/preset/home/candidates/nodePicker 等）与 `exitIpJson` |
| `ExitIpPure.kt` | 纯函数：校验与规范化、内置目标与 Cloudflare 检测、`classifyExitIpResponse`、探测计划、pins v3 解析/保存、预设解析/保存、首页/节点对话框/候选推导 |
| `ExitIpDns.kt` | DNS 报文编解码（压缩指针、A/NS/CNAME、DoH JSON）、UDP 轮询收集、`discoverExitIpPool` |
| `ExitIpAndroidTransport.kt` | Android 传输：找非 VPN 底层网络、受保护 UDP、`SSLSocket` DoH、HTTP 响应解析 |
| `ExitIpProber.kt` | 经本地 HTTP 代理探测目标 URL 与 `api.ipify.org`、重定向、错误分类；`inspectUrl` 供快捷生成 |
| `ExitIpInspect.kt` | 快捷生成的响应分析（标题、关键词、CF 标记、`buildExitIpInspectResult`） |
| `ExitIpPins.kt` | `ExitIpPinsStore`（`files/clash/exit-ip-pins.json` v3 读写）、`ExitIpPresetsStore`（`exit-ip-presets.json`） |
| `ExitIpCoreLoader.kt` | `ExitIpLoadLock`（进程内重载互斥）、`configMeta`、带 pins/extras 的配置加载 |
| `ExitIpAuto.kt` | `isExitIpResultUsable`、`rankUsableExitIps`、`selectBestExitIp`、`decideExitIpPatrol`、`pickNodeForHost`、`groupExitIpNodesByHost`、摘要 |
| `ExitIpRuntime.kt` | 单例 manager + 作用域、`ensureScheduler` |
| `ExitIpManager.kt` | 扫描/自动扫描/取消、固定/取消固定、重载与回滚、生效状态、快照/首页/候选/节点对话框、模式/启用域名/目标设置、巡检调度、预设、快捷生成 |

Go 桥接与其它模块：

- `core/src/main/golang/native/config/exit_ip.go`：`ExitIpConfigMeta`、`LoadWithExtras`、`deepCopyValue`、`applyExitIpProbe`（克隆节点 + 注入 mixed listener）；`tunnel`/`proxy` 侧导出组状态与 `StartEphemeral/StopEphemeral`。
- `core/src/main/cpp/main.c`、`core/src/main/java/.../core/bridge/Bridge.kt`、`core/src/main/java/.../core/Clash.kt`：JNI 封装 `nativeConfigMeta`、`nativeLoadWithExtras`、`nativeQuerySelectorStates`、`nativeStartHttpEphemeral`、`nativeStopHttpEphemeral`。
- `service/.../ConfigurationModule.kt`：配置加载改走 `ExitIpCoreLoader.loadProfileWithPins`（共享锁 + pins 合并；无 pins 时等同原来的 `Clash.load`）。`TunService`/`ClashService`：`onCreate` 调 `ExitIpRuntime.ensureScheduler`。`TunModule`/`TunService`：记录活动 `VpnService` 供 `protect` 兜底。
- UI：`app/.../MainActivity.kt` + `design/.../MainDesign.kt`（首页快捷区与切换弹层）、`ExitIpActivity.kt` + `ExitIpDesign.kt`（Exit IP 页）、`ExitIpTargetsActivity.kt` + `ExitIpTargetsDesign.kt`（目标与预设子页）、`SettingsActivity/SettingsDesign.kt`（入口）、`UpdateActivity.kt` + `UpdateDesign.kt` 与 `app/.../update/*`（自动更新）。
- 构建/发布：`build.gradle.kts`（版本、`build.abis`、fork 签名、`UPDATE_MANIFEST_URL`）、`app/proguard-rules.pro`（R8 keep）、`.github/workflows/android-build.yml`（CI）。
- 资源：`design/src/main/res/layout/`（`design_main`、`design_exit_ip`、`design_exit_ip_targets`、`dialog_exit_ip_switch`、`item_exit_ip_{candidate,result,pin,setting_host}`、`design_update` 等）；`design/src/main/res/values{,-zh}/strings.xml` 的 `exit_ip_*`（101 条）与 `update_*`（38 条）。

### 1.3 IPC（`IClashManager` / `ClashManager`）

共 18 个 `exitIp*` 方法，入参/返回值均为 `String`（JSON）：

| 方法 | 请求类型 | 说明 |
| --- | --- | --- |
| `exitIpSnapshot()` | — | 完整快照 `ExitIpSnapshot`：job/autoJob、pins、nodes/groups/defaultNode、kernelLoaded、presets、auto、patrol、mode、enabledHosts、target |
| `exitIpHome()` | — | 首页快捷区视图 `ExitIpHomeView`（不抛异常；`allowNetwork=false` 时只用缓存 egress） |
| `exitIpScan(json)` | `ExitIpScanRequest{node,target?,timeoutSeconds?,workers?}` | 单节点扫描；`target` 缺省用全局 target；`mode=off` 时拒绝 |
| `exitIpCancelScan()` | — | 取消当前单节点扫描（最多等 3.5 s 让探测退出并恢复） |
| `exitIpScanAll(json)` | `ExitIpAutoScanRequest{target?,timeoutSeconds?,workers?}` | 扫描启用的域名并自动固定最低延迟可用 IP |
| `exitIpCancelAutoScan()` | — | 取消自动扫描（不应用本轮任何新 pin） |
| `exitIpPin(json)` | `ExitIpPinRequest{host,ip,target?,delayMs?}` | 手动固定（会自动启用该域名；重载内核） |
| `exitIpUnpin(json)` | `ExitIpUnpinRequest{host?,all?}` | 取消固定（`all=true` 清空） |
| `exitIpSetMode(json)` | `ExitIpSetModeRequest{mode?,intervalMinutes?}` | 设置模式（`auto`/`manual`/`off`）与/或巡检间隔 |
| `exitIpSetEnabledHosts(json)` | `ExitIpSetEnabledHostsRequest{hosts}` | 替换启用域名列表 |
| `exitIpSetTarget(json)` | `ExitIpSetTargetRequest{target?}` | 设置/清空全局探测目标 |
| `exitIpSetAuto(json)` | `ExitIpSetAutoRequest{enabled?,intervalMinutes?}` | 兼容旧接口：`enabled=true→auto`，`false→manual` |
| `exitIpPatrolNow()` | — | 立即巡检一轮（仅 Auto 模式） |
| `exitIpInspectTarget(json)` | `ExitIpInspectRequest{url,timeoutSeconds?}` | 快捷生成：抓一次 URL 并识别（结果在 `inspect`） |
| `exitIpSavePreset(json)` | `ExitIpPresetInput` | 新建/更新自定义预设（返回 `snapshot`） |
| `exitIpDeletePreset(json)` | `ExitIpPresetDeleteRequest{id}` | 删除预设 |
| `exitIpNodePicker()` | — | 首页节点对话框：`ExitIpNodePickerView{group,current,nodes}` |
| `exitIpCandidates(json)` | `ExitIpCandidatesRequest{rescan}` | 首页切换弹层：`ExitIpCandidatesView`（复用/启动当前节点域名的扫描 job） |

`ExitIpSnapshot` 字段：`job`、`autoJob`、`pins: List<ExitIpPinView>`、`nodes: List<ExitIpNodeView>`、`groups: List<ExitIpGroupView>`、`defaultNode`、`kernelLoaded`、`presets`、`auto: ExitIpAutoView`、`patrol: ExitIpPatrolView`、`mode`、`enabledHosts`、`target`。

## 2. 出口池发现（`ExitIpDns.kt` + `ExitIpAndroidTransport.kt`）

1. DoH `https://dns.alidns.com/resolve?name=vip7.alidns.com&type=A` / `vip8` 拿到权威 NS 的 IP；
2. 直接向这些 NS 的 53 端口发 UDP DNS A 查询：最多 80 次 / 总超时 10 s / 单次 500 ms，单个 NS 连续失败 3 次后跳过；结果 ≥2 且连续 30 次无新增时提前结束；
3. 结果不足 2 个时用 DoH 递归查询补充（最多 3 次）。

Android 上的特殊处理：VPN 开启时本应用自己的 TCP/UDP 会被路由进自己的 TUN（域名解析拿 fake-ip），因此 `ExitIpAndroidTransport` 用 `ConnectivityManager` 找**非 VPN 底层网络**（Wi-Fi/蜂窝/以太网），经 `Network.getAllByName` 解析 DoH 主机名、`Network.bindSocket` 绑定 socket；拿不到时退回 `TunService` 的 `VpnService.protect`。DoH 用 `SSLSocket` 手工发 HTTP/1.1 GET（`Content-Length` 与 chunked，带 SNI 与主机名校验，响应体上限 512 KB）。

## 3. 并行探测与判定

### 3.1 临时注入（`LoadWithExtras` + `ExitIpProbeSpec`）

内核是进程内 `libclash.so`，没有独立内核进程或 HTTP 控制器，因此探测采用「临时注入克隆节点与本地监听端口 → 探测 → 恢复」：

- `ExitIpConfigMeta(profileDir)`（Go）返回生效 RawConfig 的 `hosts`、节点摘要（name/type/server）与策略组摘要（name/type/members），不含凭据；
- `LoadWithExtras(profileDir, extrasJson)` 在 `UnmarshalAndPatch` 之后、`ParseRawConfig` + `hub.ApplyConfig` 之前应用 `ExitIpExtras`：`hosts`（Kotlin 合并好的 hosts 表）、`mergeHosts`（`configMeta` 失败时的兜底合并）、`probe: ExitIpProbeSpec{node, clones, listeners}`——按节点名深拷贝（`deepCopyValue`）原节点，只改 `name`（`__exit_ip_<i>`）与 `server`（候选 IP），并为每个候选添加一个 `mixed` 监听（`127.0.0.1:<空闲端口>`、`proxy: 克隆名`；mihomo 通过 `BaseOption.SpecialProxy` 把该端口固定路由到克隆节点）。
- 每次加载/探测/固定重载都经 `ExitIpLoadLock.mutex` 串行化；等待所有探测端口就绪（上限 10 s）后开始探测。扫描结束（含取消/异常）在 `finally`（`NonCancellable`）中恢复带 pins 的原配置并恢复 Selector。

### 3.2 探测（`ExitIpProber.kt`）

- 对每个候选 IP，用 `HttpURLConnection` 走 `Proxy(HTTP, 127.0.0.1:<port>)` 请求探测目标（http 直接 GET，https 发 CONNECT）+ `https://api.ipify.org?format=json` 校验出口 IP（`parseIpifyIp`）。
- 手工跟随最多 3 次重定向（`followRedirects=false` 时不跟随，3xx 按状态码判定）；正文读取上限 32 KB；超时取 `timeoutSeconds`（3–30 s，默认 8），并发 1–16（默认 8）。
- 超时/连接异常经 `classifyExitIpError` 归为 `Timeout` / `Failed`。

### 3.3 探测目标与判定规则

- 内置目标（`ExitIpPure.kt`）：
  - `E-Hentai`：URL `https://e-hentai.org/`，带封禁/限流关键词与正常关键词 `e-hentai`；
  - `hanime1.me`：URL `https://hanime1.me/`，正常关键词 `hanime1`，无限流关键词；
  - `Generic`：默认 URL `https://api.ipify.org?format=json`，只看可接受状态码 + Cloudflare 拦截，正常关键词可留空。
- `ExitIpProbeTarget` 字段：`id/name/url/bannedKeywords/okKeywords/blockedKeywords/okStatuses/followRedirects/cfChallengeDetection`；`normalizeExitIpTarget(ExitIpTargetInput?)` 按 id/URL 识别内置预设，显式覆盖字段转 custom、custom 缺省关键词回落 E-Hentai 默认；`parseExitIpProbeTarget` 用于持久化往返。
- **Cloudflare 挑战检测**（`detectExitIpCloudflareChallenge`，默认开启、可按目标关闭）：响应头 `cf-mitigated` 含 `challenge`、HTTP 503 且 `server: cloudflare`、正文含 `just a moment` / `attention required` / `checking your browser` / `verify you are human` / `cf-chl` / `challenge-platform` / `__cf_chl`；**不**单独用 `cf-ray` 或 `server: cloudflare` 判定（只作错误标签）。
- 判定顺序：**banned（限流/封禁，含封禁关键词，即使 HTTP 200）→ blocked（403/429、CF 挑战、自定义拦截关键词）→ ok（状态码可接受且满足正常关键词；关键词为空时只看状态码）→ failed**；超时/连接异常为 `timeout` / `failed`（`classifyExitIpResponse` / `classifyExitIpError`）。

### 3.4 快捷生成（`inspect`）

输入 URL → `ExitIpProber.inspectUrl` 抓一次响应（内核已加载且可用时走当前内核的本地 HTTP 监听，否则直连；最多 3 次重定向，正文上限 64 KB，不执行 JS）；`buildExitIpInspectResult` 识别状态码、标题（HTML 实体解码）、CF 标记与候选关键词（JSON/纯文本不猜关键词；拦截页跳过标题关键词并预填拦截标记），返回 `ExitIpTargetInspectResult` 供 UI 预填到可编辑表单。

### 3.5 扫描任务与取消

- `exitIpScan` → `beginScan`：校验无扫描/巡检在跑、节点存在、节点 `server` 是域名、`mode != off`；目标 = 请求显式 target，否则全局 target（`globalExitIpTarget(store)`，默认 Generic）；创建 `ExitIpJob(state="running")`，发现出口池（`discoverExitIpPool`）后写 `pool`/`total`，`probeHostIps` 逐 IP 写 `results`/`done`，全部完成写 `state="done"`；错误写 `state="error"`。
- `cancelScan`：对运行中的 job 置 `cancelRequested` 并等待最多 3.5 s；被取消的 job 记为 `state="done", cancelled=true`（保留已完成的 `pool`/`results`）。
- `runScan` 的 `finally` 恢复带 pins 的原配置并恢复 Selector、清空 egress 缓存；`exitIpScan`/`exitIpScanAll` 的 `envelope(allowNetwork=false)` 使其不做额外的 egress 网络请求。
- 错误文案（短）：`正在扫描或巡检`、`没有可用配置`、`读取配置失败`、`找不到节点：<name>`、`该节点无出口池`、`无出口 IP`、`先启用域名`、`出口 IP 已关闭`、`自动未开启`、`正在巡检`、`正在扫描`、`URL 无效`、`重载失败`、`探测端口未就绪`、`没有域名节点`、`未选择节点`。

## 4. 固定与生效状态

### 4.1 固定与 hosts 合并

- 固定记录保存在 `filesDir/clash/exit-ip-pins.json`（内核 home 目录，v3 格式见 §5）；写入用临时文件 + rename。
- 每次加载配置都走 `ExitIpCoreLoader.loadProfileWithPins`：读 `configMeta` 取现有 `hosts`，`mergeExitIpHosts(existing, pins)` 合并（保留配置里其它条目；同名条目按规范化 host 覆盖为 pin；忽略非法 host/IP；不修改入参），再用 `LoadWithExtras` 写入内存 RawConfig。因此订阅更新、覆写变更、内核重启、扫描恢复后固定都会自动重建。
- 实际应用的是「生效固定」`effectiveExitIpPins(store)`：`mode=off` → 空；否则 `enabledHosts ∩ pins`。未启用域名的 pin 保留在文件里但不应用、不巡检、不覆盖、不删除。

### 4.2 重载、Selector 快照与回滚

- 固定/取消固定/设置变化后立即重载内核：`reloadStoreLocked` 在持锁下执行——重载前用 `queryGroupStates()` 快照各可选组当前 `now`（与 `SelectionDao` 记录），重载后对发生变化的可选组调用 `patchSelector(组, 旧选中项)` 恢复；重载失败回滚 `pins/items`（保留期间被用户改过的 v3 设置）并用回滚后的 store 再重载一次；回滚分支同样恢复 Selector。
- 无活动 profile 时取消固定会 `Clash.reset()` 清掉内核内存里残留的旧 hosts。
- 扫描期间与 `ConfigurationModule` 的配置加载共用 `ExitIpLoadLock.mutex`：扫描进行中发生的配置重载会排队等待；扫描/巡检进行中 `pin`/`unpin` 被拒绝并提示。

### 4.3 生效状态

- `findPinUsers(nodes, groups)`：从每个组的 `now` 出发沿子组解析到真实节点，节点 `server` 的域名等于 pin 域名则该组算使用中；
- 只有存在使用中的组（且内核已加载）才校验：用内核本地 HTTP 监听（复用 `TunModule` 的系统代理监听或 `startHttpEphemeral`，用到端口真实绑定地址）请求 `https://api.ipify.org?format=json`，与固定 IP 比对（`evaluatePinActive`：一致 `true`、不一致 `false`、空/失败 `null`）。结果缓存 10 s（`EGRESS_CACHE_TTL_MS`），扫描持锁期间不阻塞，返回缓存值。
- `kernelLoaded = isExitIpKernelLoaded(profileGroupNames, runtimeGroupNames)`：要求 profile 里定义的组至少有一个出现在运行内核（空配置默认内核也自带 `GLOBAL` 组，不能只看「有没有组」）。
- 展示状态：
  - `exitIpPinDisplay(active, kernelLoaded)` → `Active` / `Inactive` / `Unverified`（内核已加载但无策略组解析到该域名）/ `UnverifiedKernelStopped`（内核未运行，冷启动）；
  - 首页 `deriveExitIpHomeState(kernelLoaded, pinIp, pinApplied, pinStatus, egressIp)` → `active` / `inactive` / `unverified` / `kernel-stopped` / `no-usable` / `unpinned`；`deriveExitIpHomeItemState(kernelLoaded, ip, status, active)` 同理（内核未加载时 pin 一律显示未校验，不按空 egress 误判未生效）。

### 4.4 固定项元数据（`items`）

每个域名对应 `ExitIpPinMeta{source:"manual"|"auto", target, node, delayMs, timeoutSeconds, pinnedAt, lastCheckAt, lastCheckState, lastCheckDetail, lastSwitchAt, lastSwitchFrom, lastSwitchReason, lastError, status:"ok"|"no-usable"|"error"|"", candidates}`。

- 手动 `pin`：拒绝 `mode=off`；`host/ip` 规范化后写入 `pins` 与 `items`（`source="manual"`、`target`/`delayMs` 捕获、`lastCheckDetail="manual pin"`、`pinnedAt`/`lastSwitch*` 更新）；同时把该域名加入 `enabledHosts`；无变化时直接返回。
- `unpin`：`all=true` 清空 pins/items；单个取消同时移除该域名的 item；不改 `enabledHosts`。
- 自动固定/巡检切换写回 `items` 的检查/切换字段与 `candidates`（最多 64 条）。

## 5. 数据文件与迁移

### 5.1 `exit-ip-pins.json`（v3）

```json
{
  "version": 3,
  "mode": "auto | manual | off",
  "enabledHosts": ["<节点域名>"],
  "target": { "id": "...", "name": "...", "url": "...", "...": "..." },
  "auto": { "enabled": false, "intervalMinutes": 5, "lastRunAt": 0, "lastResult": "" },
  "pins": { "<节点域名>": "<出口 IP>" },
  "items": { "<节点域名>": { "source": "manual", "target": null, "node": "", "delayMs": null,
    "timeoutSeconds": null, "pinnedAt": 0, "lastCheckAt": 0, "lastCheckState": "",
    "lastCheckDetail": "", "lastSwitchAt": 0, "lastSwitchFrom": "", "lastSwitchReason": "",
    "lastError": "", "status": "", "candidates": [] } }
}
```

- `auto.enabled` 始终写出并等于 `mode == "auto"`；`target` 缺省（null）= 内置 Generic；`enabledHosts` 上限 512、按域名规范化去重；`mode` 默认 `manual`。
- **迁移（`parseExitIpPinStore`）**：
  - v1 `{ "pins": {...} }` 或 v2（有 `auto`/`items` 无 `mode`）：无 `mode` 时 `auto.enabled == true` → `auto`，否则 `manual`；无 `enabledHosts` 字段时把已有 pin 的域名作为启用列表；`enabledHosts` 存在但损坏（非数组）→ 回退为已有 pin 的域名；显式的 `enabledHosts: []` 合法（全部不启用）。
  - `mode` 非法值回退到 `auto.enabled` / `manual`；字段非法/损坏逐项清洗或回退默认值；保存时始终写 `version = 3`（`ExitIpPinFile`）。
  - 旧 helper `loadExitIpPinsFromJson` / `saveExitIpPinsToJson` 保留（读/写 pins 映射）。
- `ExitIpPinsStore.load()` 返回 pins 映射；`loadEffective()` 返回生效固定（供重载用）；`loadStore()` / `saveStore()` 读写完整 v3。

### 5.2 `exit-ip-presets.json`（v1）

`{ "version": 1, "presets": [ { id, name, url, bannedKeywords, okKeywords, blockedKeywords, okStatuses, followRedirects, cfChallengeDetection, createdAt, updatedAt } ] }`

- 最多 50 条；`parseExitIpPresets` 跳过非法/重复/超长条目，裸数组或损坏内容兜底为空；`normalizeExitIpPresetInput` 要求名称非空、URL 为 http(s)、关键词清洗；`upsertExitIpPresetList` 新建/更新（保留 `createdAt`，更新 `updatedAt`）；`deleteExitIpPresetFromList` 按 id 删除。

## 6. 自动模式、自动扫描与巡检

### 6.1 设置

- **模式**：`manual`（默认；手动扫描/固定，不巡检）、`auto`（自动扫描 + 定时巡检/切换）、`off`（不应用固定 hosts、不巡检、拒绝扫描/固定、首页卡片只显示关闭行）。
- **启用域名**（`enabledHosts`）：当前配置里 `server` 为域名的节点按域名去重；只有启用的域名参与自动扫描、自动固定、巡检与首页列表。手动 `pin` 会自动启用该域名。
- **全局目标**（`target`）：`E-Hentai` / `hanime1.me` / `Generic` / 自定义预设；缺省为 Generic。单节点扫描/自动扫描/巡检的 target 优先级都是「请求显式 target → 全局 target → Generic」。
- 写入入口统一为 `applyExitIpSettings(mode, intervalMinutes, enabledHosts, target)`：写文件；当「生效固定集合」变化（切到/切出 off、启用/禁用带 pin 的域名等）时立即重载内核（热更新 hosts，失败回滚）；mode 或间隔变化时重排调度器（巡检进行中不取消协程，由循环在轮次结束后重排）；日志 `exit-ip: settings updated: mode=… interval=… enabled=… target=…`。

### 6.2 自动扫描并自动固定（`scanAll` / `runAutoScan`）

- 只处理启用的域名（`groupExitIpNodesByHost` 按域名去重）；没有启用域名时报 `先启用域名`；`mode=off` 拒绝。
- 逐域名：枚举出口池 → 用该域名对应节点克隆候选 IP 并行探测（并发取 `workers`，超时取 `timeoutSeconds`）→ 选延迟最低且可用（`ok` 且出口校验一致，`selectBestExitIp`）→ 写 pin + item（`source="auto"`、`target` 快照、`node`、`delayMs`、`timeoutSeconds`、`pinnedAt`、`lastCheck*`、`candidates`、`status`）。手动固定的域名跳过（`skipped`，不覆盖）。
- 失败/空池逐域名记录原因，不创建固定；全部域名完成后只重载内核一次（失败回滚整份 store，保留并发改过的 v3 设置）；取消时不应用本轮任何新 pin（`auto scan cancelled`）。状态在 `ExitIpAutoJob`（`domains` 每域名的 state/pool/results/best/pinned 等）。
- 日志：`auto scan <host>: pinned <ip> (<delay> ms) from <n> candidate(s)`、`auto scan <host>: manual pin <ip> kept; skipped`、`auto scan done: done/total domains, n auto-pinned[, hosts hot-reloaded]`。

### 6.3 定时巡检与自动切换（`runPatrolRound` / `decideExitIpPatrol`）

- 每轮只检查 `source=auto` 且域名启用的固定项（手动跳过）；用该项保存的 `target`/`timeoutSeconds`/`node` 探测当前固定 IP：
  - 可用 → keep（更新 `lastCheck*`）；
  - 不可用 → 复测一次确认；仍不可用 → 依次探测 `candidates` 缓存（排除当前 IP，选最低延迟可用）→ 仍无 → 重新枚举该域名出口池并探测 → 仍无 → 标 `status="no-usable"`、写原因、保留原 pin 下轮再试；找到替换 → 更新 pin 与 `lastSwitchAt/lastSwitchFrom/lastSwitchReason`，保存后重载内核（Selector 快照恢复、失败回滚）。
- 决策纯函数 `decideExitIpPatrol`（`Keep` / `Confirm` / `Switch` / `Rescan` / `NoUsable`）与 Windows 版一致。
- 汇总：`patrol (manual|timer) completed: checked N auto pin(s): keep K, switched S, no usable U, errors E`；`patrol (manual|timer)` 可通过 `patrolNow`（要求 `mode=auto`）或定时轮次触发。

### 6.4 调度与生命周期

- `schedulerLoop` 在 `:background` 进程的 `ExitIpManager` 作用域里运行（`ExitIpRuntime.ensureScheduler` 幂等启动），状态（`mode`/`intervalMinutes`/`auto.*`）持久化在 `exit-ip-pins.json`：
  - 只在该进程存活时运行：VPN/代理服务运行时由前台服务保活；进程被系统回收/强行停止后停止；下次打开应用或启动 VPN 时从持久化设置恢复并排下一轮（`next = now + interval`，不补跑；没有 WorkManager/AlarmManager）。
  - `mode != auto` 时每 15 s 空转检查（`SCHEDULER_IDLE_POLL_MS`）；到点后若 `patrolRunning || isScanBusy()` → 记日志（状态变化才打一条）并 15 s 后重试；`StatusProvider.serviceRunning == false`（VPN/代理未运行）→ 跳过本轮，下一轮排在 `now + interval`。
  - 日志：`exit-ip: timer patrol starting (interval=N min)`、`exit-ip: timer patrol skipped: patrol already running | scan in progress | service not running`、`exit-ip: patrol finished: …`。
- `ExitIpActivity` 自动模式下每 3 s 刷新快照显示 `Last/Next`；`nextRunAt` 来自 manager 的 `patrol` 视图（`patrol.running/lastRunAt/lastResult/nextRunAt`）。

### 6.5 首页与候选视图纯函数（`ExitIpPure.kt`）

- `resolveExitIpHomeNode(nodes, groups, preferredGroup="🚀 节点选择")`：主策略组优先，沿 `now` 链跟随嵌套组；非 select 组选中的标 `autoSelected`；找不到时回退到第一个可解析的组。
- `resolveDefaultNode(nodes, groups)`：Exit IP 页 `Node` 下拉的默认节点。
- `buildExitIpNodePicker(nodes, groups, preferredGroup)`：节点对话框的组与列表——优先主策略组（有直接节点成员时）；主策略组只含嵌套组（没有直接节点成员）时，改用解析出当前节点所在的组，使当前项能打勾且 `patchSelector` 生效；再回退到第一个有成员的 selector 组 / 任意有成员的组；`current` 沿 `now` 链解析。
- `buildExitIpCandidates(job, pinnedIp)`：候选排序——可用（`ok` 且 `egressOk`）按延迟升序 → 已固定 → 其它；固定 IP 不在池里也列出；**`job.cancelled` 时只返回已固定行**（未探测候选绝不作为可固定项）；`null` job 返回空。

## 7. UI 结构

### 7.1 首页（`MainActivity` / `MainDesign` / `design_main.xml`）

- 大连接卡片（`Stopped` / `Running`，点击启停）与原有入口（`Proxy`、`Profile`、`Logs`、`Settings`、`Help`、`About`）不变；`layout` 的 `onClick` 走 `self.toggleStatus()` / `openProxy()` 等方法。
- 连接卡片下方的紧凑「出口 IP」卡片（`home != null` 时显示；`mode=off` 只显示 `Exit IP is off` + `TURN ON`）：
  - 标题行 `Exit IP` + 模式短标签（`Manual` / `Auto`）+ `Details`；
  - `Node` 行：当前主策略组节点短名 + `›`；点击 `Request.ExitIpPickNode` → `exitIpNodePicker()` → `MaterialAlertDialog` 单选（当前项打勾）→ `Request.ExitIpSelectNode(group,name)` → `patchSelector(group,name)` 立即切换并刷新（失败短提示）；
  - `Exit IP` 行：色点（`active` 绿 / `inactive` 红 / `no-usable` 橙 / 其它灰）+ 当前出口 IP（空显示 `—`）+ 短状态（`OK` / `Not active` / `Unverified` / `No usable` / `Not pinned`；内核未运行时空 IP + `Unverified`）；
  - `SWITCH` → `showExitIpSwitchSheet()`：`AppBottomSheetDialog`（`dialog_exit_ip_switch.xml`），标题 `Switch exit IP` + 域名简称；列表 `item_exit_ip_candidate.xml`（`IP`、`延迟 · 短状态`、已固定 `✓`）；无缓存/`RESCAN` 时 `Request.ExitIpCandidates(rescan)`；扫描中显示 `Scanning x/y…` 与 `Cancel`（`Request.ExitIpCancelScan`）；底部 `Auto` 开关 → `Request.ExitIpSetAuto(checked)`（映射为 mode auto/manual）；仅 `!pinned && usable` 的行可点（其余半透明），点击发 `Request.ExitIpPinCandidate(host, ip, delayMs)` → `exitIpPin`，成功后关闭弹层并刷新首页；
  - `MainDesign.onDestroy()` 关闭弹层与节点对话框；`exitIpSheetScanning` 为真时 `MainActivity` ticker 每秒调 `exitIpCandidates`。
- 弹层候选（`ExitIpManager.candidates` / `buildCandidates`）：取当前主策略组节点与其域名、`pinnedIp`；当前 job 属于该节点且非 idle 时复用（`rescan=true` 除外）；否则若其它扫描在跑先请求取消并等待最多 3.5 s 再 `beginScan`（target = 全局 target）；巡检/扫描忙时返回 `scanning=true` 让 UI 继续轮询；`done` 时 `ready=true, candidates=buildExitIpCandidates(job, pinnedIp)`；被取消的 job 只列已固定行。

### 7.2 Exit IP 页（`ExitIpActivity` / `ExitIpDesign` / `design_exit_ip.xml`）

`Settings` → `Exit IP` 直达（`SettingsActivity` 入口；首页 `Details`/`TURN ON` 也进入）：

- 顶部三行下拉：`Mode`（Manual/Auto/Off）、`Node`（`All` + 节点；首次默认 = `defaultNode` 主策略组当前节点）、`Target`（E-Hentai / hanime1.me / Generic / 已存预设；当前全局目标是自定义目标时额外显示该自定义项）+ `TARGETS & PRESETS`（→ 子页）。
- `SCAN`（运行中显示 `Cancel`）：选具体节点 → `Request.Scan(node)`（`exitIpScan`，target 缺省用全局）；选 `All`（`node=null`）→ `exitIpScanAll`。完成摘要 `OK n · Limited n · Blocked n · Timeout n · Failed n`（`summarizeExitIpJob`）；取消显示 `Cancelled`。
- 结果表（`item_exit_ip_result.xml`）：`IP` / 出口校验（`✓` 或 `✗ 实际IP` 或失败提示）/ 短状态 · 延迟 / `PIN`（已固定 `PINNED`；扫描/巡检/自动扫描进行中、`mode=off` 或 host 为空时禁用）。结果按选中节点归属（`exitIpJobMatchesNode`）。
- `Pinned` 列表（`item_exit_ip_pin.xml`）：IP、域名简称、短状态（`OK` / `Not active` / `Unverified` / `No usable` / `Not enabled`）、`来源 · 延迟 · HH:mm`、`UNPIN`；`CLEAR ALL`。
- 自动区：`Auto` 开关（写 mode auto/manual；Off 时禁用）+ 间隔输入 + `SAVE`（`exitIpSetMode(intervalMinutes)`）；`PATROL NOW`（仅 Auto）；`SCAN ALL & AUTO-PIN`（+ 运行中 `Cancel`）；短状态行（`Scanning x/y` / `Done x/y · n pinned` / `Last HH:mm · Next HH:mm` / `Patrolling…`）。
- `Enabled domains n/total ▸` 可折叠区：展开后 `SELECT ALL` / `CLEAR` + 复选列表（`item_exit_ip_setting_host.xml`：节点名 + `域名 · 已固定IP`）。使用 `pendingEnabledHosts` 乐观状态并在行内容不变时原地更新 CheckBox（连续快速勾选不丢更新）。
- 所有下拉/开关回调都用 `updating*` 标志防止程序化设置触发请求。

### 7.3 目标与预设子页（`ExitIpTargetsActivity` / `ExitIpTargetsDesign` / `design_exit_ip_targets.xml`）

- `Quick preset`：`URL` 输入 + `FETCH`（`exitIpInspectTarget`）→ 结果行 `HTTP 200 · 标题 · 耗时 · via / OK|Blocked: …`，把建议名/URL/关键词/状态码预填到下方表单（不覆盖已存预设，并切到 `New`）；
- `Preset` 下拉：`New` 或已存预设（选中载入表单并显示 `DELETE`）；
- 表单字段：`Name`、`URL`、`OK keywords`、`Limited keywords`、`Blocked keywords`、`Status codes`、`Follow redirects`、`Cloudflare check`；`SAVE` 保存（`exitIpSavePreset`），`DELETE` 删除（`exitIpDeletePreset`）。无长说明文案。

### 7.4 更新页与设置入口（`UpdateActivity` / `UpdateDesign` / `design_update.xml`）

- `Settings` → `Check for updates`（`SettingsDesign.Request.StartUpdate` → `UpdateActivity`）；启动时自动检查有更新则弹 `MaterialAlertDialog`（`Update available: <versionName>`，`UPDATE` / `LATER`）。
- 更新页：`Current version` / `Latest version` / `What's new`（changelog）/ 进度 / 状态 / `CHECK FOR UPDATES` / `DOWNLOAD & INSTALL` / `RETRY` / `CANCEL` / `ALLOW INSTALLATION`；`Check for updates on startup` 开关（`UiStore.autoCheckUpdate`，默认开）。
- 与上游的其余页面（Profile/Proxy/Settings/Help/About/Logs 等）未改。

### 7.5 文案

- `design/src/main/res/values/strings.xml`（英文默认）与 `values-zh/strings.xml`（简体中文）同步：`exit_ip_*` 101 条短文案（键名两语言一一对应、占位符一致、无缺失/未使用），`update_*` 38 条；删除了旧长句说明。
- 应用名：各语言 `strings.xml` 的 `clash_meta_for_android` 值改为 `MihomoExit`（`service` 与 `design` 各语言），用于 VPN 授权弹窗/服务 label、`FilesProvider`、`Picker`、`HelpDesign` 标题。

## 8. 应用内自动更新

### 8.1 版本规则

- `baseVersionName = "2.11.39"`、`baseVersionCode = 211039`（`build.gradle.kts`）；`buildNumber` 取 `-PbuildNumber` → `local.properties` 的 `build.number` → `0`。
- `versionCode = 211039 + buildNumber`；`versionName = 2.11.39-build.<n>`（n>0，否则 `2.11.39`）；alpha flavor 追加 `.Alpha`，debug buildType 再追加 `.debug`。正式发布物形如 `2.11.39-build.24.Alpha`（无 `.debug`）。
- `archivesBaseName = mihomoexit-<versionName>`；产物 `mihomoexit-<versionName>-alpha-universal-release.apk` / debug 变体 `…-alpha-universal-debug.apk`。
- CI 传 `-PbuildNumber=${github.run_number}`，并在构建后用 `aapt2` 断言实际 `versionCode == 211039 + build_number`。
- 更新比较只看 `versionCode`（`UpdateLogic.isUpdateAvailable`）；`versionName` 仅用于显示与文件名。

### 8.2 更新 manifest（`latest-android.json`）

- 默认 URL：`https://github.com/fdvecbtwdh/MihomoExitAndroid/releases/latest/download/latest-android.json`（`BuildConfig.UPDATE_MANIFEST_URL`）；可用 `-PupdateManifestUrl=<url>` 或 `local.properties` 的 `update.manifest.url` 覆盖（E2E 用 `http://10.0.2.2:18080/latest-android.json`；`network_security_config.xml` 仅对 `10.0.2.2`/`127.0.0.1`/`localhost` 放开 cleartext）。
- `UpdateManifest` 字段：`versionCode`(>0)、`versionName`(非空)、`apk`（`^[A-Za-z0-9._-]+\.apk$`，不含 `..`、不以 `.` 开头）、`sha256`（64 位 hex，统一小写）、`size`（≥0，0 表示不校验大小）、`minSdk`（>0，高于系统则提示不支持）、`apkUrl`（http/https 或留空→按 manifest URL 同目录 + `apk` 推断）、`changelog`/`commit`/`runUrl`/`publishedAt`/`tag`/`baseVersionName`/`buildNumber`（可选，未知字段忽略）。

### 8.3 状态机与流程

- 纯逻辑（`UpdateLogic.kt`）：`UpdateState`（`Idle → Checking → Available/UpToDate/Failed`；`Available → Downloading(progress) → Verifying → ReadyToInstall → NeedsPermission → ReadyToInstall` 或 `Failed`；下载中 `Cancelled` 回 `Available`）与 `reduceUpdateState`；`canReuseVerifiedApk` 等。
- `UpdateCenter.kt`：`checkNow` 始终在 `Dispatchers.IO`（15 s 连接 / 30 s 读取超时，manifest 上限 256 KB）；`autoCheckIfDue` 受 `UiStore.autoCheckUpdate`（默认开）控制、30 分钟内不重复（`auto_check_update_last` 仅在检查完成后写），`UpdateCenter.init` 清理残留 `*.part`；`Downloading` 写 `filesDir/updates/<apk>.part`（64 KB 缓冲），完成后校验 `size`（若声明）+ SHA-256，失败/异常/取消都删除 `.part`，通过后 rename；`MAX_APK_BYTES = 300 MB`，`Content-Length`/写入量与声明不符或超上限立即中止（`DownloadTooLargeException` → `SizeMismatch`）。
- `UpdateInstaller.kt`：比对下载 APK 的签名证书（`GET_SIGNING_CERTIFICATES`）与已装应用一致；校验 `packageName` 与 `versionCode == manifest.versionCode`（不符按签名不符处理）；Android 8+ 无权限时进 `NeedsPermission`（`ALLOW INSTALLATION` → `Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES`，返回后 `onForegroundResumed` 自动继续）；`FileProvider`（`${applicationId}.fileprovider` + `res/xml/file_paths.xml` 暴露 `files/updates`）+ `ACTION_VIEW`（`application/vnd.android.package-archive`）拉起系统确认框；`installDownloaded` 用 `AtomicBoolean` 防止重复拉起。
- 错误提示与重试：网络/HTTP、manifest 非法、`Download incomplete: file size mismatch`、`SHA-256 verification failed; the downloaded file was discarded`、签名/包名/版本不符、安装器拉起失败；`RETRY` 复用已取得的 manifest（manifest 变了需先 `CHECK FOR UPDATES`）。

## 9. 签名、Release 变体、R8 与 CI

### 9.1 签名与密钥（仓库外，不入库）

- fork 专用 keystore 与密码不在仓库内（本机在 `C:\Users\gusiy\tools\mihomoexit-signing\`，另有 `credentials.txt`）；证书 DN `CN=MihomoExit, OU=MihomoExit, O=MihomoExit, C=CN`，SHA-256 `36c772b820039607f174318197d06211842baeb0383260cbafc7da3ebe3c58cb`。
- `build.gradle.kts` 的 `signingConfigs.create("fork")`：读环境变量 `MIHOMOEXIT_KEYSTORE_PATH` / `MIHOMOEXIT_KEYSTORE_PASSWORD` / `MIHOMOEXIT_KEY_ALIAS` / `MIHOMOEXIT_KEY_PASSWORD`，或 `local.properties` 的 `mihomoexit.signing.{keystore,password,alias,key.password}`；存在时 debug 与 release buildType 都用它，并显式 `enableV1/V2/V3Signing = true`、`enableV4Signing = false`。没有 fork 配置时：debug 用默认 debug 签名、release 用上游 `signing.properties`/`release.keystore`（`signingConfigs` 默认配置）。
- fork 签名与上游 debug 签名不同：旧 debug 签名设备需卸载重装；fork 签名内部 debug 与 release 证书相同，可互相覆盖升级。
- GitHub Secrets：`ANDROID_KEYSTORE_BASE64`、`ANDROID_KEYSTORE_PASSWORD`、`ANDROID_KEY_ALIAS`、`ANDROID_KEY_PASSWORD`；CI 在 `Decode signing keystore` 解码到 `$RUNNER_TEMP`，`Clean up keystore`（`if: always()`）删除。

### 9.2 Release 变体与 R8 keep 规则

- `release` buildType：`isMinifyEnabled = true`、`isShrinkResources = true`、`proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")`；正式发布物为 release 变体（非 debuggable，`versionName` 不带 `.debug`）。
- R8 曾去掉 `Signature` 属性与 `@Serializable` 的生成 serializer，导致 `typeOf<T>()` 解码报 `Serializer for class '…' is not found`（`exit-ip-pins.json`/`exit-ip-presets.json`/`latest-android.json` 读不出）。`app/proguard-rules.pro` 的要点（不可删）：
  - `-dontobfuscate`；`-keepattributes Signature, *Annotation*, InnerClasses, EnclosingMethod`；
  - `-keep @kotlinx.serialization.Serializable class com.github.kr328.clash.** { *; }`、`…**$$serializer`、`Companion` / `serializer(...)` 成员、`-keepclasseswithmembers … KSerializer serializer(...)`，以及官方 kotlinx.serialization 的 `-if` 规则（object `INSTANCE`、`$Companion`）；
  - JNI：`-keepclasseswithmembernames,includeddescriptorclasses class * { native <methods>; }`、`-keep class com.github.kr328.clash.core.bridge.** { *; }`（C 侧按名字 `FindClass`/`GetMethodID`：`TunInterface.markSocket/querySocketUid`、`FetchCallback.report/complete`、`LogcatInterface.received`、`ClashException.<init>`、`Content.open`）；
  - `-keepattributes SourceFile,LineNumberTable` + `-renamesourcefileattribute SourceFile`（保留可读堆栈）。
- 后续改动须知：新增 `com.github.kr328.clash` 包下的 `@Serializable` 类已被通配 keep 覆盖（其它包需补规则）；新增 C 侧按名字查找的 JNI 类/方法需纳入 keep；`-dontobfuscate` 保留。本机构建 release 前给 `TMP/TEMP/GOCACHE` 留足空间并加 `--no-daemon`。
- 本地 release 产物：`app/build/outputs/apk/alpha/release/mihomoexit-<versionName>-alpha-universal-release.apk`（x86_64 单 ABI 约 52 MB；CI 4 ABI universal ≈ 132 MB；debug universal ≈ 150 MB / debug x86_64 ≈ 62 MB）。

### 9.3 CI 流程（`.github/workflows/android-build.yml`）

- 触发：`push` 到 `feat/exit-ip-picker` / `main`（发布 Release）；`pull_request` 与 `workflow_dispatch`（只跑单测 + 构建，不发布）；`permissions: contents: write`；`BUILD_NUMBER = github.run_number`。
- 步骤：Checkout + 子模块（`--recursive --force`）→ JDK 21 → Gradle → Go 1.26（MetaCubeX 构建 + GOROOT 补丁 `.github/patch/*`）→ CA → Android SDK（`platforms;android-35`、`build-tools;35.0.0`、`ndk;29.0.14206865`、`cmake;3.22.1`）→ 解码 keystore（仅 push）→ `:service:testAlphaDebugUnitTest :app:testAlphaDebugUnitTest` → `:app:assembleAlphaRelease -PbuildNumber=${BUILD_NUMBER}` → `Verify release APK`（仅 push）→ `Prepare release assets and update manifest`（仅 push）→ 上传 artifact → `Publish GitHub Release`（仅 push）→ 清理 keystore。
- 校验（仅 push）：`apksigner verify --verbose --print-certs` 要求 v1/v2/v3 全 `true` 且证书 SHA-256 等于 fork 证书；`aapt2 dump badging` 要求无 `application-debuggable`、`versionName` 不含 `debug`、`versionCode` 等于 `211039 + BUILD_NUMBER`；结果写入 step summary 与 `signature-summary.txt`。
- 发布：tag `android-v2.11.39-build.<run_number>`，标题 `MihomoExit Android 2.11.39 build.<run_number>`；`gh release create … --latest`（非 draft/prerelease；同 tag 已存在时 `gh release upload --clobber` + `gh release edit --latest`）；发布后 `gh release view` 并断言 `releases/latest` 的 tag 等于本次 tag。
- PR / `workflow_dispatch`：无 secrets，release 回退默认签名，跳过签名校验/资产生成/发布，只跑单测 + 构建。

### 9.4 Release 资产与 `latest-android.json`

- 资产：`mihomoexit-android-2.11.39-build.<run>.Alpha.apk`（4 ABI universal release）、`mihomoexit-android-2.11.39-build.<run>.Alpha.apk.sha256`、`latest-android.json`。
- `latest-android.json`：`versionCode`/`versionName`（同实际 badging）、`baseVersionName`、`buildNumber`、`variant: "release"`、`debuggable: false`、`minSdk`、`tag`、`apk`、`apkUrl`（指向本 release 资产）、`size`、`sha256`、`commit`、`runUrl`、`publishedAt`、`signature: "v1=true v2=true v3=true cert_sha256=…"`、`changelog`（最近 15 条 `git log` + `- Commit:` / `- Workflow run:` / `- SHA-256:`）。

## 10. 构建与测试

### 10.1 工具链与命令

- JDK 21（本机 Temurin 21.0.13.1+2）、Go 1.26（本机官方 go1.26.12，未套 CI 的 GOROOT 补丁）、Android SDK 35 / build-tools 35.0.0 / NDK 29.0.14206865 / CMake 3.22.1、Gradle wrapper 8.10.2。
- 环境变量：`JAVA_HOME`、`ANDROID_HOME`、`Path` 加 Go；国内网络可设 `GOPROXY` / `GOSUMDB` / `GOTOOLCHAIN=local`；`GOCACHE` 可指到大盘。
- 命令：

```powershell
# 单元测试（JVM，无需模拟器）
.\gradlew.bat :service:testAlphaDebugUnitTest :app:testAlphaDebugUnitTest
# debug APK（本机 test35 只编 x86_64：local.properties 里 build.abis=x86_64）
.\gradlew.bat :app:assembleAlphaDebug -x downloadGeoFiles
# release 变体（正式发布物）
.\gradlew.bat --no-daemon :app:assembleAlphaRelease -PbuildNumber=<n> -x downloadGeoFiles
```

- `app:downloadGeoFiles` 默认从 GitHub 下载 `geoip.metadb`/`geosite.dat`/`ASN.mmdb`/`BundleMRS.7z` 到 `app/src/main/assets/`（已 gitignore）；本机先把现有 geo 文件复制进去后可用 `-x downloadGeoFiles` 跳过。
- 应用身份：`applicationId = org.mihomoexit.android`；默认启动 Activity `org.mihomoexit.android/com.github.kr328.clash.MainActivityAlias`（别名指向 `MainActivity`）；显示名 `MihomoExit`。

### 10.2 模拟器与测试 profile

```powershell
$adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
& "$env:LOCALAPPDATA\Android\Sdk\emulator\emulator.exe" -avd test35 -no-window -no-audio -no-boot-anim `
  -no-snapshot-load -no-snapshot-save -gpu swiftshader_indirect -memory 2048
& $adb shell am start -n org.mihomoexit.android/com.github.kr328.clash.MainActivityAlias
```

- 测试 profile 不随仓库提交：只读复制本机 Clash Party 的订阅到临时目录，起仅监听 `127.0.0.1` 的 HTTP 服务（`python -m http.server 18080 --bind 127.0.0.1` 或 `serve4.py 18080`），模拟器内经 `http://10.0.2.2:18080/<file>` 导入（应用内 `New Profile → URL` 或 `clash://install-config?url=...` deep link）。
- E2E 用裁剪到约 6 KB 的 `trimmed2.yaml`（保留 10 个 alidns-vip 轮询域名节点，含 `🇲🇾马来-A(通用)`；`hosts` 保留 `dns.alidns.com`/`doh.pub`；策略组保留主 `select` 组，默认选中 `🇲🇾马来-A(通用)`）；裁剪原因见「大 profile URL 导入」限制。
- 模拟器开机后若网络未起：`adb shell cmd wifi connect-network AndroidWifi open`（或 `svc wifi enable`）后等约 30 s；开机偶发 System UI/Quickstep ANR 弹窗点 Wait。

### 10.3 单元测试（JVM，109 个）

`.\gradlew.bat :service:testAlphaDebugUnitTest :app:testAlphaDebugUnitTest` → success，109/109（`service` 99 + `app` 10）：

| 测试类 | 数量 | 覆盖 |
| --- | --- | --- |
| `ExitIpDnsTest` | 16 | DNS 报文构造/解析（压缩指针、A/NS/CNAME、截断）、DoH JSON、UDP 轮询（NS 轮询、失败 3 次跳过、stagnant 提前结束、总超时、stop）、`discoverExitIpPool` |
| `ExitIpPureTest` | 18 | 响应分类顺序、`mergeExitIpHosts`、pins v1/预设基础解析、`buildExitIpProbePlan`、`findPinUsers`/`evaluatePinActive`、默认节点解析（含环保护）、目标归一化、超时/并发钳制、ipify、汇总 |
| `ExitIpProberTest` | 8 | 进程内假 HTTP 代理端到端：探测/分类/重定向/超时/ipify 校验一致与不一致/纯文本 ipify |
| `ExitIpAutoTest` | 11 | `isExitIpResultUsable`、按延迟排序/排除、`decideExitIpPatrol` 全路径（keep/confirm/confirm 恢复/缓存切换/重扫/重扫切换/no-usable）、`pickNodeForHost`/`groupExitIpNodesByHost`、间隔钳制、target 解析 |
| `ExitIpPresetsPinsTest` | 11 | pins 兼容、v2/v3 items/auto 解析清洗与钳制、损坏回退、保存回环、预设解析/校验/upsert/删除 |
| `ExitIpInspectTest` | 10 | HTML 实体/标题、JSON/纯文本不猜词、CF 挑战页识别/预填、关键词与开关、状态码/重定向、内置目标归一化 |
| `ExitIpHomeSettingsTest` | 25 | 模式归一化/迁移、启用域名清洗、生效固定、全局目标往返、首页节点/状态推导、`buildExitIpNodePicker`（主组/嵌套/兜底/空/主组只含嵌套组回退）、`buildExitIpCandidates`（排序/固定项兜底/空 job/egress 不一致/取消的 job） |
| `UpdateLogicTest`（app） | 10 | manifest 解析与非法输入拒绝、版本比较、APK URL 推断、SHA-256、文件校验、检查/下载/校验/安装/取消状态机、已校验 APK 复用条件 |

## 11. 已知限制

- **扫描/固定/设置变更会短暂重载内核**：内核是进程内 `.so`，没有独立临时内核进程；探测时临时注入克隆节点 + mixed 监听，结束后恢复。扫描期间配置重载会排队（`ExitIpLoadLock`），固定/取消固定会被拒绝。
- **`hosts` 按节点域名生效**：固定一个域名后，所有使用该域名的节点都解析到固定 IP（同一域名多节点共享固定）。当前选中的策略组没有解析到该域名节点时显示「未校验」；内核未加载（冷启动未起服务）时显示未校验（内核未运行）。判断固定是否生效不能用内核控制器 `/dns/query`（不受 `hosts` 影响）。
- **只处理 profile 里 inline 的 `proxies`**：通过 `proxy-providers` 引入的节点不在节点列表中（无法扫描/选择），但其 `hosts` 固定仍会生效。
- **大 profile 的 URL 导入**：本机实测 ≥ ~48 KB 的订阅通过 URL 导入会在内核 `component/http` 读响应体阶段失败（`unexpected EOF`；4–40 KB 成功），与本次新增代码无关，根因未确认（mihomo Alpha 版本 / 官方 Go 构建 / 模拟器环境之一）。裁剪 profile 或 `File` 方式导入（`File` 未在设备验证）。
- **调度生命周期**：巡检调度只在 `:background` 进程存活时运行（VPN/代理服务运行时由前台服务保活，仅打开 UI 时由 binder 保活）；应用进程被杀/强制停止后不再巡检，下次打开应用或启动 VPN 时从 `exit-ip-pins.json` 恢复并排下一轮（`now + interval`，不补跑，无 WorkManager/AlarmManager）；服务未运行时跳过轮次。自动扫描结果/进度只在内存；进程重启后清空（pin 与元数据已持久化）。
- **自动扫描/巡检的探测目标**：用全局 `Target`（默认 Generic）；单节点扫描未带显式 target 时也用全局 `Target`。10 个域名自动扫描约 2 分钟；每个候选每次探测会请求目标 1 次 + ipify 1 次。真实站点（hanime1 等）只做小规模验证。
- **弹层（SWITCH）**：候选只来自当前主策略组选中节点域名的出口池（该域名上一次扫描留在内存的 `job`，进程重启后需重新扫描；不能切其它域名的出口，需先切节点或到 Exit IP 页扫描）；取消扫描后该域名缓存为已取消结果，再次打开只显示已固定行（需 `RESCAN`）；只有可用且未固定的候选可点。
- **首页 `Choose node`**：只列主策略组（优先 `🚀 节点选择`）的节点成员；主策略组只含嵌套组时退回「解析出当前节点所在的组」；不列组名、不能选策略组；节点切换用 `patchSelector` 不重载内核，固定/取消固定会重载（连接短暂中断）。
- **Exit IP 页**：`Node=All` 表示扫描启用的域名并自动固定最低延迟（不再有「扫描全部节点（含未启用）」的一次性入口）；`Target` 下拉里的自定义预设需先在目标与预设子页保存过才会出现；自定义（非预设）目标只在它正是全局目标时才出现在下拉里。`enabledHosts` 上限 512。离线/无网络时只显示缓存 egress。
- **取消扫描**：`cancelScan` 最多等 3.5 s（探测卡在超时时恢复稍晚）；取消的 job 保留部分 pool/results，弹层只展示已固定行；`scanAll` 取消时不应用本轮 pin。
- **快捷生成**：每次只抓 1 次（≤3 次重定向，正文 ≤64 KB，不执行 JS）；内核已加载走内核本地监听，否则直连（受系统 VPN 影响）。
- **release 变体与签名**：`proguard-rules.pro` 的 serialization/JNI keep 规则不能删（否则 release 读不出数据）；本地 release 构建需给 `TMP/TEMP/GOCACHE` 留足空间；`release.keystore` 是上游仓库文件（上游默认 release 签名用），fork 签名 keystore 与密码不在仓库。
- **应用内更新的限制**：安装必须由用户在系统确认框点「更新」；Android 8+ 首次要允许「来自此来源的应用」；换签名需卸载重装并清数据；`RETRY` 复用已取得的 manifest；本地 HTTP 测试服务在 62 MB `sendall` 后立即关闭连接时，经模拟器 SLIRP 偶发 `Download failed: unexpected end of stream`（`toybox nc` 直下完整；测试服务加关闭延迟后成功，与应用逻辑无关）；本机直连 `github.com` 超时（需代理）。
- **未在设备验证**：release 变体只做过安装 + 首页/节点对话框/弹层/Exit IP 页冒烟（全量 E2E 在 debug build.300–302 上做）；目标与预设子页的 `Follow redirects`/`Cloudflare check` 开关与 `Target` 下拉的 `E-Hentai`/`hanime1.me` 项未逐项点选；应用内更新在 release 上未重跑（上轮 release 上验证过更新页读取真实 GitHub `latest-android.json` 显示 `You are on the latest version`）；设备上 `Cancel` 取消扫描/`no-usable` 分支展示/`hanime1` 的 ok 出口只做了部分覆盖（单测覆盖决策逻辑）；取消下载、签名不符分支只做单测；真机/arm64/32 位未运行；其它语言与深色主题未逐一验证；主策略组只含嵌套组时节点对话框回退只有纯函数测试。

## 12. 验证记录摘要

关键验证（日期 + 结果，命令均以退出码 0 通过；最近一次完整单测 109/109）：

| 日期 | 范围 | 关键结果 |
| --- | --- | --- |
| 2026-12-26 | 出口 IP 初版（debug 变体） | 单测 42/42；AVD test35 E2E：E-Hentai 仅 1 次扫描（`ok 2 · rate-limited 5`，池 7）、自定义 ipify 目标 `ok 7`、PIN → `Active · egress` 匹配、UNPIN/UNPIN ALL、VPN 开/关、force-stop 冷重启 pin 保留；CI 首次跑通 |
| 2026-12-27 | 应用内自动更新（debug） | 单测 52/52；本地 HTTP 更新源 build.1→2→3 全链路（sha256 失败路径、正常下载/校验/未知来源授权/系统确认/`App installed`、数据保留）；CI 发布 build.6–8 |
| 2026-12-27 | 签名 v1+v2+v3 与 release 变体 | fork 签名显式 v1+v2+v3；`proguard-rules.pro` 补 serialization/JNI keep 后 release 全量回归（扫描/固定/预设/巡检/更新/应用内 debug↔release 升级）并切换为正式发布物；CI 发布 build.13（首个 release 变体）；本机 `apksigner` v1/v2/v3=true + 证书一致、`aapt2` 无 `application-debuggable` |
| 2026-12-28 | 预设 / Cloudflare / 自动固定 / 巡检（release） | 单测 84/84；AVD E2E：预设快捷生成/编辑/删除、`SCAN ALL` 10/10 域名 7 auto-pinned、定时巡检 keep 与真实切换（热重载）、手动 pin 优先、hanime1 1 次扫描（2 IP 均 CF blocked；E-Hentai 0 次）；build.14 release 上验证更新页读取真实 GitHub manifest 与 +60 s 定时轮次 |
| 2026-12-28 | v3 存储（模式/启用域名/全局目标）+ 首页卡片/配置页/详情页 | 单测 102/102；AVD E2E：v2→v3 迁移、Off/Auto/Manual 即时生效、启用域名勾选/全选/清空、`SCAN ENABLED`、+60 s 巡检与真实切换；独立审查修复（内核未加载显示未校验、回滚保留并发设置、快速勾选原地更新、Generic 表单持久化）；CI 发布 build.17–20 |
| 2026-12-29 | 首页快捷区 + 单页 Exit IP + 目标与预设子页（当前） | 单测 109/109；AVD debug build.300–302 E2E：首页卡片、节点对话框、`SWITCH` 弹层（自动扫描/排序/固定/缓存/`RESCAN`/`CANCEL` 后仅固定行）、Exit IP 页全部控件、Off 模式（`SCAN`/`PIN` 禁用、首页 `Exit IP is off` + `TURN ON`）、目标与预设 `FETCH`/`SAVE`/`DELETE`；独立审查 1 重要 + 4 次要全部修复（取消的扫描只保留已固定行且仅可用候选可点、off 守卫、嵌套组节点对话框回退、`onDestroy` 关闭弹层/对话框、ticker 500 ms）；CI 发布 build.22（审查前）/ build.23（收尾验证）/ build.24（仅文档，latest）；release build.23 在 AVD 冒烟通过 |

## 13. 当前发布与测试环境（2026-12-29）

- **发布物**：GitHub Release 的 release 变体 APK（fork 签名 v1+v2+v3、非 debuggable、R8）：`mihomoexit-android-2.11.39-build.<run>.Alpha.apk`、`.apk.sha256`、`latest-android.json`（`variant: release`、`debuggable: false`、`signature: v1=v2=v3=true`）。最近验证的 release：**`android-v2.11.39-build.23`**（`versionCode 211062`、APK 131,954,899 B、sha256 `6fd43c398807b309f61c0c4cdf79e0b91a793ca975698557126436e660ac810a`、run `52458147041`）；`android-v2.11.39-build.24`（`versionCode 211063`、131,954,896 B、sha256 `a9da37bbb88c1708fec729e5a12f89468c75b0e17f7cc7a7ea172903561331c3`、run `52460555123`）只改文档、应用代码同 build.23。最新版本以 `releases/latest` 为准。
- **AVD `test35`**（Android 15 x86_64，未改动/未删除）：装的是 CI release build.23（`2.11.39-build.23.Alpha`，`versionCode 211062`；`adb install -r -d` 覆盖本地 debug build.302，数据保留），已授予「允许安装未知应用」；订阅 `mihomoexit-e2e` 处于 Active；`files/clash/exit-ip-pins.json` 为 v3：`mode: "manual"`、`enabledHosts` = hkv6c、usa、`target: generic`、`intervalMinutes: 2`、`auto.enabled: false`；7 条 pin：hkv6c→47.129.240.10（手动，最新）、usa→20.230.246.46、hk→20.187.105.98、jp→20.243.69.220、sg→4.193.126.248、kr→3.34.99.168、jpa→54.199.162.196（后 5 个未启用：保留但不应用、不巡检、首页不显示）；`files/clash/exit-ip-presets.json` 为空；`🚀 节点选择` 选中 `🇲🇾马来-A(通用)`；VPN 已停（`am force-stop` 后 Stopped）；已 `adb shell sync` + `adb emu kill` 关机（数据分区保留）。（release 变体不可 `run-as`；上述数据状态来自 debug 构建的 `run-as` 读取 + release 界面核对。）
- **本地 E2E 资产**（系统临时目录，未入库）：`%TEMP%\opencode\rel-e2e\`（`trimmed2.yaml` 6 KB 测试 profile、`serve4.py` 本地 HTTP 服务、CI release APK、`latest-android.json` 等）；本机 debug 构建在 `app/build/outputs/apk/alpha/debug/`。
- **可安装 APK**：直接取 GitHub Release 的 `mihomoexit-android-2.11.39-build.<run>.Alpha.apk`；或本地 `:app:assembleAlphaRelease -PbuildNumber=<n> -x downloadGeoFiles`（首次约 16–21 分钟）；debug 变体 `:app:assembleAlphaDebug -PbuildNumber=<n> -x downloadGeoFiles`。
- **UAT 注意**：不同启动方式下 `BaseActivity` 的 insets 会让页面整体上下偏移约 70 px（按实际界面位置点击）；`uiautomator dump` 给出的控件若落在顶部工具栏区域（约 y < 250）或底部手势区（约 y > 2300）会被挡住/误触发返回，先把页面滚到屏幕中部再点；首页 `SWITCH` 弹层在扫描态与列表态高度不同（按钮行固定在底部约 y 2032–2164）；Proxy 页节点卡片是自绘 View（dump 无文字，点 `clickable=true` 的 View 中心）。
- 测试 profile 重新导入：在 `rel-e2e` 目录起 `python serve4.py 18080`，执行 deep link `clash://install-config?url=http%3A%2F%2F10.0.2.2%3A18080%2Ftrimmed2.yaml&name=mihomoexit-e2e`（或应用内 `New Profile → URL`），Properties 页点 Save，再在 `Profile` 列表点选激活。
