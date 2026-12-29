# 出口 IP 选择（Android / MihomoExit）

MihomoExit 是在 [Clash Meta for Android](https://github.com/MetaCubeX/ClashMetaForAndroid)（CMFA，v2.11.39，GPL-3.0）
基础上 fork 的 Android 客户端，新增与 Windows 版 MihomoExit 同源的「出口 IP」功能：当节点 `server` 是域名、且该域名由
alidns 权威 NS 轮询返回多个出口 IP 时，枚举出口 IP 池、并行探测每个出口 IP 的状态，并把挑中的出口 IP 固定下来
（写入运行时配置的 `hosts`）。

算法与 Windows 版（`D:\Code\MihomoExit\docs\exit-ip-picker.md`、`src/main/exitIp/*.ts`）一致，移植到 Kotlin（纯函数 + 单测）
和 Go 内核桥接层（`core/src/main/golang/native`，自研代码，不改 mihomo 子模块）。

## 功能

设置页（Settings）新增「出口 IP / Exit IP」入口，打开 `ExitIpActivity`：

- **选择节点**：列出当前生效订阅（profile）里的节点，`server` 是域名的排在前面；`server` 直接是 IP 的节点带
  `（IP，无出口池）` 提示。默认选中主策略组当前选中的节点（沿 组 → 子组 → 节点 一路解析）。
- **探测目标**：`E-Hentai（默认）` 或 `自定义 URL`（URL、封禁/限流关键词、正常页面关键词，逗号分隔）。
- **超时（3–30 秒，默认 8）**、**并发（1–16，默认 8）**。
- **扫描出口 IP / 取消**：显示进度与汇总（可用 / 被限流 / 被拦截 / 超时 / 不通）。
- **结果表**：出口 IP / 出口校验（✓ 出口 IP 一致 / ✗ 实际出口 x / ✗ 校验失败）/ 延迟 / 探测结果（可用、被限流、被拦截、
  超时、不通，附详情如 ban 到期时间）/ 操作（固定）。
- **固定状态**：列出 `exit-ip-pins.json` 里的固定记录，展示状态：
  - **生效中**：某个策略组当前解析到的节点 `server` 是该固定域名，且经内核本地 HTTP 监听端口请求 `api.ipify.org`
    得到的实际出口 IP 等于固定 IP（10 秒缓存）；
  - **未生效**：实际出口不一致或校验失败；
  - **未校验**：当前没有策略组选中该域名对应的节点（不发请求）。
  - 每项可「取消固定」，另有「全部取消」。

页面顶部有一行提示：扫描会临时重载内核配置，现有连接会短暂中断。

## 原理

### 1. 出口池发现（Kotlin，`ExitIpDns.kt` + `ExitIpAndroidTransport.kt`）

与 Windows 版 `dns.ts` 一致：

1. DoH `https://dns.alidns.com/resolve?name=vip7.alidns.com&type=A` / `vip8` 拿到权威 NS 的 IP；
2. 直接向这些 NS 的 53 端口发 UDP DNS A 查询（最多 80 次 / 约 10 秒，单个 NS 连续失败 3 次跳过，结果 ≥2 且连续 30 次无新增时提前结束）
   收集 A 记录；
3. 不足 2 个时用 DoH 递归查询补充（最多 3 次）。

Android 上的特殊处理：VPN 开启时本应用自己的 TCP/UDP 会被路由进自己的 TUN（且域名解析会拿到 fake-ip），因此
`ExitIpAndroidTransport` 用 `ConnectivityManager` 找一个**非 VPN 的底层网络**（Wi-Fi/蜂窝/以太网），通过
`Network.getAllByName` 解析 DoH 主机名、`Network.bindSocket` 绑定 socket；拿不到时退回 `TunService` 的
`VpnService.protect`。DoH 用 `SSLSocket` 手工发 HTTP/1.1 GET（支持 `Content-Length` 与 chunked），带 SNI 与主机名校验。

### 2. 并行探测（Kotlin `ExitIpProber.kt` + Go `LoadWithExtras`）

CMFA 的内核是编译进 `libclash.so` 的 Go 进程内隧道（运行在 `:background` 进程），没有独立的内核二进制，也没有 HTTP 控制器。
因此探测采用「临时把克隆节点和本地监听端口加到同进程内核配置 → 探测 → 恢复」的方式：

- Go 新增 `ExitIpConfigMeta(profileDir)`：返回生效 RawConfig 的 `hosts`、节点摘要（name/type/server）与策略组摘要
  （name/type/members），不包含凭据字段；
- Go 新增 `LoadWithExtras(profileDir, extrasJson)`：在 `UnmarshalAndPatch`（读 `imported/<uuid>/config.yaml` 并应用
  persist/session override）之后、`ParseRawConfig` + `hub.ApplyConfig` 之前注入 extras：
  - `hosts`：用 Kotlin 合并好的 hosts 表替换；
  - `probe`：按节点名深拷贝原节点，只改 `name`（`__exit_ip_<i>`）和 `server`（候选 IP），追加一个 `listeners` 项
    （`type: mixed`、`listen: 127.0.0.1`、空闲端口、`proxy: 克隆名`，mihomo 通过 `BaseOption.SpecialProxy` 把该端口固定路由到克隆节点）；
- 等所有本地端口就绪后，Kotlin 并发（`workers`）用 `HttpURLConnection` 走 `Proxy(HTTP, 127.0.0.1:<port>)` 请求目标站点
  （E-Hentai 或自定义 URL）+ `https://api.ipify.org?format=json` 校验出口 IP；
- 判定顺序与 Windows 版一致：**banned → blocked → ok → failed / timeout**（封禁页也是 HTTP 200，必须先判）。探测 URL
  是 http 时直接走代理 GET，https 时由 `HttpURLConnection` 发 CONNECT（mihomo mixed listener 支持），手工跟随最多 3 次重定向，
  读取正文上限 32KB。

### 3. 固定（`exit-ip-pins.json` + 运行时 `hosts`）

- pins 存在应用数据目录 `filesDir/clash/exit-ip-pins.json`（内核 home 目录，与 `profileInstalled` 等同级），格式
  `{ "pins": { "<域名>": "<ip>" } }`，保存时用临时文件 + rename，加载时校验域名/IP；
- 每次加载配置都经过同一套「带 pins 加载」逻辑（`ConfigurationModule` 的配置加载、固定/取消后的重载、扫描后的恢复）：
  Kotlin 读 `configMeta` 拿生效配置现有 `hosts`，`mergeExitIpHosts(existing, pins)` 合并（保留配置里其它条目，同名条目以 pin 为准），
  再用 `LoadWithExtras` 把合并后的 hosts 写进内存 RawConfig。因此订阅更新、覆盖设置变更、内核重启、扫描恢复后固定都会自动重建；
- 固定 / 取消固定后立即重载内核：重载前快照所有可选择的 `Selector` 组当前选中的节点（`queryGroupStates`，Go 返回所有组的
  `now` 与 `selectable`），重载后与快照/`SelectionDao` 比对，只对发生变化且可选的组调用 `patchSelector`；重载失败时回滚
  `exit-ip-pins.json` 并用回滚后的 pins 再重载一次；
- 扫描期间与 `ConfigurationModule` 的加载共用同一把进程内 `Mutex`（`ExitIpLoadLock`）：扫描进行中若发生配置重载会排队等待；
  扫描期间固定/取消固定会被拒绝并提示。取消/异常/超时都在 `finally`（`NonCancellable`）里恢复到带 pins 的原配置并恢复 Selector。

### 4. 生效状态

- 由 `queryGroupStates()`（Go 遍历 `tunnel.Proxies()` 里的 ProxyGroup，返回 `now` 与是否 `Selector`）加节点列表计算
  `findPinUsers`：从每个组的 `now` 出发沿子组解析到真实节点，若节点 `server` 的域名等于 pin 域名，则该组算作使用中；
- 只有存在使用中的组时才校验：调用 Go `startHttpEphemeral("127.0.0.1:0")` 得到/临时启动内核本地 HTTP 监听端口
  （若 `TunModule` 已为系统代理启动过则复用其地址，用完不关闭；否则临时启动，用完关闭），用它请求
  `https://api.ipify.org?format=json`，与固定 IP 比对（10 秒缓存；扫描持锁期间不阻塞，返回缓存值）；
- 与 Windows 版结论一致：内核控制器 `/dns/query` 不受 `hosts` 影响，不能用它判断固定是否生效。

### 5. 架构/接口改动

- 扫描/固定/状态逻辑运行在 `:background` 进程（`ClashManager` 内，与 `libclash.so` 同进程），UI 通过
  `IClashManager`（kaidl 生成的 binder）调用 5 个新方法：`exitIpSnapshot / exitIpScan / exitIpCancelScan / exitIpPin / exitIpUnpin`，
  请求与响应都是 JSON 字符串（`ExitIpResult{ok,error,snapshot}`），避免为复杂类型生成 Parcelable。
- 遇到 X25519/age、profile 导入流程、订阅更新等上游逻辑未改动。

## 应用内自动更新（Android）

与 Windows 版同源的「内置自动更新」：启动自动检查（可关）、设置页手动「检查更新」、按递增 `versionCode` 比较、
下载 APK、校验 SHA-256、经系统安装确认升级；CI 发布的 GitHub Release 作为更新源。

### 版本规则（单调递增 versionCode）

- `baseVersionName = "2.11.39"`、`baseVersionCode = 211039`（`build.gradle.kts`）。
- `buildNumber`：`-PbuildNumber=<n>` → `local.properties` 的 `build.number` → `0`。
- `versionCode = 211039 + buildNumber`；`versionName = 2.11.39-build.<n>`（n>0 时，否则 `2.11.39`）。
  alpha flavor 追加 `.Alpha`，debug buildType 再追加 `.debug`；因此 **release 变体（正式发布物）** 是
  `2.11.39-build.<n>.Alpha`（不带 `.debug`，如 `2.11.39-build.13.Alpha`），debug 变体（本地调试）才是
  `2.11.39-build.<n>.Alpha.debug`。归档基础名 `mihomoexit-<versionName>`（产物
  `mihomoexit-2.11.39-build.<n>-alpha-universal-release.apk` / `…-universal-debug.apk`）。
- CI 传 `-PbuildNumber=${github.run_number}`（每次 push 新 run 递增），并在构建后用 `aapt2 dump badging` 取实际的
  `versionCode`，断言等于 `211039 + build_number`，不等则失败。本地开发不传 `buildNumber` 时是 `211039` /
  `2.11.39.Alpha`（release 变体）或 `2.11.39.Alpha.debug`（debug 变体）。
- `versionName` 的后缀（`.Alpha` / `.debug`）不参与更新比较：`UpdateLogic.isUpdateAvailable` 只比较 `versionCode`；
  `versionName` 只用于显示（更新页「当前版本/最新版本」、`Update available: <versionName>` 对话框、`latest-android.json`
  与资产文件名）。去掉 `.debug` 对比较逻辑、状态机与 84 个单测均无影响。

### 更新 manifest（`latest-android.json`）

- 默认 URL：`https://github.com/fdvecbtwdh/MihomoExitAndroid/releases/latest/download/latest-android.json`
  （app 内 `BuildConfig.UPDATE_MANIFEST_URL`）。可用 `-PupdateManifestUrl=<url>` 或 `local.properties` 的
  `update.manifest.url=<url>` 覆盖（E2E 用 `http://10.0.2.2:18080/latest-android.json`；`network_security_config.xml`
  仅对 `10.0.2.2`/`127.0.0.1`/`localhost` 放开 cleartext）。
- 字段（`UpdateManifest.kt`）：`versionCode`(必填,>0)、`versionName`(非空)、`apk`(必填,`^[A-Za-z0-9._-]+\.apk$` 且不含
  `..`、不以 `.` 开头)、`sha256`(必填,64 位 hex，统一小写)、`size`(≥0，0 表示不校验大小)、`minSdk`(>0，高于系统则提示
  不支持)、`apkUrl`(http/https 或留空；留空时按 manifest URL 同目录 + `apk` 推断)、`changelog`/`commit`/`runUrl`/
  `publishedAt`/`tag`/`baseVersionName`/`buildNumber`（可选，未知字段忽略）。
- 比较只看 `versionCode`：`manifest.versionCode > 当前已安装 versionCode` 才提示有更新（`UpdateLogic.isUpdateAvailable`）。

### 流程与状态机（`UpdateLogic.kt` 的 `UpdateState`/`reduceUpdateState` + `UpdateCenter.kt`）

- 状态：`Idle → Checking → Available / UpToDate / Failed`；`Available → Downloading(progress 0..100) → Verifying →
  ReadyToInstall → NeedsPermission → ReadyToInstall`（安装器拉起）或 `Failed`；下载中可 `Cancelled` 回到 `Available`。
- 检查：`UpdateCenter.checkNow` 始终在 `Dispatchers.IO` 跑（启动自动检查从主线程调用也不会 `NetworkOnMainThreadException`；
  这是 E2E 中实际抓到并修掉的 bug），15s 连接 / 30s 读取超时，manifest 上限 256 KB。
- 启动自动检查：`MainActivity` 收到 `Event.ActivityStart` 后调用 `UpdateCenter.autoCheckIfDue`——受
  `UiStore.autoCheckUpdate`（设置页开关，**默认开**）控制，30 分钟内不重复检查（`auto_check_update_last`），有更新时弹
  `MaterialAlertDialog`（标题 `Update available: <versionName>`、正文 changelog 前 1200 字、按钮 `UPDATE`/`LATER`）。
- 下载：`filesDir/updates/<apk>.part` 边下边写（64 KB 缓冲，按 `manifest.size` 报进度），完成后校验
  `size`（若声明）+ SHA-256；**任何校验失败/异常/取消都删除 `.part`**，通过后才 `rename` 为 `<apk>`；不完整文件不会进入安装。
- 安装：`UpdateInstaller` 先用 `PackageManager` 比对下载 APK 的签名证书与已安装应用（`GET_SIGNING_CERTIFICATES`）一致才继续
  （不一致 → `SignatureMismatch`，防签名不符的包）；Android 8+ 无 `REQUEST_INSTALL_PACKAGES` 权限（或未允许未知来源）时进入
  `NeedsPermission`，UI 提示 「Allow Install unknown apps for MihomoExit, then come back to continue.」并给出 `ALLOW INSTALLATION`
  按钮打开系统 `Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES` 页；用户返回 `UpdateActivity`（`onForegroundResumed`）检测到权限后
  自动继续拉起安装器；`FileProvider`（authority `${applicationId}.fileprovider`，`res/xml/file_paths.xml` 暴露
  `files/updates`）给出 `content://` URI，`ACTION_VIEW` + `application/vnd.android.package-archive`，由系统弹出
  「Do you want to update this app?」确认框完成升级（应用内无法静默安装）。
- 失败提示：网络/HTTP 错误、manifest 非法、大小不符（`Download incomplete: file size mismatch`）、SHA-256 不符
  （`SHA-256 verification failed; the downloaded file was discarded`）、签名不符、安装器拉起失败等都会在更新页显示并给出 `RETRY`
  （`RETRY` 用当前已取得的 manifest 重试；若 manifest 本身就变了/错了，先点 `CHECK FOR UPDATES` 重新拉取）。
- 设置入口：Settings 页新增 `Check for updates`（`SettingsDesign.Request.StartUpdate` → `UpdateActivity`）；更新页显示
  当前版本/最新版本/更新说明/进度/状态，以及 `Check for updates on startup` 开关（写 `UiStore.autoCheckUpdate`）。
- 文案：`design` 模块 `values/strings.xml`（英文默认）与 `values-zh/strings.xml` 新增 `update_*`。

### 签名与密钥（仓库外，不入库）

- fork 专用 keystore：`C:\Users\gusiy\tools\mihomoexit-signing\mihomoexit-release.jks`（PKCS12，alias `mihomoexit`，
  证书 DN `CN=MihomoExit, OU=MihomoExit, O=MihomoExit, C=CN`，证书 SHA-256
  `36c772b820039607f174318197d06211842baeb0383260cbafc7da3ebe3c58cb`；密码只在本机同目录 `credentials.txt` 与 GitHub
  Secrets 里，均不在仓库内）。
- Gradle `signingConfigs.create("fork")`（`build.gradle.kts`）：读取环境变量
  `MIHOMOEXIT_KEYSTORE_PATH` / `MIHOMOEXIT_KEYSTORE_PASSWORD` / `MIHOMOEXIT_KEY_ALIAS` / `MIHOMOEXIT_KEY_PASSWORD`，或
  `local.properties` 的 `mihomoexit.signing.keystore` / `.password` / `.alias` / `.key.password`；存在时 **debug 与 release
  buildType 都用它签名**（否则 release 回退 `release`/`debug` 签名配置、debug 保持原 debug 签名）。**fork 签名与上游 debug
  签名不同**：已装旧 debug 签名版本的设备必须卸载重装（会清应用数据）。fork 签名内部 debug 变体与 release 变体证书相同，
  可互相覆盖升级（`adb install -r` 或应用内更新）。
- GitHub Secrets（已设置，`gh secret list` 可见）：`ANDROID_KEYSTORE_BASE64`（jks 的 base64）、`ANDROID_KEYSTORE_PASSWORD`、
  `ANDROID_KEY_ALIAS`、`ANDROID_KEY_PASSWORD`。CI 在 `Decode signing keystore` 步骤把 jks 解码到 `$RUNNER_TEMP`，job 结束
  `Clean up keystore`（`if: always()`）删除；repo 内无任何密钥/密码。

### CI 发布（`.github/workflows/android-build.yml`，release 变体）

- 触发：push `feat/exit-ip-picker` / `main`（PR 与 `workflow_dispatch` 只构建、不上传 Release），`permissions: contents: write`。
- 步骤：子模块 → JDK 21 → Go 1.26（MetaCubeX 构建 + GOROOT 补丁）→ CA → Android SDK → 解码 keystore（仅 push）→ 跑
  `:service:testAlphaDebugUnitTest :app:testAlphaDebugUnitTest` → `:app:assembleAlphaRelease -PbuildNumber=${github.run_number}`
  （release 变体：R8 + resource shrinking、非 debuggable、fork 签名 v1+v2+v3、4 ABI universal APK 约 132 MB）→
  `Verify release APK (signature v1+v2+v3, non-debuggable)`（仅 push）→ 生成 `release-assets/`。
- 校验（仅 push）：`apksigner verify --verbose --print-certs` 断言 v1/v2/v3 全 true、证书 SHA-256 为 fork 证书；
  `aapt2 dump badging` 断言**没有** `application-debuggable` 且 `versionName` 不含 `debug`；结果写 step summary。
- Release 资产：`mihomoexit-android-2.11.39-build.<run>.Alpha.apk`（4 ABI universal release）、`…apk.sha256`、
  `latest-android.json`（`versionCode`/`versionName` 同实际 badging、`variant: "release"`、`debuggable: false`、
  `apkUrl` 指向本 release 的资产、`sha256`/`size`、`signature: v1=… v2=… v3=… cert_sha256=…`、最近 15 条 `git log` 作
  `changelog`、`commit`/`runUrl`/`publishedAt`）；tag `android-v2.11.39-build.<run>`，标题
  `MihomoExit Android 2.11.39 build.<run>`；`gh release create … --latest`（非 prerelease、非 draft；已存在同 tag 时改为
  `gh release upload --clobber` + `gh release edit --latest`），发布后 `gh release view` 并断言 `releases/latest` 的 tag
  等于本次 tag。
- PR / `workflow_dispatch`：无 secrets，release 变体回退默认 debug keystore 签名，不跑 fork 签名校验、不生成资产、不发布
  （只跑单测 + 构建）。

## 改动清单

新增：

- `app/src/main/java/com/github/kr328/clash/update/UpdateManifest.kt`（manifest 解析/校验）、`UpdateLogic.kt`（版本比较、
  APK URL 推断、SHA-256、下载文件校验、状态机纯函数）、`UpdateInstaller.kt`（签名比对、未知来源权限、FileProvider+ACTION_VIEW）、
  `UpdateCenter.kt`（检查/下载/校验/安装编排）；`app/src/main/java/com/github/kr328/clash/UpdateActivity.kt`；
  `design/src/main/java/.../design/UpdateDesign.kt`、`design/src/main/res/layout/design_update.xml`；
  `app/src/main/res/xml/file_paths.xml`、`app/src/main/res/xml/network_security_config.xml`；
  `app/src/test/java/com/github/kr328/clash/update/UpdateLogicTest.kt`（9 个单测）
- `core/src/main/golang/native/config/exit_ip.go`：`ExitIpConfigMeta`、`LoadWithExtras`、克隆节点 + mixed listener 注入；
- `core/src/main/golang/native/{config,tunnel,proxy}.go`、`tunnel/proxies.go`、`proxy/http.go`：Go 侧导出函数与
  `QueryGroupStates`（所有组的 now + selectable）、`StartEphemeral/StopEphemeral`（复用/临时启动内核本地 HTTP 监听）；
- `core/src/main/cpp/main.c`、`core/src/main/java/.../core/bridge/Bridge.kt`、`core/src/main/java/.../core/Clash.kt`：
  JNI 封装 `nativeConfigMeta / nativeLoadWithExtras / nativeQuerySelectorStates / nativeStartHttpEphemeral / nativeStopHttpEphemeral`；
- `service/src/main/java/com/github/kr328/clash/service/exitip/`：
  - `ExitIpModels.kt`：共享模型（snapshot / job / pin / target / extras 等，kotlinx.serialization JSON）；
  - `ExitIpPure.kt`：纯函数（域名/IP 校验、目标归一化、超时/并发钳制、节点/策略组收集、默认节点解析、`mergeExitIpHosts`、
    pins JSON 读写、探测计划生成、`findPinUsers`/`evaluatePinActive`、响应分类 `classifyExitIpResponse`、错误分类、ipify 解析、汇总）；
  - `ExitIpDns.kt`：DNS 报文构造/解析（含压缩指针、A/NS/CNAME、DoH JSON）、UDP 轮询收集、出口池发现（transport 可注入）；
  - `ExitIpAndroidTransport.kt`：Android 运行时 transport（底层网络绑定、受保护 UDP、SSLSocket DoH、HTTP 响应解析）；
  - `ExitIpProber.kt`：经本地 HTTP 代理探测 URL/ipify、重定向、超时/错误分类；
  - `ExitIpPins.kt`、`ExitIpCoreLoader.kt`：pins 文件读写、共享重载锁与带 pins 的配置加载；
  - `ExitIpManager.kt`：扫描任务、取消、固定/取消固定（快照/恢复 Selector、失败回滚）、生效状态、快照组装；
- `service/src/test/java/com/github/kr328/clash/service/exitip/`：`ExitIpDnsTest.kt`（16）、`ExitIpPureTest.kt`（18）、
  `ExitIpProberTest.kt`（8，进程内假 HTTP 代理端到端测探测/分类/重定向/超时/ipify 校验）；
- `design/src/main/java/.../design/ExitIpDesign.kt`、`design/src/main/res/layout/{design_exit_ip,item_exit_ip_result,item_exit_ip_pin}.xml`；
- `app/src/main/java/.../ExitIpActivity.kt`；
- `docs/exit-ip-picker-android.md`、`README.upstream.md`（上游 README 原文）、`.github/workflows/android-build.yml`（已在 GitHub Actions 跑通，见「验证记录」）。

修改：

- `service/src/main/java/.../ClashManager.kt`、`remote/IClashManager.kt`：新增 5 个 exitIp binder 方法；
- `service/src/main/java/.../clash/module/ConfigurationModule.kt`：配置加载改为走 `ExitIpCoreLoader.loadProfileWithPins`
  （共享锁 + pins 合并；无 pins 时等同原来的 `Clash.load`）；
- `service/src/main/java/.../clash/module/TunModule.kt`、`TunService.kt`：记录活动 `VpnService` 以便 `protect` 兜底；
- `design/.../SettingsDesign.kt`、`design_settings.xml`、`app/.../SettingsActivity.kt`：设置页新增「出口 IP」入口；
- `design/src/main/res/values/strings.xml`（英文）、`values-zh/strings.xml`（简体中文）：新增 `exit_ip_*` 文案；应用名改为 `MihomoExit`；
- `app/src/main/AndroidManifest.xml`：注册 `ExitIpActivity`；
- `build.gradle.kts`：默认 `applicationId` 改为 `org.mihomoexit.android`，去掉 alpha/meta 的 `.alpha`/`.meta` `applicationIdSuffix`；
  新增 `local.properties` 可选键 `build.abis`（逗号分隔，默认仍 4 个 ABI；本地只编 `x86_64` 时用，不提交 local.properties）；
- `app/build.gradle.kts`、`design/build.gradle.kts`、`service/build.gradle.kts`：serialization 依赖、JUnit 测试依赖；
- `design/src/main/res/values-vi/strings.xml`：应用名同步为 `MihomoExit`；
- `README.md` 重写（上游原文另存 `README.upstream.md`）。

第二轮（协调者 UAT 后）修改：

- **品牌泄漏**：`service` 与 `design` 各语言 `strings.xml` 里的 `clash_meta_for_android` 全部改为 `MihomoExit`
  （service 7 个、design 8 个 strings 文件）。该 string 用于 `ClashService`/`TunService` 的 `android:label`（即首次开启 VPN 时
  系统授权弹窗里的应用名）、`FilesProvider` 根标题、`Picker` 虚拟根名称和 `HelpDesign` 标题，改后这些用户可见位置都显示 `MihomoExit`；
- **结果与当前节点不同步**：`ExitIpDesign` 在节点下拉切换时立即重新渲染结果与汇总（之前只在收到新 snapshot 时渲染，切节点后
  旧结果会一直留在页面上）；新增纯函数 `exitIpJobMatchesNode(job, selectedNode)`，只有 `job.node == 当前选中节点` 时才显示
  该次扫描的 Done 汇总、结果行与 PIN 按钮，否则清空并把结果区提示改为「结果按节点区分。请扫描当前选中的节点。」；切回原节点时
  若 job 仍属于该节点会重新显示其结果。固定的目标域名始终是 job 自己的 `job.host`，不会 pin 错域名（本次沿用这一行为）；
- **服务未运行时固定状态文案**：`ExitIpSnapshot` 增加 `kernelLoaded`，由 `isExitIpKernelLoaded(profileGroupNames, runtimeGroupNames)`
  判定（要求 profile 里定义的组至少有一个出现在运行内核中——空配置默认内核也自带 `GLOBAL` 组，不能只看「有没有组」）；
  UI 用 `exitIpPinDisplay(active, kernelLoaded)` 区分三态：`Active` / `Inactive` / `Unverified`（内核已加载但无策略组解析到
  该域名）/ `UnverifiedKernelStopped`（冷启动、服务未运行，组选中状态未知），后者显示
  「未校验 · 内核未运行（启动服务/VPN 后校验）」；
- 新增单测 `scanResultsBelongToTheScannedNodeOnly`、`pinDisplayDistinguishesStoppedKernelFromUnusedDomain`、
  `kernelLoadedRequiresProfileGroupsNotJustDefaultGlobal`（共 3 个，单测总数 42）。

第三轮（应用内自动更新）修改：

- `build.gradle.kts`：`baseVersionName/baseVersionCode` + `buildNumber`（`-PbuildNumber` → `local.properties build.number` → 0）
  计算 `versionCode/versionName`，`archivesBaseName = mihomoexit-<versionName>`；`signingConfigs.create("fork")`（env /
  local.properties，见上「签名与密钥」），debug buildType 有 fork 配置时用它；`BuildConfig.UPDATE_MANIFEST_URL`
  （`-PupdateManifestUrl` → `local.properties update.manifest.url` → GitHub latest 资产 URL）、`BASE_VERSION_CODE`、`BUILD_NUMBER`；
- `app/build.gradle.kts`：`id("kotlinx-serialization")`（manifest 解析）；`testImplementation(junit)`；
- `app/src/main/AndroidManifest.xml`：`REQUEST_INSTALL_PACKAGES`、`UpdateActivity`、`FileProvider`（`${applicationId}.fileprovider`
  + `res/xml/file_paths.xml`；`networkSecurityConfig` 引用 `res/xml/network_security_config.xml`）；
- `MainActivity.kt`：`Event.ActivityStart` 后启动一次 `autoCheckForUpdates()`（打开更新对话框）；
- `SettingsActivity.kt`、`SettingsDesign.kt`、`design_settings.xml`：设置页新增 `Check for updates` 入口；
- `UiStore.kt`：`autoCheckUpdate`（默认 true）、`autoCheckUpdateLast`；
- `design` `values/strings.xml`、`values-zh/strings.xml`：新增 `update_*` 文案；
- `.github/workflows/android-build.yml`：见上「CI 发布」（fork 签名、`-PbuildNumber`、单测、生成资产、`gh release --latest`）。

## 构建与运行（Android）

工具链（本机实测使用的版本）：

- JDK 21（Adoptium Temurin 21.0.13.1+2；**必须是 JDK 21**，不是 17/25）；
- Go 1.26.12（Windows amd64 zip；官方版，不套 CI 的 MetaCubeX GOROOT 补丁，见已知限制）；
- Android SDK：`platforms;android-35`、`build-tools;35.0.0`、`ndk;29.0.14206865`、`cmake;3.22.1`
  （本机 SDK 在 `%LOCALAPPDATA%\Android\Sdk`）；
- Gradle wrapper 8.10.2（随仓库）。

```powershell
# 1. 初始化子模块（mihomo 内核）
git submodule update --init --recursive

# 2. local.properties（不提交）
#    sdk.dir=C\:\\Users\\<you>\\AppData\\Local\\Android\\Sdk
#    build.abis=x86_64            # 可选：只编模拟器 ABI；不写则默认 4 个 ABI

# 3. 环境变量
$env:JAVA_HOME = "C:\path\to\jdk-21"
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
$env:Path = "$env:JAVA_HOME\bin;C:\path\to\go\bin;$env:Path"
$env:GOPROXY = "https://goproxy.cn,direct"   # 国内网络建议；Go 依赖来自 mihomo 的 go.mod
$env:GOSUMDB = "sum.golang.google.cn"
$env:GOTOOLCHAIN = "local"

# 4. 单元测试（Kotlin 纯逻辑，JVM 上跑，不需要模拟器）
.\gradlew.bat :service:testAlphaDebugUnitTest

# 5. 构建 debug APK
#    app:downloadGeoFiles 默认会从 GitHub 下载 4 个 geo 数据文件；本机先把 Clash Party 的
#    geoip.metadb / geosite.dat / ASN.mmdb / BundleMRS.7z 复制到 app/src/main/assets/（该目录已在 .gitignore）
#    后可用 -x downloadGeoFiles 跳过下载；不加 -x 也可以（CI 用这种方式）。
.\gradlew.bat :app:assembleAlphaDebug -x downloadGeoFiles
```

产物（`build.abis=x86_64` 时）：

- `app/build/outputs/apk/alpha/debug/cmfa-2.11.39-alpha-x86_64-debug.apk`（debug 签名，可 `adb install -r`）
- `app/build/outputs/apk/alpha/debug/cmfa-2.11.39-alpha-universal-debug.apk`（相同内容，单 ABI 时 universal 与分 ABI 一致）

应用身份：`applicationId = org.mihomoexit.android`；默认启动 Activity 为
`org.mihomoexit.android/com.github.kr328.clash.MainActivityAlias`（别名指向 `MainActivity`）；应用显示名 `MihomoExit`；
可与 CMFA / Clash Meta（`com.github.metacubex.clash*`）并存。

### 模拟器与测试 profile

```powershell
$adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
& "$env:LOCALAPPDATA\Android\Sdk\emulator\emulator.exe" -avd test35 -no-window -no-audio -no-snapshot-save
& $adb install -r app\build\outputs\apk\alpha\debug\cmfa-2.11.39-alpha-x86_64-debug.apk
& $adb shell am start -n org.mihomoexit.android/com.github.kr328.clash.MainActivityAlias
```

测试 profile 不随仓库提交。实测做法（**只读**复制本机 Clash Party 的订阅 profile，不含任何订阅 URL/token 入库）：

1. 把 `%APPDATA%\mihomo-party\profiles\<某订阅>.yaml` 复制到临时目录（例如
   `C:\Users\gusiy\AppData\Local\Temp\opencode\exitip-e2e\`），在临时目录起一个仅监听 `127.0.0.1` 的 HTTP 服务
   （`serve2.py 18080` 或 `python -m http.server 18080 --bind 127.0.0.1`）；模拟器内通过 `http://10.0.2.2:18080/<file>` 访问。
2. 应用内导入：`New Profile → URL`，或用 deep link：
   ```powershell
   & $adb shell "am start -a android.intent.action.VIEW -d 'clash://install-config?url=http%3A%2F%2F10.0.2.2%3A18080%2Ftrimmed2.yaml&name=mihomoexit-e2e' -p org.mihomoexit.android"
   ```
   打开 Properties 页后点右上角「Save」完成导入；然后到 `Profile` 列表点一下该订阅把它设为 Active。
3. 本次 E2E 用的是从原订阅裁剪出的 `trimmed2.yaml`（约 6 KB：保留 10 个 alidns-vip 轮询域名的真实节点，其中第一个是
   `🇲🇾马来-A(通用)`，`hosts` 保留原有 `dns.alidns.com` / `doh.pub` 两条；策略组只留一个 `select` 主组，默认选中 `🇲🇾马来-A(通用)`）。
   裁剪原因见已知限制「大 profile URL 导入」；未裁剪的 65 KB 原订阅同样保留了副本用于测试但未能通过 URL 导入。
4. 原订阅也可以用 `File` 类型在应用内从文件选择器导入（`Browse Files` 打开的是应用内部文件视图，需要先把文件放进
   `/sdcard/Download` 再用系统文件选择器选择；本次未走这条路径）。

## 测试（Kotlin 单测，JVM）

覆盖点：

- **DNS 报文/出口池**（`ExitIpDnsTest`）：A 查询报文逐字节比对、压缩指针解析、A/NS/CNAME 解析、截断报错、DoH JSON 解析
  （数字/字符串类型、去重、非法 IP 过滤）、DOH URL 构造、UDP 轮询（轮询 NS、失败 3 次跳过、stagnant 提前结束、总超时、
  stop 标志）、`discoverExitIpPool`（DoH 引导 + UDP 收集、UDP 失败时 DoH 递归补充、stop 标志）。
- **响应分类顺序**（`ExitIpPureTest` + `ExitIpProberTest`）：banned（200 + 封禁关键词，优先于 ok，也优先于 403）→ blocked
  （403/429、`cf-mitigated: challenge`、503 + cloudflare、挑战页关键词）→ ok → failed；超时/连接失败异常分类；
  重定向跟随；经本地 HTTP 代理的完整探测（进程内假代理，含 ipify 校验一致/不一致、纯文本 ipify）。
- **配置与 pin 合并**（`ExitIpPureTest`）：`mergeExitIpHosts` 保留原有 hosts、同名（含大小写/尾点）被 pin 覆盖、
  非法 host/ip 忽略、不修改入参；pins JSON 读写与非法条目过滤；`buildExitIpProbePlan` 克隆名冲突避让与 listener 映射；
  `findPinUsers` 直选/嵌套组解析；`evaluatePinActive` 三态。
- **其它纯逻辑**：目标归一化（E-Hentai 预设 / 自定义 / 非法 URL 回退 / 关键词清洗）、超时与并发钳制、默认节点解析（含环保护）、
  任务汇总。

## 验证记录（2026-12-27，本机 Windows + AVD test35）

工具链：Temurin JDK 21.0.13.1+2（`C:\Users\gusiy\tools\jdk21`）、Go 1.26.12 windows/amd64（`C:\Users\gusiy\tools\go126`）、
Android SDK `platforms;android-35` / `build-tools;35.0.0` / `ndk;29.0.14206865` / `cmake;3.22.1`、Gradle 8.10.2。
`local.properties`：`sdk.dir=...`、`build.abis=x86_64`（未提交）。本机只编译了 **x86_64**。

| 检查 | 命令 | 退出码 | 关键输出 |
| --- | --- | --- | --- |
| Kotlin 单测 | `.\gradlew.bat --console=plain :service:testAlphaDebugUnitTest` | 0 | `BUILD SUCCESSFUL`；42 个用例全部通过（`ExitIpDnsTest` 16、`ExitIpPureTest` 18、`ExitIpProberTest` 8），0 failed / 0 skipped |
| 构建 debug APK | `.\gradlew.bat --console=plain :app:assembleAlphaDebug -x downloadGeoFiles` | 0 | `BUILD SUCCESSFUL in 3m 27s`；`151 actionable tasks`；`externalGolangBuildAlphaDebugX8664`（mihomo Go 内核）、`configureCMakeDebug[x86_64]`、`buildCMakeDebug[x86_64]`、`packageAlphaDebug` 全部成功 |
| 安装 APK | `adb -s emulator-5554 install -r app\build\outputs\apk\alpha\debug\cmfa-2.11.39-alpha-x86_64-debug.apk` | 0 | `Success`；`pm list packages` 出现 `package:org.mihomoexit.android`；默认启动 Activity `org.mihomoexit.android/com.github.kr328.clash.MainActivityAlias` |
| 应用标题 | 启动后 uiautomator dump | — | 主界面标题 `MihomoExit`；Settings 页出现 `Exit IP` 入口；Exit IP 页各控件渲染正常 |
| profile 导入 | deep link + 点 Save（`trimmed2.yaml`，6 KB） | — | `files/imported/<uuid>` 生成；Profile 列表点击后主界面显示 `mihomoexit-e2e Activated` |
| E2E 扫描（E-Hentai，**仅此 1 次**） | Exit IP 页 → `SCAN EXIT IPS`（默认目标 E-Hentai，默认节点 `🇲🇾马来-A(通用)`，超时 8、并发 8） | — | 约 3 秒完成：`Done: ok 2 · rate-limited 5 · blocked 0 · timeout 0 · failed 0`；池 7 个 IP：`172.197.203.152`(OK, 1155ms)、`172.197.201.219`(限流, 950ms, ban 22h58m)、`35.73.65.230`(限流, 778ms, 23h8m)、`18.176.231.115`(限流, 736ms, 3h20m)、`35.73.194.226`(限流, 2011ms, 3h14m)、`48.198.72.225`(限流, 1121ms, 23h4m)、`52.198.161.122`(OK, 862ms)；7 个 IP 的 ipify 出口校验全部 `✓ 出口 IP 一致` |
| 自定义目标扫描（不碰 e-hentai） | 目标选 `Custom URL`，URL `https://api.ipify.org?format=json`，正常关键词 `ip`，扫描 | — | `Done: ok 7 · rate-limited 0 · blocked 0 · timeout 0 · failed 0`，7/7 出口校验一致；logcat 可见 `[TCP] 127.0.0.1:<port> --> api.ipify.org:443 using __exit_ip_<i>`（每个克隆节点一个本地端口） |
| 固定 | 结果表第 1 行列 `52.198.161.122` 点 `PIN` | — | `files/clash/exit-ip-pins.json` 写入 `{"pins":{"hkv6c....demo-chat-airport.com":"52.198.161.122"}}`；该行按钮变为 `PINNED`；固定状态显示 `52.198.161.122` 与 `Active · egress 52.198.161.122 · Used by: 🚀 节点选择`；logcat：`[TCP] 127.0.0.1:39590 --> api.ipify.org:443 match Match using 🚀 节点选择[🇲🇾马来-A(通用)]`（重载后 Selector 已恢复，出口经内核本地端口校验等于固定 IP） |
| 取消固定 | 固定项点 `UNPIN` | — | `exit-ip-pins.json` 变为 `{"pins":{}}`；页面显示 `No exit IP pinned yet.`；结果表仍在、PIN 按钮恢复可点、当前节点仍为 `🇲🇾马来-A(通用)` |
| 连接配置保留 | 读取现有 Clash Party profile 的 `hosts` 条目 | — | 裁剪 profile 自带 `hosts: {dns.alidns.com, doh.pub}`；固定/取消固定后节点加载与探测正常（合并逻辑单测覆盖保留原有条目） |
| GitHub Actions CI | 推送 `feat/exit-ip-picker` 自动触发 `.github/workflows/android-build.yml`：首轮 `3176300c` run `51993087613`、`81c21899` run `51994730529`、UAT 修复 `2ff0f742` run `51997107240` | — | 三次均 **success**（最近一次 `51997107240`：2026-12-26T19:38:50Z，42 个 Kotlin 单测、`app:assembleAlphaDebug` 构建、上传 `mihomoexit-android-debug` artifact 全部成功）：Checkout+子模块、JDK 21、Gradle、Go 1.26（MetaCubeX 构建 + GOROOT 补丁）、CA、Android SDK 组件（platform-35 / build-tools 35.0.0 / ndk 29.0.14206865 / cmake 3.22.1）、`./gradlew --no-daemon :service:testAlphaDebugUnitTest`、`./gradlew --no-daemon :app:assembleAlphaDebug`、上传 artifact；CI 未设置 `build.abis`，因此顺带验证了 4 个 ABI 的 Go/CMake 编译（arm64-v8a、armeabi-v7a、x86、x86_64） |

### 协调者 UAT（Orca / AVD test35，用户视角手动）与第二轮修复验证

协调者按真实用户操作在 AVD `test35` 上手动复验并整体通过：

- Settings → Exit IP 入口、页面布局正常；
- Custom URL 扫描（`https://api.ipify.org?format=json`）在 **VPN 关闭** 与 **VPN 开启** 两种状态下均 `Done: ok 7`、7 个出口校验一致；
- PIN 后固定状态 `Active · egress <IP>` 且 pins 文件正确；force-stop 冷重启后 pin 保留，随后启动 VPN 恢复 `Active`；
- 单个 UNPIN、UNPIN ALL、节点下拉切换均正常；UNPIN ALL 后 `exit-ip-pins.json` 为 `{"pins":{}}`；
- 发现两点需修：① 首次开启 VPN 的系统授权弹窗仍显示 `Clash Meta for Android`（service label 用了 `clash_meta_for_android`）；
  ② 切换节点下拉后 Results 仍显示上一个节点的结果（点旧结果的 PIN 实际 pin 的仍是旧域名，但界面误导），
  以及冷启动未起 VPN 时固定项显示 `Unverified · no selector uses this domain now` 易误解。以上均已在第二轮修复（见「改动清单」）。

第二轮修复后的验证（2026-12-27，最终 APK；提交 `2ff0f742`，CI run `51997107240` success）：

- 单测 + 构建：`.\gradlew.bat --console=plain :service:testAlphaDebugUnitTest :app:assembleAlphaDebug -x downloadGeoFiles` → 退出码 0，
  `BUILD SUCCESSFUL`；42 个单测全部通过；APK `app/build/outputs/apk/alpha/debug/cmfa-2.11.39-alpha-x86_64-debug.apk`，
  91,618,265 字节，SHA-256 `2D7C5E318E35EB1271706135AD8A28212BF342DD1CDD9DD6C4F5B6995011E4D6`。
- 品牌：`aapt2 dump resources <apk>` 中 `string/clash_meta_for_android`（default 与 zh）= `MihomoExit`；`service` manifest 的
  ClashService/TunService label 仍引用该 string，因此 VPN 授权弹窗/服务标签显示 `MihomoExit`；`FilesProvider`/`Picker`/`HelpDesign`
  读取同一 string，一并生效（已在代码中确认引用同一资源）。
- 节点切换（设备实测，自定义目标 `api.ipify.org?format=json` 扫描 `Done: ok 7` 后）：
  - 下拉切到 `🇯🇵日本-A(通用)`：Node/Domain 更新为 `jp.539bb8de-...demo-chat-airport.com`，Done 汇总消失，结果区显示
    `Results are per node. Scan the selected node to see its exit IPs.`，旧 IP 行与 PIN 按钮全部不再出现；
  - 切回 `🇲🇾马来-A(通用)`：Done `ok 7` 与 7 行结果（含 PIN 按钮）重新出现。
  - 说明：修复前 `ExitIpDesign` 仅在收到新 snapshot 时重绘，切节点只更新了 hint/按钮，故旧结果一直留在页面上；现切换回调里
    直接用 `exitIpJobMatchesNode(job, selectedNode)` 重绘汇总与结果。
- 服务未运行时的固定状态（设备实测）：固定 `48.198.72.225` 后 force-stop 再启动（未起 VPN/服务）→ 固定项显示
  `Unverified · core not running (start service/VPN to verify)`；随后点主界面卡片启动 VPN → 同一固定项变为
  `Active · egress 48.198.72.225 · Used by: 🚀 节点选择`；取消固定后 pins 为 `{"pins":{}}`，停止 VPN 后主界面回到 `Stopped`。
  收尾：force-stop、`adb shell sync`、`adb emu kill`（保留 AVD 数据：profile Active、config.yaml 6189 字节、pins 空）。
- 未在设备上验证（见已知限制）：取消扫描按钮的端到端流程（实现里 `cancelRequested` 在 DNS 收集、端口等待、并发探测各阶段都会检查，
  扫描收尾在 `NonCancellable` finally 里恢复原配置并释放锁，但设备上扫描仅 ~1–3 秒，自动化没有稳定命中「扫描中」窗口去点取消）；
  E-Hentai 目标在 VPN 开启下的扫描（E-Hentai 仅 VPN 关闭下做过 1 次；VPN 开启下验证的是自定义目标）；
  「未生效」状态在设备上的展示；其它语言/深色主题截图；真实手机、arm64 与 32 位运行。

代码审查后的修复（已重新跑单测 39/39 通过并重建 APK，且在模拟器上重新验证了自定义目标扫描 → 固定 → 生效 → 取消固定）：

- Go 克隆节点改为递归深拷贝（`deepCopyValue`），不再与原始节点共享嵌套 map/slice；
- `LoadWithExtras` 增加 `mergeHosts`：当 Kotlin 侧读取生效 `hosts` 摘要失败（`configMeta == null`）时，由 Go 把 pins 合并进现有
  `hosts`，不再静默丢弃固定；
- 固定/取消固定重载失败的回滚分支补上 Selector 恢复与缓存清理，并保留原始异常信息；无活动配置时取消固定会 `Clash.reset()`
  清掉内核内存里残留的旧 hosts；
- 取消扫描时已完成的探测结果也会写回结果表/`done` 计数；
- 出口校验复用 `TunModule` 的系统代理监听时使用该监听的真实绑定地址（`127.x.y.z` 而非固定 `127.0.0.1`），修复 VPN + 系统代理
  开启时端口不可达的问题（该分支未在设备上开启 VPN 验证）；
- 自定义目标 URL 为空/非法时在 UI 直接提示，不再静默回退到 E-Hentai 预设；
- 未采纳的审查意见：探测阶段仍持有共享 reload 锁（按设计：扫描期间配置重载「安全排队」，避免探测配置被覆盖），
  固定状态在「使用中但出口校验失败」时显示「未生效」（与 Windows 版一致：失败≠未校验）。

### 应用内自动更新（第三轮）验证记录

- 单测：`.\gradlew.bat --console=plain :service:testAlphaDebugUnitTest :app:testAlphaDebugUnitTest -x downloadGeoFiles` →
  `BUILD SUCCESSFUL`，退出码 0；**51 个用例全部通过**（`service` 42 + `app` 9：`ExitIpDnsTest` 16、`ExitIpPureTest` 18、
  `ExitIpProberTest` 8、`UpdateLogicTest` 9），0 failed / 0 skipped。
- E2E 用的本地构建（`-PupdateManifestUrl=http://10.0.2.2:18080/latest-android.json`，fork 签名）：
  - `-PbuildNumber=1` → `old.apk`，`aapt2 dump badging`：`versionCode='211040' versionName='2.11.39-build.1.Alpha.debug'`；
  - `-PbuildNumber=2` → `mihomoexit-android-2.11.39-build.2.apk`，`versionCode='211041' versionName='2.11.39-build.2.Alpha.debug'`，
    62,082,054 字节，SHA-256 `7c0b2e20f7ce58d9b73d7c121fe95c1e90a6443e884b7c1d46d6a8dbc2b0a6ef`；
  - `apksigner verify --print-certs` 两个 APK 均为 `SHA-256 digest: 36c772b820039607f174318197d06211842baeb0383260cbafc7da3ebe3c58cb`。
- E2E 更新源（`C:\Users\gusiy\AppData\Local\Temp\opencode\update-e2e\`，未入库）：目录内 `serve2.py 18080`（仅监听
  `127.0.0.1`）提供 APK 与 `latest-android.json`；`latest-android.bad.json` 的 `sha256` 为 64 个 `0`（校验失败路径），
  `latest-android.good.json` 是真实 `size`/`sha256`/`apkUrl`（`http://10.0.2.2:18080/mihomoexit-android-2.11.39-build.2.apk`）。
- AVD `test35` 设备实测（`adb uninstall` 清掉旧 debug 签名版本后全新安装 `old.apk`）：
  1. 启动 → 允许通知 → 自动检查弹出 **`Update available: 2.11.39-build.2.Alpha.debug`**（正文 changelog、按钮 `LATER`/`UPDATE`）
     ——首次在 build.1 上运行时**没有**弹窗：`shared_prefs/ui.xml` 已写入 `auto_check_update_last` 但状态为 `CheckFailed`，
     原因是启动自动检查在主线程直接调 `UpdateCenter.checkNow`（网络）抛 `NetworkOnMainThreadException` 且被吞掉；修复为
     `checkNow = withContext(Dispatchers.IO) { … }`（提交 `bbc4b074`）后重新构建 build.1/build.2，弹窗正常。
  2. `LATER` → deep link 导入 `trimmed2.yaml` → `Save` → Profile 列表点选 → 主界面 `mihomoexit-e2e Activated` → 启动 VPN
     （系统 `Connection request` → `OK`）→ `Running`。
  3. Settings → Exit IP → 目标 `Custom URL`、URL `https://api.ipify.org?format=json`、正常关键词 `ip` → `SCAN EXIT IPS` →
     `Done: ok 8 · rate-limited 0 · blocked 0 · timeout 0 · failed 0`；第 1 行 `48.198.72.124` 点 `PIN` →
     `files/clash/exit-ip-pins.json` = `{"pins":{"hkv6c.de180997-0810-4174-8f14-eb8d79d47a0c.cbdd6b7e.demo-chat-airport.com":"48.198.72.124"}}`，
     固定项 `Active · egress 48.198.72.124 · Used by: 🚀 节点选择`。**未使用 e-hentai 目标**（本轮 0 次）。
  4. Settings → `Check for updates`：`Current version: 2.11.39-build.1.Alpha.debug (211040)`、`Latest version:
     2.11.39-build.2.Alpha.debug (211041)`、`New version 2.11.39-build.2.Alpha.debug is available`、`What's new` 与 changelog、
     `DOWNLOAD & INSTALL`；`Check for updates on startup` 开关默认 `checked=true`，关掉后 `ui.xml` 写入
     `auto_check_update=false`，再打开恢复 `true`。
  5. 校验失败路径：`latest-android.json` = bad → `DOWNLOAD & INSTALL` → `SHA-256 verification failed; the downloaded file was
     discarded`，`files/updates` 为空（无 `.part`/apk 残留），按钮变为 `CHECK FOR UPDATES` / `RETRY`。
  6. 正常更新：换成 good manifest → `CHECK FOR UPDATES` → `DOWNLOAD & INSTALL` → `Allow Install unknown apps for
     MihomoExit, then come back to continue.` + `ALLOW INSTALLATION`（首次未知来源），`files/updates/` 出现校验通过后的
     `mihomoexit-android-2.11.39-build.2.apk`（62,082,054 字节）。
  7. 点 `ALLOW INSTALLATION` → 系统 `Install unknown apps`（应用 MihomoExit）页 → 打开 `Allow from this source` → 返回
     `UpdateActivity` 自动继续 → 系统弹 `Do you want to update this app?`（`CANCEL` / `UPDATE`）→ `UPDATE` → 系统 `App installed.`
     （`DONE` / `OPEN`）。
  8. `adb shell dumpsys package org.mihomoexit.android` → `versionCode=211041`、`versionName=2.11.39-build.2.Alpha.debug`、
     `lastUpdateTime=2026-12-27 14:08:04`。
  9. `OPEN` → 主界面 `mihomoexit-e2e Activated`（profile 保留）、`files/clash/exit-ip-pins.json` 仍为
     `48.198.72.124`、`files/imported/<uuid>/` 保留；更新页 `Current version: 2.11.39-build.2.Alpha.debug (211041)` /
     `You are on the latest version`；Exit IP 页固定项先显示 `Unverified · core not running (start service/VPN to verify)`，
     启动 VPN 后恢复 `Active · egress 48.198.72.124 · Used by: 🚀 节点选择`。
  10. 其它实际观察到的失败文案：manifest 的 `size` 与服务器 APK 不一致时 `Download incomplete: file size mismatch`；另外
      偶发 `Download failed: unexpected end of stream`（本轮出现 2 次，点 `RETRY` 后成功）。后者排查结论（第四轮）：不是应用
      逻辑问题——本地测试服务 `serve2.py` 在 `sendall(62 MB)` 后立刻 `shutdown+close`，经模拟器 SLIRP 转发时连接关闭与剩余数据
      竞态导致客户端提前 EOF；模拟器内用 `toybox nc … | wc -c` 直接下载得到完整 62,084,217 字节，把测试服务改为发送后
      `sleep(3)` 再关闭（`serve3.py`）后应用首次下载即成功。真实 GitHub CDN 的下载不受该本地测试服务行为影响（未在设备上直连
      验证）。以上失败均不残留文件、不触发安装，可重试；`RETRY` 复用已取得的 manifest，若 manifest 本身变了需先
      `CHECK FOR UPDATES`。
  11. 截图（临时目录 `update-e2e\shots\`）：`01-exitip-pinned-active-after-update.png`、`02-update-page-current-build2.png`。
- 未在设备上验证：取消下载的 UI 路径（状态机 `Cancelled` 由单测覆盖）；签名不符分支（`SignatureMismatch` 由单测覆盖状态机，
  设备上未构造不同签名 APK）；Android 8 以下免授权的安装路径；真机 / arm64；设备直连 GitHub Release 资产下载（本机直连
  github.com 不可达，Release 资产经本机代理单独校验，设备上走本地 HTTP 更新源）。

### CI Release 验证记录

- 提交 `b873459e`（feat: in-app auto update）→ run `52118510176`：`Decode signing keystore`、`Kotlin unit tests`（51 个）、
  `Build debug APK (fork-signed, 4 ABIs)`（约 7 分钟）、`Prepare release assets`、`Publish GitHub Release` 的 `gh release create`
  均成功，Release **`android-v2.11.39-build.5`** 已发布（3 个资产：`mihomoexit-android-2.11.39-build.5.apk` 150,573,815 字节、
  `.apk.sha256`、`latest-android.json`；draft/prerelease=false，`--latest`）；但 job 最后一步 `gh release view … --json
  tagName,isLatest,…` 报 `Unknown JSON field: "isLatest"` 导致该 run 标记 failure。**修复**（`bbc4b074`）：发布后的校验改为
  `gh release view --json tagName,isDraft,isPrerelease,url,assets` + `gh api repos/…/releases/latest --jq .tag_name` 断言等于本次 tag。
- 提交 `bbc4b074` → run `52120608707`：attempt 1 在 `Kotlin unit tests` 阶段因外部仓库瞬时错误失败
  （`raw.githubusercontent.com/MetaCubeX/maven-backup/…/kaidl-1.15.jar` HTTP 503 `Backend.max_conn reached`，与改动无关），
  `gh run rerun --failed` 后 attempt 2 **success**（约 10 分钟）：单测 51 通过 → 4 ABI fork 签名 APK → Release
  **`android-v2.11.39-build.6`**（`versionCode 211045`、`versionName 2.11.39-build.6.Alpha.debug`、APK 150,574,343 字节、
  `sha256 77161c75…c497efb`、`latest-android.json` 1838 字节）。`gh release list` 中 build.6 为 `Latest`，build.5 保留为旧
  release（tag 未冲突）；`gh api …/releases/latest` = `android-v2.11.39-build.6`；经本机代理从
  `releases/latest/download/latest-android.json` 取回的 JSON 中 `apkUrl`/`size`/`sha256` 与 Release 资产一致，`.apk.sha256` 内容相同。
- 每次 push 产生的新 run 使用新的 `github.run_number` 作 tag 后缀与 `versionCode` 增量（build.5=211044、build.6=211045、
  build.7=211046、build.8=211047），已发布 tag 不会被复用（若同 tag 已存在，workflow 走 `gh release upload --clobber` +
  `gh release edit --latest` 分支）。
- 提交 `ce9f3100`（docs）→ run `52122264183` success → Release **`android-v2.11.39-build.7`**（`Latest`）；提交 `977910c0`
  （第四轮审查修复）→ run `52123723826` success → Release **`android-v2.11.39-build.8`**（`versionCode 211047`、
  `2.11.39-build.8.Alpha.debug`，APK 150,576,404 字节、`sha256 d21399a7…92e40a`，三资产齐全、draft/prerelease=false、
  `Latest`，`gh api …/releases/latest` = `android-v2.11.39-build.8`，`latest-android.json` 中 `sha256`/`size` 与资产 digest 及
  `.apk.sha256` 一致）；build.5/6/7 均保留。四次连续 push 的 Release 都没有 tag 冲突，`latest` 始终指向最新一次。
- `workflow_dispatch` 与 PR 只构建并上传 artifact、不发布 Release（`Publish GitHub Release` 仅在 push 时运行）。

### 独立审查与第四轮修复（`977910c0`）

独立审查（reviewer）指出以下问题，均已修复并重新验证：

1. **PR 构建因签名 secrets 不可用而失败**（major）：`Decode signing keystore` 步骤加 `if: github.event_name == 'push'`；
   PR/`workflow_dispatch` 的构建因为 `MIHOMOEXIT_KEYSTORE_PATH` 指向不存在的文件，Gradle 自动回退默认 debug 签名
   （`queryForkSigning()` 返回 null），只有 push 才用 fork 签名发布 Release。
2. **安装前只比对签名证书，未校验包名/版本**（major）：`UpdateInstaller.signatureMatches` 增加
   `archive.packageName == context.packageName`；新增 `UpdateInstaller.archiveVersionCode()`，`installDownloaded` 要求待装 APK
   的 `versionCode` 等于 manifest 的 `versionCode`，否则按签名不符处理（`SignatureMismatch`）。
3. **下载无硬上限**（major）：`MAX_APK_BYTES = 300 MB`；`manifest.size > 0` 时 `Content-Length` 与声明不符直接失败，
   写入过程中 `written > 声明大小` 或 `> 300 MB` 立即中止（`DownloadTooLargeException` → `SizeMismatch`，删除 `.part`）。
4. **安装流程可重入**（minor）：`installDownloaded` 用 `AtomicBoolean` 互斥，双击/`onForegroundResumed` 竞态不会重复拉起系统
   安装器。
5. **重新检查会丢掉已校验的 APK**（minor）：`checkNow` 在同一 manifest（同 `versionCode`+`sha256`）且本地文件大小仍匹配时，
   通过 `UpdateLogic.canReuseVerifiedApk` 复用已校验 APK 并恢复 `ReadyToInstall`，无需重复下载。
6. **自动检查节流时间戳与残留 `.part`**（minor）：`auto_check_update_last` 改为仅在检查完成（拿到 manifest、非 `Failed`）后写入，
   启动时网络失败不会导致 30 分钟内不再自动检查；`UpdateCenter.init()` 首次初始化时清理进程被杀留下的 `*.part`。
7. 新增单测 `reusesVerifiedApkOnlyWhenManifestAndFileStillMatch`（`UpdateLogicTest` 10 个，总单测 **52** 个）。

第四轮本地验证：

- `.\gradlew.bat --console=plain :service:testAlphaDebugUnitTest :app:testAlphaDebugUnitTest :app:assembleAlphaDebug "-PbuildNumber=3" "-PupdateManifestUrl=http://10.0.2.2:18080/latest-android.json" -x downloadGeoFiles`
  → `BUILD SUCCESSFUL`，退出码 0；单测 52 个全部通过（`UpdateLogicTest` 10 个，0 failed / 0 skipped）。
- 本地 build.3（含全部第四轮修复）：`versionCode='211042'`、`versionName='2.11.39-build.3.Alpha.debug'`，62,084,124 字节，
  SHA-256 `bc0cd26f384f1f7b7849cae077b4fb1e57f40db29defb0506399e71cefee500a`，fork 签名。
- AVD `test35` 第二轮 E2E（从 AVD 里已装的 build.2/211041 直接升到 build.3/211042，保留第一轮的数据）：
  1. 启动 `MainActivityAlias`（距上次检查 >30 分钟）→ 弹出 `Update available: 2.11.39-build.3.Alpha.debug`（`LATER`/`UPDATE`），
     `ui.xml` 的 `auto_check_update_last` 已更新；`UPDATE` 进入更新页：`Current version: 2.11.39-build.2.Alpha.debug (211041)` /
     `Latest version: 2.11.39-build.3.Alpha.debug (211042)` / `New version … is available` + changelog。
  2. `DOWNLOAD & INSTALL`（此前已授予「允许安装未知应用」，不再出现权限引导）→ 下载 + 校验 + 包名/版本/签名检查通过 →
     系统直接弹 `Do you want to update this app?`（`CANCEL`/`UPDATE`）→ `UPDATE` → `App installed.`（`DONE`/`OPEN`）。
     （首次点击因本地 `serve2.py` 立即关闭连接报 `Download failed: unexpected end of stream`，换 `serve3.py` 后 `RETRY` 一次成功，
     见上第 10 条排查。）
  3. `dumpsys package` → `versionCode=211042`、`versionName=2.11.39-build.3.Alpha.debug`、`lastUpdateTime=2026-12-27 14:40:41`。
  4. `OPEN` → 主界面 `mihomoexit-e2e Activated`；`files/clash/exit-ip-pins.json` 仍为 `48.198.72.124`；
     `files/imported/345e2d50-…/` 保留；`files/updates/` 在升级后留着已校验的
     `mihomoexit-android-2.11.39-build.3.apk`（62,084,124 字节），打开更新页自动检查到 `UpToDate` 后被清理为空。
  5. 更新页 → `Current version: 2.11.39-build.3.Alpha.debug (211042)` / `Latest version: … (211042)` / `You are on the latest version`。
  6. 返回主界面启动 VPN → `Running`；Exit IP 页固定项 `Active · egress 48.198.72.124 · Used by: 🚀 节点选择`；截图
     `update-e2e\shots\03-exitip-pinned-active-after-build3.png`。
  7. 收尾：force-stop、`adb shell sync`、`adb emu kill`；停掉本地 HTTP 服务。

## 签名补强（v1 + v2 + v3）与 CI 校验

背景：真机安装 build.9（fork 签名）报「缺少证书」。协调者实测该 APK `apksigner verify --verbose --print-certs` 为
`v1=true v2=true v3=false v3.1=false v4=false`（AGP 8.8 默认只给 v1+v2）；`minSdk 21 / targetSdk 35`、
`application-debuggable=true`。

- `build.gradle.kts` 的 `signingConfigs.create("fork")` 显式启用 `enableV1Signing = true`、`enableV2Signing = true`、
  `enableV3Signing = true`（`enableV4Signing = false`）；debug 与 release buildType 都用该 signingConfig，因此两者都是
  v1+v2+v3。保留 v1 兼容老系统。
- `.github/workflows/android-build.yml` 新增 `Verify APK signature (v1+v2+v3)` 步骤（构建后、生成 release 资产前）：
  对产出的 universal APK 跑 `apksigner verify --verbose --print-certs`，要求 v1/v2/v3 全部 `true` 且签名证书 SHA-256 等于
  fork 证书 `36c772b8…3c58cb`，否则 job 失败；校验摘要（`v1=true v2=true v3=true cert_sha256=…`）写进 step summary、
  `latest-android.json` 的 `signature` 字段与 Release notes。
- 本地验证（`.\gradlew.bat :app:assembleAlphaDebug -PbuildNumber=10 -x downloadGeoFiles` → EXIT 0）：产出的
  `mihomoexit-2.11.39-build.10-alpha-universal-debug.apk` `apksigner verify --verbose --print-certs`：
  `v1=true v2=true v3=true`，证书 `CN=MihomoExit…` / SHA-256 `36c772b820039607f174318197d06211842baeb0383260cbafc7da3ebe3c58cb`。
- CI：提交 `9a7fd321`（`fix(android): sign APKs with v1+v2+v3 and verify signatures in CI`）→ run `52149872656` success
  → Release **`android-v2.11.39-build.10`**（`versionCode 211049`、`2.11.39-build.10.Alpha.debug`，APK 150,576,394 字节，
  SHA-256 `115a8a2389bf7ead7090988ca671fdc962db51ae074c00a7f727581c73a3513d`）。下载 Release 资产用本地 `apksigner` 复验：
  `v1=true v2=true v3=true`、证书一致；Release notes 含 `Signature (apksigner verify --verbose --print-certs):
  v1=true v2=true v3=true cert_sha256=36c772b8…3c58cb`。
- 「缺少证书」可能原因的评估（未拿到用户手机型号/系统版本/原始报错，未定论）：
  1. **v3 缺失**：已按上面修复并发布 build.10，是最可能的兼容性因素（部分 ROM/安装器对 v1+v2 的校验更严格）；
  2. 下载被截断 / 文件被聊天软件改名后缀：应用内更新已做 size + SHA-256 校验；手动安装的 APK 可用 `.apk.sha256` 对照；
  3. `android:debuggable=true`：当时 Release 仍是 **debug 变体**（4 ABI universal ~150 MB）。当时试跑了 release 变体：能构建
     （`TMP/TEMP/GOCACHE` 放到有空间的盘后 `:app:assembleAlphaRelease` 成功，产物 52 MB、v1/v2/v3、非 debuggable）、
     `adb install -r` 能装能启动，但 Exit IP 快照失败：logcat `exit-ip: configMeta decode failed: Serializer for class
     'AppCompatHintHelper' is not found`（R8 去掉了 kotlinx.serialization 的 `Signature` 属性 / 生成的 serializer，
     `proguard-rules.pro` 缺 keep 规则），pins/auto/presets 全部读不出来，因此当时**判定 release 变体不可用**、继续发布
     debug 变体 + v1+v2+v3，并用本机 debug build.15（211054）覆盖回去（数据完好）。
     **后续（提交 `8a41dc68`）已补 R8 keep 规则、完成 release 变体全量回归并把它切换为正式发布物**，见下一节
     「Release 变体（R8 + resource shrinking）」。
  4. 下错文件（旧 debug 签名包 / 其它应用）：`.apk.sha256` 与 `latest-android.json` 的 `sha256` 可核对。

## Release 变体（R8 + resource shrinking）与正式发布物切换

提交 `8a41dc68`（`fix(android): keep serialization/JNI for R8 and publish signed release variant`）：Android 正式发布物从
debug 变体改为 **release 变体**（非 debuggable、R8 + resource shrinking、fork 签名 v1+v2+v3）。

### 根因与修复（`app/proguard-rules.pro`）

- 根因：release 变体的 R8 去掉 `Signature`/注解属性以及未被直接引用的 `@Serializable` serializer / companion
  `serializer()` 方法；reified `Json.decodeFromString<T>(...)` 用 `typeOf<T>()` 的泛型签名解析 serializer 时拿到错误类，
  运行时报 `exit-ip: configMeta decode failed: Serializer for class 'AppCompatHintHelper' is not found`，`exit-ip-pins.json`、
  `exit-ip-presets.json` 全部读不出；`UpdateManifest`（`latest-android.json`）同理。
- 修复（保留原有 `-dontobfuscate` 与协程规则）：
  - `-keepattributes Signature, *Annotation*, InnerClasses, EnclosingMethod`
  - `-keep @kotlinx.serialization.Serializable class com.github.kr328.clash.** { *; }`
  - `-keep,includedescriptorclasses class com.github.kr328.clash.**$$serializer { *; }`
  - `-keepclassmembers class com.github.kr328.clash.** { *** Companion; kotlinx.serialization.KSerializer serializer(...); }`
  - `-keepclasseswithmembers class com.github.kr328.clash.** { kotlinx.serialization.KSerializer serializer(...); }`
  - kotlinx.serialization 官方 `-if @kotlinx.serialization.Serializable class **` 规则（object 的 `INSTANCE`、`$Companion`、
    `serializer(...)`）
  - JNI：`-keepclasseswithmembernames,includeddescriptorclasses class * { native <methods>; }`、
    `-keep class com.github.kr328.clash.core.bridge.** { *; }`（C 侧 `FindClass`/`GetMethodID` 按名字查找：
    `TunInterface.markSocket`/`querySocketUid`、`FetchCallback.report`/`complete`、`LogcatInterface.received`、
    `ClashException.<init>`、`Content.open`）
  - `-keepattributes SourceFile,LineNumberTable` + `-renamesourcefileattribute SourceFile`（release 保留可读行号堆栈）
- 其它隐式入口在 release 变体上逐项回归正常：dataBinding（exit-ip 页面、Settings 各页渲染正常）、Room 数据库
  （`Imported`/`Pending`/`Selection`，订阅导入/列表/激活正常）、按类名构造的 Intent（`setClassName(…,
  ExternalControlActivity::class.java.name)`）、AIDL binder（`RemoteService`/`ClashManager` 的 Exit IP 全部接口）、
  Go 内核桥接（VPN/内核加载/探测/重载/`hosts` 合并）、`FileProvider`（应用内更新拉起系统安装器）。
  代码里没有 `Resources.getIdentifier` / `Class.forName` 之类的动态反射入口（全仓 grep 确认）。
  R8 仍会做 class merging（dex 里如 `ExitIpManager.pinsStore` 字段类型被并进某个库类名下），不影响行为。

### 构建与产物

- `release` buildType：`isMinifyEnabled = true`、`isShrinkResources = true`、
  `proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")`；`signingConfig` 用 fork
  （存在时），v1+v2+v3。
- 本机 release 构建：`--no-daemon`，`TMP=TEMP=F:\buildtmp`、`GOCACHE=F:\gocache`（C 盘空间不足时 Go 链接
  `resize output file failed … not enough space`）；首次构建约 16–21 分钟；
  `.\gradlew.bat --no-daemon :app:assembleAlphaRelease -PbuildNumber=<n> -x downloadGeoFiles`
  → `app/build/outputs/apk/alpha/release/mihomoexit-<versionName>-universal-release.apk`。
- 体积：x86_64 单 ABI release ≈ 52.3 MB（debug ≈ 62.3 MB）；CI 4 ABI universal release 131,905,386 字节（build.13；
  debug universal 约 150.6 MB）。`minSdk 21` / `targetSdk 35` 不变。`versionName` = `2.11.39-build.<n>.Alpha`（无 `.debug`）。

### 验证记录（2026-12-28，Windows + AVD test35）

（1）CI 发布（`8a41dc68`）：run `52212639676` success → Release **`android-v2.11.39-build.13`**（Latest，非
draft/prerelease）：`versionCode 211052`、`versionName 2.11.39-build.13.Alpha`、APK
`mihomoexit-android-2.11.39-build.13.Alpha.apk` 131,905,386 字节、SHA-256
`af34797b1f56d65c785a04a7b79af103198b2986e9a30e927ae84dc4acfa169e`、`.apk.sha256`、`latest-android.json`
（`variant: release`、`debuggable: false`、`signature: v1=true v2=true v3=true cert_sha256=36c772b8…3c58cb`）。本机下载该
Release APK 复验：`apksigner verify` 退出码 0、v1/v2/v3=true、证书一致；`aapt2 dump badging`：versionCode 211052、
versionName `2.11.39-build.13.Alpha`、无 `application-debuggable`。

（2）AVD test35 用 CI build.13 全新安装（`adb uninstall` 后 install）回归：首次启动通知权限 → 主界面 → deep link 导入
`mihomoexit-e2e` → Active；Exit IP 页快照/节点正常；单节点扫描（马来-A，自定义 ipify 目标）`Done: ok 6`；PIN →
`Active · egress 172.197.203.152 · Used by: 🚀 节点选择`、`Source: Manual · Target: ipify · Delay: 1291 ms`；pin 后快捷生成
`FETCH & INSPECT` → `HTTP 200 · - · 1409 ms · via proxy / OK (no block detected)`（内核日志
`[TCP] … api.ipify.org:443 match Match using 🚀 节点选择[🇲🇾马来-A(通用)]`）；保存预设 `ipify`（SAVE/DELETE PRESET）；启动 VPN
（首次 `Connection request` → OK）→ Running；切 Generic → `SCAN ALL NODES & AUTO-PIN` → `Done: 10/10 domains processed,
6 auto-pinned`、`Manual pin kept: 172.197.203.152 (skipped)`；开自动模式 + 间隔 1 分钟 → `PATROL NOW` →
`patrol (manual) completed: checked 6 auto pin(s): keep 6, switched 0, no usable 0, errors 0`；Settings 的
App/Network/Override/Meta Features 各页可打开；VPN 关闭时更新页实测抓到真实 GitHub 最新 Release 并显示
`You are on the latest version`（release 下 `UpdateManifest` 反序列化 + versionCode 比较正常；VPN 开启时访问 GitHub 报
`network error (Connection reset)` 不崩）。

（3）本地 release 构建（x86_64，`-PupdateManifestUrl=http://10.0.2.2:18080/latest-android.json`）E2E：本地构建用较大
buildNumber 避开 CI run_number——`D100`（debug 211139）、`R101`（release 211140）、`R102`（211141）、`R103`（211142，
相对 build.13 仅多调度器诊断日志）：
- **应用内更新 debug → release**：装 `D100`（`2.11.39-build.100.Alpha.debug`，211139）→ 启动自动检查弹
  `Update available: 2.11.39-build.101.Alpha` → 更新页 `Current … 2.11.39-build.100.Alpha.debug (211139)` /
  `Latest … 2.11.39-build.101.Alpha (211140)` → `DOWNLOAD & INSTALL` → 系统 `Do you want to update this app?` → `UPDATE` →
  `App installed.` → `versionCode=211140`、`2.11.39-build.101.Alpha`；数据保留（`mihomoexit-e2e Activated`、7 条 pin、
  auto enabled/interval 5）。
- **release → release**：R101 上 `CHECK FOR UPDATES` → `You are on the latest version`；换 R102 manifest（211141）→
  `New version … available` → `DOWNLOAD & INSTALL` → 系统确认 → `versionCode=211141`、`2.11.39-build.102.Alpha`；数据保留
  （pins/auto 元数据、Next patrol 正常推进）；FileProvider + 系统安装器链路在 release 变体下通过。
- **R103（release）定时巡检/切换/取消固定**：连续 6+ 轮 `timer patrol starting (interval=1 min)` / `patrol (timer) completed:
  checked 6 auto pin(s): keep 6, …` 正常（04:49–05:08，每轮完成 + 60s 排下一轮）；定时轮次里真实发生切换
  `Switched 13.78.27.229 → 20.243.69.220`、`Switched 4.194.23.2 → 4.193.126.248`（热重载 + Selector 恢复）；自动模式关→开重排
  （04:54:21 enable → 04:55:21 触发，正好 +60s）；关闭后 85 秒内无巡检；单个 `UNPIN`（`removed exit IP pin for hkv6c…`）、
  `UNPIN ALL`（`cleared all exit IP pins`、`No exit IP pinned yet.`、内核重载 `Initial configuration complete`）、预设删除
  （`deleted custom preset p-…`，目标下拉回到 4 项）、`SCAN ALL NODES & AUTO-PIN`（Generic）`Done: 10/10 domains processed,
  7 auto-pinned`（`auto scan done: 10/10 domains, 7 auto-pinned, hosts hot-reloaded`）、更新页对本地 manifest 显示
  `Current/Latest 2.11.39-build.103.Alpha (211142)` + `You are on the latest version`。
- **一次未复现的异常**：CI build.13 全新安装那次会话里，开启自动模式后首个定时轮次未触发（`Next patrol` 停在 04:08，
  logcat 04:07:40–04:11:58 没有 `patrol (timer)` 日志；手动 `PATROL NOW` 正常）。那一版构建没有跳过分支日志，无法判定是
  `patrolRunning/isScanBusy` 还是 `StatusProvider.serviceRunning` 分支（连带排查了 release 的 dex：`setServiceRunning` /
  `schedulerLoop` 状态机字节码均正确）。同代码的 R103 release 上无法复现（见上一条）。已给调度器加日志：
  `timer patrol starting (interval=…)` 与 `timer patrol skipped: <reason>`（`patrol already running` / `scan in progress` /
  `service not running`，仅在状态变化时打一条，避免长扫描刷屏）；若再出现可直接从 logcat 判断分支。另外
  `Last/Next patrol` 文案在离开页面/息屏后不会自动刷新（属于 UI 轮询时机，重新进入 Exit IP 页即刷新），与调度本身无关。

（4）CI build.14（`ac84c807`，run `52231599156`，success）与收尾验证：Release `android-v2.11.39-build.14`（Latest，非
draft/prerelease）三资产：`mihomoexit-android-2.11.39-build.14.Alpha.apk` 131,905,873 字节（SHA-256
`45ff3f57bb5d7ce6e35ee9bfb43b04341781ccceb3463b4693021663b11a6fb2`，与 `.apk.sha256`、GitHub 资产 digest、
`latest-android.json` 的 `sha256` 一致）、`.apk.sha256`、`latest-android.json`（`versionCode 211053`、
`versionName 2.11.39-build.14.Alpha`、`variant: release`、`debuggable: false`、`signature: v1=true v2=true v3=true
cert_sha256=36c772b8…3c58cb`、`commit ac84c807`、`runUrl` 指向 run 52231599156）。本机下载该 APK（经本机代理
`127.0.0.1:7890`）复验：`apksigner verify --verbose --print-certs` → `Verifies`、v1/v2/v3=true（v3.1/v4=false）、证书
`CN=MihomoExit, OU=MihomoExit, O=MihomoExit, C=CN` / `36c772b8…3c58cb`；`aapt2 dump badging` → `versionCode='211053'`、
`versionName='2.11.39-build.14.Alpha'`、`minSdkVersion:'21'`、`targetSdkVersion:'35'`、无 `application-debuggable`。
AVD test35：`adb install -r -d` 覆盖本地 R103（同 fork 证书、数据保留）→ 主界面 `mihomoexit-e2e Activated`；Exit IP 页
快照读到 7 条 auto pin（含元数据/候选，`Unverified · core not running`）；更新页（该 APK 默认 GitHub 源，VPN 关闭）实测
`Current version: 2.11.39-build.14.Alpha (211053)` / `Latest version: 2.11.39-build.14.Alpha (211053)` /
`You are on the latest version` + 真实 changelog（含 `- fix(android): log exit IP timer patrol rounds and document release
variant (ac84c807)`、`- Commit: ac84c807…`、`- Workflow run: …/runs/52231599156`、`- SHA-256: 45ff3f57…`）——release 变体对 GitHub
Release 的 `latest-android.json` 解码 + versionCode 比较正常；启动 VPN → Running；在页面上打开自动模式（05:56:19
`auto patrol enabled (every 1 min)`）→ 05:57:19 `timer patrol starting (interval=1 min)`（正好 +60s）→ 05:57:38
`patrol (timer) completed: checked 7 auto pin(s): keep 7, switched 0, no usable 0, errors 0`；05:58:11 关闭自动模式。
本次验证对象为 build.14（`ac84c807`）；独立审查（reviewer）只发现 `lastSkipReason` 在重排 / idle / 间隔变更分支未清空的
日志去重边角（不影响调度行为），随后的文档/日志微调提交（`lastSkipReason` 清理 + 本节记录）会再触发一次 CI，其 Release 的
应用行为与 build.14 相同。

### 后续改动须知

- 新增 `@Serializable` 类：包名在 `com.github.kr328.clash` 下已被通配 keep 覆盖；放其它包需要补 keep，否则 release 下
  `typeOf<T>()` 找不到 serializer。
- 新增 JNI 上层回调（C 侧按名字 `FindClass`/`GetMethodID` 的类）需纳入 `-keep`（native 方法 / `core.bridge.**` 或具体规则）。
- `-dontobfuscate` 保留（崩溃堆栈与日志类名可读）；即使以后去掉它，按名字查找的规则仍需保留。
- 本地构建 release APK 前确认临时目录/Go 缓存所在盘空间足够（`TMP/TEMP/GOCACHE`），建议 `--no-daemon`。

## 第二阶段：多站点预设 / Cloudflare 拦截 / 自动固定与定时巡检（Android）

移植自 Windows 版 `09c3988f` + `c34c8377`（`src/shared/exitIp.ts`、`exitIpAuto.ts`、`src/main/exitIp/{probe,presets,pins,service}.ts`、
`src/renderer/src/pages/exit-ip.tsx`、`docs/exit-ip-picker.md`），语义与判定顺序保持一致。

### 探测目标与预设

- 内置预设（`ExitIpPure.kt`）：`E-Hentai`（原有行为不变：URL `https://e-hentai.org/`、封禁/限流关键词 + 正常关键词
  `e-hentai`）、`hanime1.me`（`https://hanime1.me/`，正常关键词 `hanime1`，无限流关键词）、`通用 Generic`（默认 URL
  `https://api.ipify.org?format=json`，只看可接受状态码 + CF 拦截，正常关键词可留空）。
- **Cloudflare 挑战/拦截检测**（`detectExitIpCloudflareChallenge`，所有目标默认开启、可按目标关闭）：`cf-mitigated` 含
  `challenge`、HTTP 503 且 `server: cloudflare`、正文含 `just a moment` / `attention required` / `checking your browser` /
  `verify you are human` / `cf-chl` / `challenge-platform` / `__cf_chl`；**不用** `cf-ray` 或 `server: cloudflare` 单独判定
  （只用于错误标签）。判定顺序：**banned（限流/封禁）→ blocked（403/429、CF 挑战、自定义拦截关键词）→ ok（可接受状态码且满足
  正常关键词；空关键词=只看状态码）→ failed**。`followRedirects=false` 时 3xx 不算可用（除非显式写进 `okStatuses`）。
- 自定义目标：`ExitIpTargetInput` 增加 `id`、`okStatuses`、`followRedirects`、`cfChallengeDetection`；`normalizeExitIpTarget`
  与 Windows 一致（按 id/URL 识别内置预设、显式覆盖转 custom、custom 缺省关键词字段回落 E-Hentai 默认）。
- 自定义预设 `exit-ip-presets.json`（`{ version: 1, presets: [...] }`，≤50 条，损坏/旧数据兜底为跳过或空）：
  名称、URL、正常/封禁/拦截关键词、可接受状态码、跟随重定向、CF 检测；可保存/编辑/删除（名称必填、URL 必须 http(s)）。
- **快捷生成预设**：输入 URL → `ExitIpProber.inspectUrl` 抓一次响应（内核已加载时走当前内核的本地 HTTP 监听端口，否则直连；
  最多 3 次重定向，正文上限 64 KB）→ `buildExitIpInspectResult` 识别状态码/标题/CF 标记/候选关键词（JSON/纯文本不猜关键词；
  拦截页跳过标题关键词并预填拦截标记）→ 预填到可编辑表单并切到「自定义目标」，用户检查后保存为预设。

### 自动扫描全部节点并自动固定

- 「扫描全部节点并自动固定」按当前配置里 `server` 为域名的节点**按域名去重**（`groupExitIpNodesByHost`），逐域名：枚举出口池
  → 用该域名对应节点克隆候选 IP 并行探测（`workers` 当前值）→ 选**延迟最低且可用**（`ok` + 出口校验一致，
  `selectBestExitIp`）→ 写入 pin + 元数据（`source=auto`、`target` 快照、`node`、`delayMs`、`timeoutSeconds`、`pinnedAt`、
  `lastCheck*`、`lastSwitch*`、`candidates`、`status`）。手动固定的域名标 `skipped`（「保留手动固定」）不覆盖。
- 失败/空池（DNS 无 A 记录等）逐域名记录原因，不创建固定；全部域名完成后只重载内核一次，重载失败回滚整份 store；扫描中可取消，
  取消时不应用本轮任何新 pin。任务状态在 `ExitIpAutoJob`（按域名展示节点/状态/固定 IP/延迟/探测汇总）。
- 探测目标沿用页面上当前选择（默认 E-Hentai；大范围扫描建议选「通用」或自定义 ipify 预设，避免对真实站点大量请求）。

### 定时巡检与自动切换

- 自动模式总开关默认关（`auto.enabled`），间隔默认 5 分钟、钳制到 1–60（`clampExitIpIntervalMinutes`）；设置持久化在
  `exit-ip-pins.json`。开启后按间隔巡检，也可点「立即巡检」（要求自动模式已开启）。
- 每轮只检查 `source=auto` 的固定项（手动跳过），用该项保存的 `target`/`timeoutSeconds`/`node` 探测当前固定 IP：
  可用 → keep；不可用 → **复测一次**确认；复测仍不可用 → 依次探测 `candidates` 缓存（排除当前 IP，选最低延迟可用）→
  仍无 → 重新枚举该域名出口池并探测 → 仍无 → 标 `status=no-usable`、写原因、**保留原 pin** 下轮再试；找到替换 →
  更新 pin 与 `lastSwitchAt/lastSwitchFrom/lastSwitchReason`，保存后重载内核（Selector 快照恢复、失败回滚）。
- 决策纯函数 `decideExitIpPatrol`（keep / confirm / switch(rescan) / rescan / no-usable）与 Windows `decideExitIpPatrol` 一致。
- **Android 调度实现（`ExitIpRuntime` + `ExitIpManager.schedulerLoop`）**：`ExitIpManager` 改为进程级单例（`ExitIpRuntime`，
  自带 `SupervisorJob + Dispatchers.IO` 作用域），在 UI 绑定（`ClashManager`）或 `TunService`/`ClashService` 启动时创建，
  并启动调度循环（`ensureScheduler`）。因此：
  - 巡检只在 `:background` 进程存活时运行：VPN/代理服务运行期间（前台服务保活）会自动按间隔巡检，即使 UI 在后台；
  - 应用进程被系统回收 / 用户强行停止后不再巡检；下次打开应用或启动 VPN 时从持久化的 `auto.*` 恢复并重新排下一轮
    （`nextPatrolAt = now + interval`），不会补跑；
  - `StatusProvider.serviceRunning == false`（VPN/代理未运行、内核未加载）时跳过本轮，等下一轮；
  - 与单节点扫描/自动扫描互斥（`isScanBusy() || patrolRunning` 时跳过或提示），每次重载仍共用 `ExitIpLoadLock`。
  - `patrol.running / lastRunAt / lastResult / nextRunAt` 暴露在快照中；UI 在自动模式开启时每 3 秒轮询一次快照以显示定时巡检
    结果。
- `ExitIpLoadLock` 互斥与 Selector 快照恢复沿用第一阶段实现；自动/手动 pin 的保存都走 `ExitIpPinsStore.saveStore`。

### 数据文件（v2）

- `files/clash/exit-ip-pins.json`：`{ "version": 2, "auto": { "enabled": false, "intervalMinutes": 5, "lastRunAt": 0,
  "lastResult": "" }, "pins": { "<域名>": "<IP>" }, "items": { "<域名>": { "source": "auto"|"manual", "target": {...},
  "node", "delayMs", "timeoutSeconds", "pinnedAt", "lastCheckAt", "lastCheckState", "lastCheckDetail", "lastSwitchAt",
  "lastSwitchFrom", "lastSwitchReason", "lastError", "status": "ok"|"no-usable"|"error"|"", "candidates": [...] } } }`。
  旧的 `{ "pins": { ... } }` 仍可读（items 补为 manual，auto 用默认值）；字段非法/损坏逐项清洗或回退。`pins` 映射仍用于合并
  `hosts`（内核只读 `pins`）。
- `files/clash/exit-ip-presets.json`：`{ "version": 1, "presets": [{ id, name, url, bannedKeywords, okKeywords,
  blockedKeywords, okStatuses, followRedirects, cfChallengeDetection, createdAt, updatedAt }] }`。

### 代码 / 接口改动

- 新增 `service/.../exitip/ExitIpAuto.kt`（可用性判定、按延迟排序、`decideExitIpPatrol`、`pickNodeForHost`、
  `groupExitIpNodesByHost`、`describeExitIpProbeResult`、`summarizeExitIpResults`）、`ExitIpInspect.kt`（HTML 实体/标题提取、
  候选关键词、`buildExitIpInspectResult`）、`ExitIpRuntime.kt`（进程级 manager + scope）。
- `ExitIpModels.kt`：`ExitIpProbeTarget` 增加 `okStatuses/followRedirects/cfChallengeDetection`（带默认值，兼容旧 JSON）；
  `ExitIpTargetInput` 增加 `id/okStatuses/followRedirects/cfChallengeDetection`；新增 `ExitIpAutoJob/DomainResult`、
  `ExitIpPinMeta`、`ExitIpAutoSettings`、`ExitIpPinStore`、`ExitIpCustomPreset`、`ExitIpPresetInput`、`ExitIpPresetFile`、
  `ExitIpPinFile`(v2)、`ExitIpAutoView`、`ExitIpPatrolView`、`ExitIpTargetInspectResult`、`ExitIpAutoScanRequest`、
  `ExitIpSetAutoRequest`、`ExitIpInspectRequest`、`ExitIpPresetDeleteRequest`；`ExitIpPinView` 增加来源/目标/延迟/检查/切换/
  错误/候选数字段；`ExitIpSnapshot` 增加 `autoJob/presets/auto/patrol`；`ExitIpPinRequest` 增加 `target/delayMs`；
  `ExitIpResult` 增加 `inspect`。
- `ExitIpPure.kt`：内置预设（E-Hentai/hanime1/Generic）、CF 检测、`normalizeExitIpTarget`、`classifyExitIpResponse`、
  `parseExitIpProbeTarget`、pins v2 解析/保存、presets 解析/保存/`upsertExitIpPresetList`/删除；保留 `loadExitIpPinsFromJson` 等旧名。
- `ExitIpProber.kt`：`probeUrl` 支持 `followRedirects` 与 CF 头；新增 `inspectUrl`（走代理或直连）。
- `ExitIpPins.kt`：`ExitIpPinsStore` 支持 v2 store（`loadStore/saveStore`，`load()` 仍返回 pins 映射）；新增 `ExitIpPresetsStore`。
- `ExitIpManager.kt`：新增 `scanAll/cancelAutoScan/setAuto/patrolNow/savePreset/deletePreset/inspect` 与调度循环；
  `probeHostIps` 抽象出「临时重载+探测+恢复」；`reloadStoreLocked` 做整份 store 回滚；手动 `pin` 记录 target/delayMs/
  `lastSwitch*`，`unpin` 清 items。
- `IClashManager.kt` / `ClashManager.kt`：新增 `exitIpScanAll / exitIpCancelAutoScan / exitIpSetAuto / exitIpPatrolNow /
  exitIpSavePreset / exitIpDeletePreset / exitIpInspectTarget`；`exitIp` 改用 `ExitIpRuntime.manager(context)`。
- `TunService.kt` / `ClashService.kt`：`onCreate` 调 `ExitIpRuntime.ensureScheduler(this)`。
- `ExitIpDesign.kt` / `design_exit_ip.xml` / 新增 `item_exit_ip_auto_domain.xml`、`item_exit_ip_pin.xml`（加 `pin_meta`）：
  目标下拉（E-Hentai / hanime1.me / 通用 / 自定义预设… / 自定义目标…）、目标说明、快捷生成（URL + 「抓取并识别」+ 结果）、
  可编辑表单（名称/URL/正常·封禁·拦截关键词/状态码/跟随重定向/CF 检测 + 保存/删除预设）、Auto 区（自动模式开关、
  间隔+保存、扫描全部节点并自动固定、取消、立即巡检、上次/下次巡检、按域名结果列表）、固定项展示来源/目标/延迟/最近检查/
  切换原因/候选数。新增 `exit_ip_*` 文案（英文默认 + `values-zh` 简体中文）。
- `ExitIpActivity.kt`：转发新请求；忙（扫描/自动扫描/巡检）时 500 ms 刷新，自动模式开启时每 3 秒刷新一次。

### 单测（JVM，共 84 个，全部通过）

- 原有 42 个（`ExitIpDnsTest` 16、`ExitIpPureTest` 18、`ExitIpProberTest` 8）+ `UpdateLogicTest` 10 = 52。
- 新增 32 个：`ExitIpAutoTest` 11（可用性、排序/排除/去重延迟相同按 IP、`decideExitIpPatrol` 全部路径：keep/confirm/
  confirm 恢复/缓存候选切换/重扫/重扫切换/无可用、空缓存 map 语义、`pickNodeForHost`/`groupExitIpNodesByHost`、
  describe/summarize、间隔钳制、`parseExitIpProbeTarget`）；`ExitIpPresetsPinsTest` 11（v1 pins 兼容、v2 items/auto 解析与
  清洗/钳制、损坏回退、v2 保存回环、旧 helper、预设解析跳非法/重复/超长、裸数组/损坏兜底、保存回环、upsert 新建/更新保留
  createdAt、非法输入拒绝、删除）；`ExitIpInspectTest` 10（HTML 实体/标题、JSON 接口不猜词且 cf-ray 不误判、CF 挑战页识别与
  预填、正常 HTML 关键词与停用词、错误兜底、hanime1/Generic 分类与 CF 规则、关键词大小写/禁用检测开关、okStatuses/
  followRedirects/自定义 blocked 关键词、显式空关键词列表、内置目标按 id/URL 归一化）。

### 验证记录（2026-12-28，本机 Windows + AVD test35）

- 命令：`.\gradlew.bat --console=plain :service:testAlphaDebugUnitTest :app:testAlphaDebugUnitTest :app:assembleAlphaDebug
  "-PbuildNumber=13" "-PupdateManifestUrl=http://10.0.2.2:18080/latest-android.json" -x downloadGeoFiles` → EXIT 0，
  `BUILD SUCCESSFUL`；84 个单测全过（service 74 / app 10；`ExitIpAutoTest` 11、`ExitIpInspectTest` 10、`ExitIpPresetsPinsTest` 11）。
- AVD 上从第一阶段的 `build.3`（211042）经应用内更新升到本地 `build.11`（211050，fork 签名、v1+v2+v3、本地 manifest）：
  更新页 → `Download & install`（本地 `serve4.py`，第一次 `Download failed: unexpected end of stream`，`RETRY` 后成功）→
  系统 `Do you want to update this app?` → `UPDATE` → `Installing…` → `App installed.`；升级后 `versionCode=211050`、
  `mihomoexit-e2e Activated`、v1 `exit-ip-pins.json` 保留。随后 `adb install -r` 本地 `build.12`（211051，修 UI 初始表单可见性
  等）与 `build.13`（211052，加自动模式轮询刷新/预设重命名刷新），数据保留。
- 环境备注：本次 AVD 重启后出现过模拟器网络异常（`eth0`/`wlan0` 无 IP → 更新页 `Failed to connect to /10.0.2.2:18080`），
  用 `adb shell cmd wifi connect-network AndroidWifi open` 重新连接后恢复；与 App 无关。
- 预设 / 快捷生成：快捷生成 `https://api.ipify.org?format=json` → `HTTP 200 · - · 2123 ms · via proxy` / `OK (no block
  detected)`，表单预填 `ipify` + URL、正常关键词为空，目标自动切到「自定义目标」；保存 → `exit-ip-presets.json`
  （`p-…`，`followRedirects:true`、`cfChallengeDetection:true`）；编辑（改名为 `ipify-v2`、`okStatuses [200]`、
  `followRedirects:false`）→ `createdAt` 保留、`updatedAt` 变化；删除 → `presets: []`，目标回到 E-Hentai、表单隐藏。
- 扫全部节点自动固定（预设 ipify-v2）：`Done: 10/10 domains processed, 7 auto-pinned`；10 个域名里 7 个有可用出口
  （如 hkv6c→172.197.203.152 843ms、jp→20.243.69.220 509ms、sg→48.198.74.46 706ms…），3 个 `usb/hkv6/jpv6` 域名
  `Error: No exit IP found for this domain (DNS queries returned nothing)`；`exit-ip-pins.json` 变为 v2（`version:2`、
  `auto`、7 条 `source:auto` 带 `target` 快照、`node`、`delayMs`、`candidates`(2–3)，`status:ok`）；内核重载后选中节点域名
  `hkv6c…` 显示 `Active · egress 172.197.203.152 · Used by: 🚀 节点选择`。
- 自动模式 / 定时巡检：开关开启（`auto.enabled=true`）；间隔保存为 1 分钟（`intervalMinutes=1`，`Next patrol` 为 1 分钟后）→
  定时轮次自动运行：`lastResult = "checked 7 auto pin(s): keep 7, switched 0, no usable 0, errors 0"`，各项 `lastCheckAt` /
  `lastCheckState=ok` / `lastCheckDetail="ok · HTTP 200 · … ms · egress …"` 更新；页面每 3 秒轮询显示
  `Last patrol: … / Next patrol: …`。
- 自动切换：把 `hkv6c……` 的 pin 改为不可用 `192.0.2.123` 后点「立即巡检」：`SSLHandshakeException: connection closed` /
  超时 → 复测 → 探测 3 个缓存候选 → 切换到 `172.197.201.219`；`lastSwitchFrom=192.0.2.123`、
  `lastSwitchReason="pinned IP 192.0.2.123 is failed; switching to cached candidate"`、`status=ok`、
  `lastResult="checked 7 auto pin(s): keep 6, switched 1, no usable 0, errors 0"`；logcat `hot-reloaded core after switching
  hkv6c…`；重新进页面（VPN 启动后）显示 `Active · egress 172.197.201.219`。
- 重启持久化：重装/重启进程后 `auto.enabled=true`、`intervalMinutes` 保留（测试期间 1、后改回 5）、7 条 pin 与全部元数据
  保留，定时巡检继续（`Next patrol` 随时间前进、`keep 7`）。
- 关闭自动模式：`auto.enabled=false`，页面显示 `Auto mode off. Enable it to run timed patrols on auto-pinned IPs.`；
  等待 72 秒 `lastRunAt` 未变（定时器已停），pin 保留。
- 手动固定：单节点扫描（马来-A、目标 ipify-v2）→ `Done: ok 3 · …`；对 `172.197.203.152` 点 `PIN` → item `source:manual`、
  `delayMs 1357`、`target: ipify-v2 [200]`、`lastSwitchFrom: 172.197.201.219`、`lastCheckDetail:"manual pin"`；页面
  `Source: Manual · … · Switched 172.197.201.219 → 172.197.203.152: manual pin`、`Active · egress 172.197.203.152`。
- 手动优先 / 跳过：保持手动固定再点「扫描全部节点并自动固定」→ `Done: 10/10 domains processed, 6 auto-pinned`，该域名行
  `Manual pin kept: 172.197.203.152 (skipped)`；巡检 `checked 6 auto pin(s): keep 6 …`（手动项未被检查/覆盖）。
- 取消固定：`UNPIN` 手动项 → 该域名从 pins/items 移除（剩 6 条自动）；`UNPIN ALL` → `pins:{}`、`items:{}`、页面
  `No exit IP pinned yet.`；随后把目标切到「通用 Generic」再扫全部节点 → `Done: 10/10 domains processed, 7 auto-pinned`
  （`target.id=generic`、`name=Generic`，如 hkv6c→48.198.72.225 893ms、sg→4.194.42.88 727ms…），巡检 `keep 7`。
- hanime1 预设（真实站点，**本次 1 次单节点扫描**）：节点 `🇯🇵日本-A(通用)`（池 2 个 IP）、目标 `hanime1.me` →
  `Done: ok 0 · rate-limited 0 · blocked 2 · timeout 0 · failed 0`；两条均为 `blocked · 518/540 ms · Cloudflare challenge ·
  Cloudflare challenge page (attention required) · <!DOCTYPE html>…` 且 `✓ egress IP matches`（hanime1 共 2 次请求；
  **E-Hentai 0 次**）。
- 节点切换结果隔离（第一阶段行为未回归）：切到 日本-A 后结果显示 `Results are per node. Scan the selected node to see its
  exit IPs.`。
- 期间修复：E-Hentai/非自定义目标初始化时表单未隐藏、删除预设按钮可见性、预设重命名后下拉标签不刷新、自动模式开启时
  页面不刷新定时巡检结果（加 3 秒轮询）、auto scan 完成日志 `done` 计数取错。
- 未在设备上验证：自动扫描「取消」按钮的端到端（自动扫描 10 个域名约 2 分钟，不易卡点；代码路径与单节点取消同源，
  `autoCancelRequested` 在域名循环/探测 worker 内检查）、`no-usable` 分支在设备上的展示（巡检切换/无可用逻辑由单测覆盖）、
  设备直连真实 GitHub 更新源、`hanime1` 的 ok 出口（本例两条均被 CF 拦截，与 Windows 实测一致）。
- CI 发布：提交 `8207d496`（第二阶段功能 + 文档）→ run `52163836001` success → Release **`android-v2.11.39-build.11`**
  （`versionCode 211050`、`2.11.39-build.11.Alpha.debug`，APK 150,756,693 字节，`sha256 fbce7acd…030f48`，
  `apksigner` `v1=true v2=true v3=true`，3 资产齐全、非 prerelease、`Latest`）。
- 独立审查（reviewer-alt）意见及处理：① CI 的签名校验/资产生成/artifact 上传步骤原本无条件运行，PR（无 fork keystore、未生
  成 `signature-summary.txt`）会失败 → 三步都加 `if: github.event_name == 'push'`（PR 只跑单测 + 构建）；② `normalizeExitIpTarget`
  的 e-hentai/hanime1 分支多了一处 URL 匹配条件，与 Windows（按 id + 无显式覆盖即用内置预设）不一致 → 去掉该条件并补单测；
  ③ README 里 pins 文件格式（v1）与探测目标列表（缺 hanime1/Generic/预设）过期 → 已更新为 v2 + 三种内置预设与自定义预设。
  另在自审中修掉两处定时任务竞态：扫描/巡检写回 store 时不再用开始时读到的 auto 设置覆盖运行期间被 `setAuto` 改过的
  enabled/intervalMinutes（改为写回前重新读取）。

## 第三阶段：UI 重构（设置只做配置 / 首页卡片 / 详情页）

目标：手机版 Exit IP 页面太「重」。改为 **设置里只做配置/启停/模式选择**、**启用的配置显示在首页**、**首页显示当前节点 / 当前出口 IP / 状态**，把扫描、结果、固定、预设编辑等操作收进「出口 IP 详情」页。

### 交互模型

- **模式（三选一，持久化）**：`自动`（自动扫描/自动固定 + 定时巡检与自动切换）/ `手动`（不自动巡检，保留手动扫描与固定）/ `关闭`（出口 IP 停用：不应用固定 hosts、不巡检、首页不显示卡片）。默认 `手动`。
- **启用的配置（enabledHosts）**：当前配置中 `server` 为域名的节点按域名去重；只有启用的域名会被自动扫描、固定、巡检并显示在首页。支持全选/清空/搜索。旧的 v2 数据：已有 pin 的域名默认启用。
- **全局探测目标（target）**：E-Hentai / hanime1.me / 通用 Generic / 已保存自定义预设（缺省 Generic）。「扫描已启用配置并固定最低延迟」用全局目标；详情页的单节点扫描/全部扫描仍可用页面上的目标下拉（选择内置/预设时同步写入全局目标）。
- **巡检与动作**：间隔 1–60 分钟（默认 5）、`立即巡检`、`扫描已启用配置并固定最低延迟`，并显示最近/下次巡检摘要。
- **首页卡片（MainActivity）**：仅模式≠关闭时显示。标题 + 模式标签（`自动 · 每 N 分钟` / `手动`）；**当前节点**（主策略组优先 `🚀 节点选择`，跟随嵌套选择；由自动组选中的标注 `自动选择`）；**当前出口 IP** + 状态徽标（`生效中` / `未生效` / `未校验` / `未校验（内核未运行）` / `无可用 IP` / `未固定`）+ 来源（手动固定/自动固定/直连）+ 延迟/最近检查；巡检/扫描摘要；**启用的配置列表**（`节点 · 域名简称` → `固定 IP · 状态 · 自动/手动`，未固定显示 `未固定`，点击进详情）；快捷操作 `立即巡检`（自动模式）/ `扫描并固定`（手动模式）、`配置`（→ 设置页）、`详情`（→ 详情页）；无启用配置时显示引导 + `去设置启用配置`。
- **设置 → 出口 IP（`ExitIpSettingsActivity` / `ExitIpSettingsDesign` / `design_exit_ip_settings.xml`）**：只剩配置——模式单选 + 说明、巡检间隔 + `APPLY INTERVAL`、`PATROL NOW`、`SCAN ENABLED & PIN LOWEST LATENCY`、巡检摘要、启用的配置（`SELECT ALL` / `CLEAR` / 搜索 / 复选行，带 `Pinned <ip>` / `Not pinned`）、全局目标下拉 + 提示 + `TARGETS & PRESETS MANAGEMENT…`（→ 详情页）、`EXIT IP DETAILS (SCAN / PIN / RESULTS)`。
- **出口 IP 详情（原 `ExitIpActivity` / `ExitIpDesign`）**：保留原有全部操作——节点选择/单节点扫描/取消、`SCAN ENABLED CONFIGS & AUTO-PIN`（原「扫描全部节点」按钮，现在只处理启用域名）、探测结果表（IP/出口校验/延迟/判定/固定）、固定列表（生效中/未生效/未校验 + 自动/手动 + 目标/延迟/最近检查/切换原因 + 未启用域名标注 `未生效（域名未启用）`）、`PATROL NOW`（仅自动模式可用）、`PIN`/`UNPIN`/`UNPIN ALL`、探测目标/预设编辑/快捷生成（`FETCH & INSPECT`）/Cloudflare 开关。自动模式开关与间隔输入从详情页移除，改为只读说明 `Mode: … · change it in Settings → Exit IP`。

### 数据（`exit-ip-pins.json` v3）与行为

- 文件结构：`{ version: 3, mode: "auto"|"manual"|"off", enabledHosts: ["<domain>", …], target: {…}?, auto: {…}, pins: { host: ip }, items: { host: meta } }`（`auto.enabled` 仍写出，等于 `mode == "auto"`；`target` 缺省 = Generic）。
- 迁移（`parseExitIpPinStore`）：无 `mode` 字段的 v1/v2 → `auto.enabled == true` 为 `自动`，否则 `手动`；无 `enabledHosts` 字段 → 已有 pin 的域名默认启用；`enabledHosts` 存在但损坏（非数组）→ 回退为已有 pin 的域名；`enabledHosts: []` 是合法的「全部不启用」。`mode` 非法值同样回退到 `auto.enabled`/`手动`。
- 生效固定（`effectiveExitIpPins`）：`mode == off` → 不应用任何 pin；`auto`/`manual` → 只应用「启用的域名 ∩ pins」。未启用域名的 pin 保留在文件中但不应用、不巡检、不覆盖、不删除；详情页能看到并显示 `未生效（域名未启用）`。
- 手动 `PIN`（详情页）：要求模式≠关闭（否则报错提示先在设置里开启）；会同时把该域名加入 `enabledHosts`（否则 pin 不会生效）。`UNPIN` / `UNPIN ALL` 不改 `enabledHosts`。
- 自动扫描（`scanAll`：设置页/首页的「扫描已启用配置并固定最低延迟」与详情页 `SCAN ENABLED CONFIGS & AUTO-PIN`）：只处理启用的域名；没有启用配置时报错提示；目标取「请求显式目标 → 全局目标 → Generic」。模式为关闭时拒绝并提示。
- 定时巡检（`schedulerLoop` / `runPatrolRound`）：只在 `mode == auto` 运行；只巡检启用域名里的 `source=auto` pin；汇总只统计这些域名。
- 模式/启用/目标/间隔统一走 `applyExitIpSettings`：写文件；当「生效固定集合」变化（切到/切出关闭、启用/禁用带 pin 的域名、手动 pin 新域名）时立即重载内核（热更新 hosts，失败回滚）；模式或间隔改变时重排调度器。

### IPC / 纯函数 / 单测

- `IClashManager` 新增（旧接口保持）：`exitIpHome()`（首页卡片视图 `ExitIpHomeView`，不抛异常）、`exitIpSetMode(ExitIpSetModeRequest{mode?, intervalMinutes?})`、`exitIpSetEnabledHosts(ExitIpSetEnabledHostsRequest{hosts})`、`exitIpSetTarget(ExitIpSetTargetRequest{target})`；`ExitIpResult` 增加 `home`；`ExitIpSnapshot` 增加 `mode` / `enabledHosts` / `target`；`ExitIpPinView` 增加 `enabled`；`ExitIpHomeView` / `ExitIpHomeItem` 为首页视图模型。旧的 `exitIpSetAuto` 保留（enabled=true→auto，false→manual）。
- 纯函数（`ExitIpPure.kt`）：`normalizeExitIpMode` / `migrateExitIpMode` / `sanitizeExitIpEnabledHosts` / `effectiveExitIpPins` / `globalExitIpTarget` / `exitIpTargetToInput` / `exitIpPresetToTargetInput` / `resolveExitIpHomeNode` / `deriveExitIpHomeState` / `deriveExitIpHomeItemState`（状态常量 `EXIT_IP_HOME_STATE_*`、`EXIT_IP_MODE_*`）。
- 新增单测 `ExitIpHomeSettingsTest`（18 个）：模式归一化/迁移（v2 auto/pins → auto/manual、v3 空 enabledHosts 保留、损坏 enabledHosts 回退、v3 往返、enabledHosts 清洗/去重/上限）、`effectiveExitIpPins`（off/禁用/启用/空 mode）、目标 input 往返（内置/Generic/自定义/预设）、`resolveExitIpHomeNode`（优先主组/嵌套自动组标注/兜底/空）、`deriveExitIpHomeState` 与 `deriveExitIpHomeItemState` 全部状态。原有 84 个单测保持通过（仅 `savesV2StoreAndRoundTrips` 按 v3 结构更新断言：version 3 + mode/enabledHosts）→ 共 102 个。

### 验证记录（2026-12-28，Windows + AVD test35，debug build.200 / build.201）

- 单测：`.\gradlew.bat --console=plain :service:testAlphaDebugUnitTest :app:testAlphaDebugUnitTest` → BUILD SUCCESSFUL（102/102 通过：service 92 + app 10）。
- 构建：`.\gradlew.bat --console=plain :app:assembleAlphaDebug "-PbuildNumber=200" -x downloadGeoFiles` → BUILD SUCCESSFUL；修掉两处后 `-PbuildNumber=201` 再构建安装（设置页自动模式 3 秒轮询刷新；目标下拉程序化选中不误发 SetTarget）。
- **旧数据迁移**：AVD 上原有 v2 数据（`auto.enabled=false`、7 条 auto pin、`intervalMinutes=1`）→ 装新包启动：首页卡片显示 `Manual`、`Enabled configs (7)`、7 条配置行（`节点 · hkv6c → 48.198.72.225 · Pinned (auto) · Unverified · core not running`）；`exit-ip-pins.json` 变 v3：`mode: "manual"`、`enabledHosts`=7 个已固定域名、`target: generic`、`auto.enabled: false`，pins/items 保留。
- **首页卡片**：Stop 时 当前节点 `—`、当前出口 IP `—` + `未校验（内核未运行）`；启动 VPN（Tap to start）→ 当前节点 `🚀 节点选择 → 🇲🇾马来-A(通用)`、当前出口 IP `48.198.72.225` + `生效中` + `Pinned (auto) · 715 ms · checked 12-28 05:57`；启用的配置逐行显示 IP/状态/来源。在 Proxy 页切节点到 `🇺🇸美国-A(通用)` 后回首页：当前节点 `🚀 节点选择 → 🇺🇸美国-A(通用)`、出口 IP 变其 pin `184.32.88.59` `生效中`，hkv6c 行 `未校验`、usa 行 `生效中`（随切节点刷新）。
- **设置 → 出口 IP**：模式单选（Auto/Manual/Off）+ 说明、间隔 `1` + APPLY、`PATROL NOW`、`SCAN ENABLED & PIN LOWEST LATENCY`、摘要、`Enabled configs (7/10)` + `SELECT ALL`/`CLEAR`/搜索、复选行（节点 + `域名 · Pinned <ip>|Not pinned`）、`Probe target` 下拉（Generic）+ 提示、`TARGETS & PRESETS MANAGEMENT…`、`EXIT IP DETAILS (SCAN / PIN / RESULTS)`。
  - 勾选切换：取消 usa → `settings updated: mode=manual interval=1 enabled=6`、标题 `(6/10)`；`SELECT ALL` → 10/10；`CLEAR` → 0/10（立即重载去掉全部 hosts，首页变 `No enabled configs yet…` + `ENABLE IN SETTINGS`）；再勾 hkv6c、usa → 2/10。
  - 目标：改 hanime1.me → `target=hanime1.me`（下拉/提示同步）；改回 Generic（`target=Generic`）。
  - `SCAN ENABLED & PIN LOWEST LATENCY`（manual、2 个启用域名、Generic）：只扫描这 2 个域名 → `auto scan done: 2/2 domains, 2 auto-pinned, hosts hot-reloaded`（hkv6c→85.211.252.211、usa→184.32.88.59），首页立即显示新 pin（`生效中` / `未校验`）。
  - 模式 `Off`：`mode=off`，内核重载去掉 hosts、首页卡片隐藏（主界面恢复原布局）；设置页提示 `Off: pinned hosts are not applied, nothing is scanned or patrolled, and the home screen card is hidden.`；文件保留 pins/items/enabledHosts。
  - 模式 `Auto`：`mode=auto interval=1`；60 秒后 `timer patrol starting (interval=1 min)` → `patrol (timer) completed: checked 2 auto pin(s): keep 2`（只巡检启用的 2 个 auto pin）；自动模式下页面每 3 秒自动刷新 `Last patrol/Next patrol`；下一轮真实切换 `switched 184.32.88.59 -> 20.230.135.129 (… switching to cached candidate)` + `hot-reloaded core after switching`，首页与设置页均自动更新为新 IP（当前出口 IP `20.230.135.129` `生效中`）；`PATROL NOW`（设置页/首页/详情页）自动模式可用（`patrol (manual) completed: checked 2 auto pin(s): keep 2`），手动模式禁用/提示。
- **详情页**：`Mode: Auto (auto scan + timed patrol) · change it in Settings → Exit IP`、`SCAN ENABLED CONFIGS & AUTO-PIN`、`PATROL NOW`；探测目标下拉为已持久化的 Generic；固定列表 7 条，禁用域名的行显示 `未生效（域名未启用） · 来源 自动 · …`；原有扫描/结果/固定/预设编辑/快捷生成代码路径未改。
- **首页快捷操作**：自动模式按钮 `PATROL NOW`（手动巡检成功）；手动模式按钮 `SCAN & PIN` → 只扫描 2 个启用域名并自动固定（`auto scan done: 2/2 domains, 2 auto-pinned`）。
- **切模式即时生效**：Off ↔ Manual ↔ Auto 切换时 `applyExitIpSettings` 即时重载内核 hosts / 重排调度器（`settings updated` + `Initial configuration complete` 成对出现）。
- **独立审查（reviewer，`baab0f34`）与修复**（`30461934`、`17c74c17`、`dc0d5cd5`）：
  - 内核未加载时 pin 的 `active` 不再按空 egress 误判为 `Not active`（`buildPinViews`/`buildHome` 在 `!kernelLoaded` 时返回 null）→ 详情页/首页统一显示 `未校验（内核未运行）`；`deriveExitIpHomeItemState` 先判未固定再判内核。
  - 扫描/巡检的失败回滚只回滚 `pins/items`，保留期间被用户改过的 v3 设置（`reloadStoreLocked` 回滚与巡检回滚都基于最新 store）；巡检 `finally` 重新读取最新间隔；`applyExitIpSettings` 在 `patrolRunning` 时不取消调度协程（由循环在轮次结束后自行按新 mode/interval 重排）。
  - 设置页启用域名的勾选/全选/清空：本地 `pendingEnabledHosts` 乐观状态（连续快速勾选不丢更新）+ 行内容不变时原地更新 CheckBox（不再整表重建，避免点击与重建竞态）；实测连续两次快速点选两个域名均生效（`enabled=5`→`enabled=4`）。
  - 详情页选中/扫描 Generic 目标时把表单里的实际字段持久化为全局目标（不再只写默认 Generic 值）。
- **CI release**：`baab0f34` → run `52282288325`（#17）→ `android-v2.11.39-build.17`（`versionCode 211056`，APK 131,973,538 B，sha256 `ce959058…031f87`）；`30461934` → run `52284954606`（#18）→ build.18；`17c74c17` → run `52287689444`（#19）→ `build.19`（211058，131,973,721 B）；`dc0d5cd5` → run `52289556279`（#20）→ **`android-v2.11.39-build.20`**（`versionCode 211059`、`2.11.39-build.20.Alpha`、APK `mihomoexit-android-2.11.39-build.20.Alpha.apk` 131,974,192 B、sha256 `cce1c7c319abd467261dffb3b0b4070a497d1a4d5b5b47b0e6ea126958f60662`；本机 `apksigner` v1/v2/v3=true + 证书 `36c772b8…`、`aapt2`：versionCode 211059 / minSdk 21 / targetSdk 35 / 无 `application-debuggable`；manifest `variant: release`、`debuggable: false`、`signature: v1=v2=v3=true`）。AVD 上 `adb install -r -d` 装 build.20（覆盖 debug build.204，数据保留）：首页卡片（Manual / 当前节点 🚀 节点选择 → 🇺🇸美国-A(通用) / `Unverified · core not running` / `Enabled configs (2)` / 两行 pin）、`Configs` → 设置页（模式/间隔/启用列表 2/10）、`Details` → 详情页均正常。

## 第四阶段：首页快捷区 + 单页 Exit IP（Windows 式精简）

针对「手机版不直观、废话多」的反馈重做首页与 Exit IP 页面：首页只保留「连接卡片 + 出口 IP 快捷区」，Exit IP 合并成 Windows 风格的直观单页，说明性长句/提示/括号解释全部删除或缩短（英文 default + `values-zh` 同步）。

### 首页（MainActivity）
- 大连接卡片（Stopped / Running，点它启停）保持不变。
- 连接卡片下方新增紧凑「出口 IP」卡片（模式 ≠ off 时；`exit-ip-pins.json` 的 mode 仍为 auto / manual / off）：
  - 标题行 `Exit IP` + 模式短标签（`Auto` / `Manual`）+ `Details`（→ Exit IP 页）。
  - **Node 行**（`Node` + 当前主策略组选中节点短名 + `›`）：点击弹 `Choose node` 单选对话框（主 Selector 组 `🚀 节点选择` 的节点，当前项打勾）；点一项 → 现有 `patchSelector` 立即切换并刷新首页（3 s 轮询 + 事件刷新），失败短提示。IPC：`exitIpNodePicker()` → `ExitIpNodePickerView{group,current,nodes}`（纯函数 `buildExitIpNodePicker`）。
  - **Exit IP 行**：小色点（绿=可用 / 红=未生效 / 橙=无可用 / 灰=未校验·未固定）+ 当前出口 IP（内核未运行时 `—`）+ 短状态（`OK` / `Not active` / `Unverified` / `No usable` / `Not pinned`）。
  - **`SWITCH` 按钮** → 底部弹层（`dialog_exit_ip_switch.xml`，`AppBottomSheetDialog`）：
    - 标题 `Switch exit IP` + 域名简称（如 `hkv6c`）；候选列表（`item_exit_ip_candidate.xml`：`IP` + `延迟 · 短状态`（OK/Limited/Blocked/Timeout/Failed）+ 已固定行右侧 `✓`）；点一行立即固定（`exitIpPin`，热重载 + Selector 恢复）并关闭弹层、刷新首页；已固定行点击无效。
    - 候选来源：当前节点域名**上一次单节点扫描**的结果（`job` 内存缓存，与 Exit IP 页共享）；无缓存 / `RESCAN` 时自动发起扫描并显示 `Scanning x/y…` + `Cancel`（扫描中每秒轮询 `exitIpCandidates()`）；底部 `Auto` 开关 = 自动巡检开/关（`exitIpSetMode(auto|manual)`）。
    - IPC：`exitIpCandidates(ExitIpCandidatesRequest{rescan})` → `ExitIpCandidatesView{host,node,mode,pinnedIp,scanning,done,total,ready,error,candidates[{ip,state,delayMs,pinned,usable}]}`；候选排序纯函数 `buildExitIpCandidates`（可用按延迟升序 → 已固定 → 其它；固定 IP 不在池里也列出）。
  - **模式=关闭** 时卡片只剩一行：`Exit IP is off` + `TURN ON`（点击进 Exit IP 页）。
  - 首页不再显示启用域名列表 / 巡检摘要 / 间隔 / 预设等设置类内容。

### Exit IP 页（Settings → Exit IP 直达；合并原「设置配置页 + 详情页」）
`ExitIpActivity` / `ExitIpDesign` / `design_exit_ip.xml` 重写为 Windows 风格单页（原 `ExitIpSettingsActivity/Design`、`design_exit_ip_settings.xml`、`item_main_exit_ip_row.xml` 已删除）：
- 顶部三行下拉：`Mode`（Manual/Auto/Off）、`Node`（`All` + 节点；默认 = 主策略组当前节点）、`Target`（E-Hentai / hanime1.me / Generic / 已存预设 / 自定义）+ `TARGETS & PRESETS`（→ 子页）。
- `SCAN` 大按钮（运行中显示 `Cancel`）：选具体节点 → 单节点扫描（目标 = 全局 target）；选 `All` → 扫描启用域名并自动固定最低延迟（同 `SCAN ALL & AUTO-PIN`）。完成摘要 `OK n · Limited n · Blocked n · Timeout n · Failed n`。
- 结果表（`item_exit_ip_result.xml`）：`IP` / 出口校验 `✓` 或 `✗ 实际IP` / `短状态 · 延迟` / `PIN`（→ `PINNED`）。
- `Pinned` 列表（`item_exit_ip_pin.xml` 精简为 IP、域名简称、短状态 `OK`/`Not active`/`Unverified`/`No usable`/`Not enabled`、`来源 · 延迟 · HH:mm`、`UNPIN`；`CLEAR ALL`）。
- 自动区：`Auto` 开关（= mode auto/manual，off 时禁用）+ 间隔输入 + `SAVE`；`PATROL NOW`（仅自动模式）；`SCAN ALL & AUTO-PIN`（+ 运行中 `Cancel`）；短状态行（`Scanning x/y` / `Done x/y · n pinned` / `Last HH:mm · Next HH:mm` / `Patrolling…`）。
- `Enabled domains n/total ▸` 可折叠区：展开后 `SELECT ALL` / `CLEAR` + 复选列表（节点名 + `域名 · 已固定IP`；同域名多节点合并显示节点名）。沿用上轮 pending + 原地更新逻辑。
- **目标与预设子页**（`ExitIpTargetsActivity/Design` + `design_exit_ip_targets.xml`，新）：`Quick preset`（URL + `FETCH` → `HTTP 200 · 标题 · ms · via` + `OK`/`Blocked: reason`，建议草稿填入下方表单）、`Preset` 下拉（`New` + 已存预设；选中载入表单并显示 `DELETE`）、表单（`Name`/`URL`/`OK keywords`/`Limited keywords`/`Blocked keywords`/`Status codes`/`Follow redirects`/`Cloudflare check`）+ `SAVE`/`DELETE`。无长说明。
- 删除的旧文案/控件：`Scanning briefly reloads the core configuration…`、节点域名说明、目标说明、结果按节点提示、`No results yet. Choose a node and tap…`、`Mode: … · change it in Settings → Exit IP`、`Enable in settings`、`Auto mode off. Enable it…` 等长句；`IClashManager` 原 IPC 全部保留（v3 存储/迁移、自动巡检/切换、手动固定、预设、快捷生成、更新等逻辑未变），新增 `exitIpNodePicker` / `exitIpCandidates`。
- 管理器内部：`scan()` 拆出 `beginScan()`（单节点扫描与候选扫描复用）；**单节点扫描未带 target 时使用全局 target**（不再退到 E-Hentai）；错误消息缩短（`正在扫描或巡检`、`没有可用配置`、`读取配置失败`、`找不到节点`、`该节点无出口池`、`无出口 IP`、`先启用域名`、`出口 IP 已关闭`、`自动未开启`、`正在巡检`、`正在扫描`、`URL 无效`、`重载失败`、`探测端口未就绪`）。

### 验证记录（2026-12-29，Windows + AVD test35，debug build.300 / 301 / 302）
- 单测：`.\gradlew.bat --console=plain :service:testAlphaDebugUnitTest :app:testAlphaDebugUnitTest` → BUILD SUCCESSFUL，**109/109**（service 99 = 上轮 92 + 新增 7：`buildExitIpNodePicker` 主组/嵌套/兜底/空 + 主组只含嵌套组时改用解析节点所在组；`buildExitIpCandidates` 排序/固定项兜底/空 job/egress 不一致不算可用 + 取消的 job 只保留已固定行；app 10）。
- 构建：`.\gradlew.bat --console=plain :app:assembleAlphaDebug "-PbuildNumber=300" -x downloadGeoFiles`（→ 301 修复后重建；302 审查修复后重建）→ BUILD SUCCESSFUL（x86_64，62.3 MB）。
- 首页卡片：VPN 停时 `Exit IP / Manual / DETAILS`、`Node 🇲🇾马来-A(通用) ›`、`Exit IP ● — Unverified`；启动 VPN 后 `● 20.230.246.46 OK`（🇺🇸美国-A）；切回 🇲🇾马来-A 后 `48.198.72.225 OK`。
- 节点切换：点 Node 行 → `Choose node` 对话框（10 个节点，当前项打勾）；点 `🇲🇾马来-A(通用)` 后立即生效（logcat `match Match using 🚀 节点选择[🇲🇾马来-A(通用)]`），首页节点/出口 IP 刷新。
- 切换弹层（首次无缓存）：点 `SWITCH` → `Switch exit IP / hkv6c / Scanning 0/0…` 自动扫描 → 候选按延迟排序（`85.211.255.50 2210 ms · OK`、`47.129.240.10 2218 ms · OK`、`48.198.72.225 2284 ms · OK ✓`、`85.211.252.211 3744 ms · OK`）；点一行 → `pinned hkv6c… -> 85.211.255.50`、弹层关闭、首页 `85.211.255.50 OK`；再次打开立即显示缓存且 `✓` 落到新固定行；`RESCAN` → `Scanning 0/4…` + `CANCEL`（中途取消后仅显示已固定行）→ 完成后候选更新；弹层 `Auto` 开关 on/off → `settings updated: mode=auto/manual`。
- Exit IP 页（Settings → Exit IP / 首页 DETAILS）：`Mode Manual` / `Node 🇲🇾马来-A(通用)`（默认=主策略组当前节点）/ `Target Generic` + `TARGETS & PRESETS`；`SCAN` → `OK 4 · Limited 0 · Blocked 0 · Timeout 0 · Failed 0`（Generic 目标，logcat 仅 `api.ipify.org`）；结果行 `IP / ✓ / OK · 934 ms / PIN`；点 `PIN` → `pinned hkv6c… -> 85.211.252.211`、行变 `PINNED`、Pinned 列表更新（`hkv6c / 85.211.252.211 / OK / Manual · 1413 ms`）；禁用域名固定行 `hk 20.187.105.98 Not enabled Auto · 920 ms · 05:57`。
- 自动区：间隔改 2 + `SAVE` → `interval=2`；`Auto` 开关 → `mode=auto`、状态 `Last 04:50 · Next 04:57`；`PATROL NOW` → `patrol (manual) completed: checked 1 auto pin(s): keep 1`（只巡检启用的 auto pin）、状态 `Last 04:55 · Next 04:57`；`SCAN ALL & AUTO-PIN` → `Scanning 1/2…` + `CANCEL` → `Done 2/2 · 1 pinned`（手动固定保留、只处理启用域名）。
- 启用域名折叠区：`Enabled domains 2/10 ▸` 点开 → `SELECT ALL`/`CLEAR` + 10 行复选（节点名 + `域名 · 已固定IP`）；点 `hk` → `enabled=3`、`3/10`；再点取消 → `2/10`。
- 模式 Off：Exit IP 页 Mode → Off → 首页卡片只剩 `Exit IP is off` + `TURN ON`；点 `TURN ON` 进 Exit IP 页；Mode 切回 Manual → 首页卡片恢复（`85.211.252.211 OK`）。
- 目标与预设子页：`TARGETS & PRESETS` → Quick preset 输入 `https://api.ipify.org?format=json` → `FETCH` → `HTTP 200 · - · 1336 ms · proxy / OK`，表单预填 `ipify`；`SAVE` → `exit-ip-presets.json` 出现 `ipify`、Preset 下拉变 `ipify`；回 Exit IP 页 Target 下拉出现 `ipify`，选中 → `target=ipify`，切回 Generic；再进子页选 `ipify` → `DELETE` → presets 清空、下拉回 `New`、DELETE 隐藏。
- 回归：Settings → Exit IP 打开合并页（旧配置页已删除）；大连接卡片启停 / Proxy / Profile / Logs / About 未改；首页卡片仅在取得 home 数据后显示、内核未运行时不发网。
- 期间发现并修复（`build.301`）：单节点 SCAN 请求未带 target 时误用 E-Hentai（应为全局 target Generic；该次测试观察到 4 次 e-hentai 探测，修复后仅 `api.ipify.org`）；Exit IP 页 Node 默认成了 `All`（应为默认节点 `defaultNode`）。
- 独立审查（reviewer，`db314013`）：无阻塞问题；1 重要 + 4 次要，全部修复并重建为 `build.302`（提交见下）：
  - 【重要】取消的扫描 `job.cancelled=true` 仍带部分 pool/results，`buildExitIpCandidates` 曾把所有未探测候选（`pending`）列出且弹层任意行可点 → 可把未校验 IP 写成固定。修复：取消的 job 只返回已固定行；弹层仅 `usable && !pinned` 的行可点（其余半透明、点击无效）。E2E（build.302）：`RESCAN` → `Scanning 0/0…` 时点 `CANCEL` → 弹层只剩已固定行 `48.198.72.225 ✓`，关闭再开仍为缓存（不自动重扫）。
  - 【次要】`beginScan` 缺 `mode=off` 守卫、Exit IP 页结果行 `PIN` 在 Off 时仍可点 → 加守卫（`出口 IP 已关闭`）与 `snapshot.mode != OFF` 条件。E2E（build.302）：Mode→Off 后 `SCAN` 与结果行 `PIN` 均 `enabled=false`，切回 Manual 首页卡片恢复 `48.198.72.225 OK`。
  - 【次要】主策略组只有嵌套组（无直接节点成员）时节点对话框选错组且当前项不勾选 → `buildExitIpNodePicker` 改用解析出 `current` 节点所在的组（新增纯函数测试）。
  - 【次要】底部弹层/节点对话框未随 Activity 销毁关闭（旋转/重建会 WindowLeaked）→ `Design.onDestroy()` 钩子 + `BaseActivity.onDestroy` 调用，`MainDesign.onDestroy` 关闭弹层与节点对话框；节点对话框保存引用并在 dismiss 清理。
  - 【次要】`ExitIpActivity` 轮询从 500 ms ticker 降为 1000 ms（busy 每 2 s 才刷新）→ 恢复 `ticker(500)`（扫描/巡检中 1 s，自动模式 3 s）。

- CI release：`db314013` → run `52454796953`（#22）→ `android-v2.11.39-build.22`（`versionCode 211061`；审查修复前的构建，已被 #23 取代）；`bfea5aa6` → run `52458147041`（#23）→ `android-v2.11.39-build.23`（`versionCode 211062`、APK 131,954,899 B、sha256 `6fd43c39…ac810a`，`apksigner` v1/v2/v3=true + 证书 `36c772b8…3c58cb`、`aapt2` `versionName 2.11.39-build.23.Alpha`、无 `application-debuggable`）。AVD 上 `adb install -r -d` 覆盖 debug build.302（数据保留）：首页 `Manual / 🇲🇾马来-A(通用) / 47.129.240.10 OK`（VPN 停时 `— Unverified`）；`Choose node` 对话框渲染 10 节点；`SWITCH` 自动扫描 → 候选 `47.129.240.10 1003 ms · OK`、`54.179.113.230 1487 ms · OK`、`48.198.72.225 1495 ms · OK ✓`、`85.211.252.211 1533 ms · OK` → 点第一行固定 `47.129.240.10`、弹层关闭、首页 `47.129.240.10 OK`；`DETAILS` → Exit IP 页 `Mode Manual / Node 🇲🇾马来-A(通用) / Target Generic / TARGETS & PRESETS / SCAN` + 结果表与 `OK 4 · …` 正常。随后 `am force-stop`、`adb shell sync`、`adb emu kill`，宿主无 18080 监听。

## 已知限制

- **扫描会短暂重载内核**：Android 端内核是进程内 `.so`，没有独立临时内核进程，扫描时临时把克隆节点 + mixed listeners 加进
  当前配置并 `hub.ApplyConfig`，会短暂中断现有连接（与改「覆写」设置等同），结束后恢复到带 pins 的原配置并恢复 Selector。
  页面顶部已给出提示。扫描期间配置重载（如订阅更新/改覆写）会排队等扫描结束；扫描期间点「固定/取消固定」会被拒绝并提示。
- **`hosts` 按节点域名生效**：固定一个域名后，所有使用该域名的节点都会解析到固定 IP；若订阅里多个节点共用同一域名，固定同时对它们生效。
  由于每个节点的域名通常互不相同，固定只对用到该域名的那个节点所在的策略组生效；选择其它节点时固定状态显示
  「未校验 · 当前没有策略组选中该域名节点」；服务未运行（冷启动后还没加载内核配置）时显示
  「未校验 · 内核未运行（启动服务/VPN 后校验）」——此时并不是没有策略组选它，而是内核还没加载、无从得知策略组选中项。
- **只扫描 profile 里 inline 的 `proxies`**：通过 `proxy-providers`（远程节点集）引入的节点不在 `proxies` 列表里，但若策略组选中的是
  这类节点且其 `server` 为域名，`hosts` 合并仍会生效（只是无法在出口 IP 页选中扫描它）。
- **大 profile 的 URL 导入问题（本次实测发现，未修复）**：在 AVD test35（Android 15 x86_64，Go 1.26.12 官方版内核）上，
  通过 URL 导入 Clash 配置时，响应体约 >40 KB 会以 `unexpected EOF` 失败（本机用本地 HTTP/1.1 服务器实测：4KB/16KB/32KB/40KB 成功，
  48KB/56KB/65KB 失败；延迟 1 秒的小文件仍成功，与大小相关）。失败发生在 `Clash.fetchAndValid`（mihomo 内核 `component/http` 经
  `inner` 管道 + `sing` `LowMemory` 拷贝路径）读响应体阶段，与本次新增代码无关，但影响真实订阅（通常几十 KB）的 URL 导入/更新。
  未确认是 mihomo Alpha 当前版本、官方 Go 1.26 构建（未套 MetaCubeX GOROOT 补丁）还是模拟器环境导致。本次 E2E 改用裁剪到 6 KB 的
  订阅副本完成；`File` 方式导入不受影响（未在设备上验证）。
- **32 位 ABI / 真实设备运行未验证**：本机只构建/运行测试了 `x86_64`（官方 Go 1.26.12，未套 MetaCubeX GOROOT 的两个补丁）；
  GitHub Actions CI（MetaCubeX Go 1.26 + 两个 GOROOT 补丁）成功编译了 4 个 ABI（arm64-v8a、armeabi-v7a、x86、x86_64）的 Go 内核
  与 C bridge 并产出 APK，但 32 位与 arm64 均未在真机/模拟器上运行验证，`armeabi-v7a`/`x86` 运行时风险（尤其缺补丁的本地
  官方 Go 构建）仍存在。
- **VPN 开启场景**：协调者 UAT 已实测 VPN 开启下自定义目标扫描 `ok 7`、PIN 后 `Active · egress` 匹配、force-stop 冷重启后
  pin 保留且启动 VPN 后恢复 `Active`、UNPIN/UNPIN ALL 正常；本机自动化 E2E 的 E-Hentai 扫描与第二轮修复验证主要在 VPN 关闭下完成。
  VPN 开启下 E-Hentai 目标的扫描未单独复验（扫描/探测代码路径相同，差别只在 DNS 池发现的底层网络绑定/`protect` 与本地监听地址）。
- **本轮未在设备验证的项**：取消扫描的 UI 端到端流程；`未生效` 固定状态的展示；其它语言/深色主题；真实手机、arm64 与 32 位运行。
- **扫描 / 取消的时序**：取消扫描时 `cancelScan` 最多等 3.5 秒让正在进行的探测返回并恢复配置；若探测卡在超时上限，恢复会稍晚完成。
- 探测与固定只影响出口 IP 选择，不改变上游的订阅、策略组、规则、TUN、覆写等行为；页面仅新增在 Settings 下一级。
- 版本号基线沿用上游 `2.11.39`（`baseVersionCode 211039`）；应用内更新改用 `211039 + buildNumber` 与
  `2.11.39-build.<n>`（alpha release 变体实际 `versionName` 带 `.Alpha` 后缀，debug 变体再带 `.debug`；比较只看
  `versionCode`）。
- **应用内更新的限制**：
  - 安装必须由用户在系统确认框点「更新」，应用内不能静默安装（Android 安全模型）；Android 8+ 首次还要在系统设置页打开
    「允许来自此来源的应用」。换签名（上游 debug 签名 ↔ fork 签名）必须卸载重装并清数据。
  - `latest-android.json` 与 APK 下载走应用内 `HttpURLConnection`。本地测试服务在 62 MB 单次 `sendall` 后立即关闭连接时，
    经模拟器 SLIRP 转发偶发客户端提前 EOF（`Download failed: unexpected end of stream`，重试或给测试服务加关闭延迟后成功，见
    上文排查）；失败时无残留、可重试。未在真机 / 真实 GitHub CDN 上验证下载稳定性，也未实现自动重试。
  - `RETRY` 复用已取得的 manifest（不重新拉取）；manifest 本身被替换/修正后需先点 `CHECK FOR UPDATES`。
  - PR / `workflow_dispatch` 构建不用 fork 签名（secrets 不可用），release 变体回退默认 debug keystore 签名（只跑单测 +
    构建 release APK）；keystore 解码、apksigner 签名校验（v1+v2+v3 + 证书）、非 debuggable 校验、release 资产生成/上传与
    Release 发布都只在 push 时运行。
  - 本机直连 `github.com` 超时（需 `http://127.0.0.1:7890` 代理），设备 E2E 主要用本地 HTTP 更新源覆盖
    `UPDATE_MANIFEST_URL`；模拟器在 VPN 关闭时可直连 GitHub（release 变体实测拉到真实 `releases/latest` 的
    `latest-android.json` 并显示 `You are on the latest version`；VPN 开启时访问 GitHub 报 `Connection reset`，不崩）。
    Android 模拟器上「GitHub 默认更新源 → 下载 → 安装」的完整链路未在设备端到端实测（下载/安装用本地 HTTP 源验证）。
  - Release 现为 **release 变体**（非 debuggable、R8 + resource shrinking），4 ABI universal APK 131,905,386 字节
    （build.13），`versionName` 不带 `.debug`（`2.11.39-build.<n>.Alpha`）；没有做 ABI 分包。R8 keep 规则与回归见
    「Release 变体（R8 + resource shrinking）」一节。
  - 取消下载、签名不符分支只做了单测覆盖（状态机），未在设备上端到端触发。
- **第二阶段（预设 / 自动模式）的限制**：
  - **调度生命周期**：巡检调度跑在 `:background` 进程（`ExitIpRuntime` 单例 + 协程循环），只在进程存活时运行（VPN/代理服务
    运行时由前台服务保活；仅打开 UI 时由 `RemoteService` 绑定保活）。应用进程被杀 / 系统回收 / 强行停止后不再巡检；下次
    打开应用或启动 VPN 时从 `exit-ip-pins.json` 的 `auto.*` 恢复并排下一轮（`now + interval`），不补跑、没有
    WorkManager/AlarmManager 常驻任务。
  - VPN/代理服务未运行（`serviceRunning=false`，内核未加载）时跳过巡检轮次；正在扫描/自动扫描/巡检时新任务被拒绝或定时轮次跳过
    （下一轮再试）。自动扫描结果（按域名的进度列表）只在内存中，进程重启后清空（pin 与元数据已持久化）。
  - 自动扫描与单节点扫描的探测目标沿用页面当前选择：默认 E-Hentai，若直接点「扫描全部节点并自动固定」会对每个域名候选请求
    E-Hentai；大范围扫描请先选「通用」或自定义 ipify 预设（本轮 E2E 全部使用 ipify 预设 / Generic，E-Hentai 扫描 0 次）。
  - 每个候选 IP 每次探测会对目标站点请求 1 次 + `api.ipify.org` 1 次；自动扫描 10 个域名（池 2–3 个）约 2 分钟；巡检每轮对每个
    自动固定项请求 1 次（失败时 + 复测 + 候选/重扫请求）。真实站点（hanime1 等）只做小规模验证。
  - 出口池发现只查 IPv4 A 记录（沿用第一阶段）；无 A 记录的域名在自动扫描里标 `Error: No exit IP found…`。CDN 域名池里可能没有
    「出口校验一致」的 IP，自动扫描不创建固定并记录原因/`no-usable`。
  - 自动扫描默认 target 与手动 pin 的 target 快照都会存入 `items`；手动 pin 优先（自动扫描跳过、巡检不检查）；取消手动固定后需
    重新扫描/自动扫描才会恢复自动固定。
  - 自动模式的通知/后台提示未做（Android 没有常驻通知显示巡检结果；结果在 Exit IP 页面与 `exit-ip-pins.json`）。
  - 巡检 switch 后重载内核失败会回滚整份 store 并把错误写进 `lastResult`；重载期间现有连接短暂中断（同第一阶段）。
  - 快捷生成「抓取并识别」：内核已加载时走内核本地 HTTP 监听（当前选中节点）；否则直连（受系统 VPN 影响）。每次点击只抓 1 次
    （最多 3 次重定向），正文上限 64 KB，不执行 JS，不做浏览器指纹伪装。
  - 本轮未在设备验证：自动扫描取消按钮的端到端、`no-usable` 分支的设备展示、hanime1 的 ok 出口（实测 2/2 被 CF 拦截）、
    真机 / arm64（release 变体已在 x86_64 模拟器上做过完整回归，CI release APK 的 arm64/32 位未在设备上运行）。

- **第三阶段（UI 重构）的限制**：
  - 首页卡片「当前节点」在服务未运行（内核未加载）时回退到本地 `SelectionDao` 记录，策略组从未经应用改选过时显示 `—`；启动 VPN/代理服务后显示实际选中项。
  - 首页卡片可见时每 3 秒刷新一次 `exitIpHome`（自动模式/手动模式均轮询）；当前出口 IP 走内核本地端口请求 ipify，沿用 10 秒缓存；内核未运行时不发网。
  - 「启用的配置」列举当前 profile 中 `server` 为域名的节点；不在当前 profile 的启用项保留在文件里但不显示/不处理（切回对应 profile 恢复）。
  - 模式/启用项/目标改动会即时重载内核（改 hosts），现有连接短暂中断（同扫描/固定）；每个勾选触发一次重载（实测 2 个域名毫秒级完成）。
  - 详情页的自动模式开关与间隔输入已移除（统一到设置页）；`exitIpSetAuto` 旧 IPC 保留兼容。
  - 首页卡片的 enabled configs 行未做折叠（启用很多域名时卡片会较长，可滚动）。
  - 本轮 E2E 用本地 debug 构建（build.200/201）；CI release 构建（见收尾）做了安装与首页/设置/详情页冒烟。

- **第四阶段（首页快捷区 + 单页 Exit IP）的限制**：
  - 「SWITCH」弹层的候选只来自当前主策略组选中节点域名的出口池（该域名上一次单节点扫描或弹层自动扫描留在内存的 `job` 结果）；进程重启后需重新扫描；不能切换其它域名的出口，需先切节点或到 Exit IP 页扫描。
  - 弹层扫描中途取消会把该域名的缓存置为已取消的空结果，再次打开只显示已固定行，需点 `RESCAN`。
  - 首页 `Choose node` 对话框只列主策略组（优先 `🚀 节点选择`）的节点成员；嵌套组当前项按解析结果打勾，不列子组名、不能选策略组。
  - 节点切换沿用现有 `patchSelector`（写 DB + 运行时），不重载内核；固定/取消固定仍重载内核（连接短暂中断）。
  - 首页 3 秒轮询 + 事件刷新；弹层扫描中每秒轮询 `exitIpCandidates`；当前出口 IP 仍走 10 秒缓存；内核未运行时不发网。
  - Exit IP 页 Node 下拉的 `All` = 扫描启用的域名并自动固定最低延迟（合并了原「扫描全部启用域名」入口）；不再提供「扫描全部节点（含未启用）」的一次性入口。
  - 目标与预设子页的 `Follow redirects` / `Cloudflare check` 开关、Target 下拉里的 E-Hentai / hanime1.me 项在本轮 E2E 未逐项点选（逻辑未改，沿用上轮实现）；release 变体只做安装冒烟，未重跑全量 E2E。

## 收尾 / UAT 交接信息（2026-12-29，第四阶段 UI 后）

- 当前正式发布物：GitHub Release 的 release 变体 APK（fork 签名 v1+v2+v3、非 debuggable、R8）：
  `mihomoexit-android-2.11.39-build.<run>.Alpha.apk` 与 `….apk.sha256`、`latest-android.json`（`variant: release`、
  `debuggable: false`、`signature: v1=v2=v3=true`）。第四阶段收尾版本 **`android-v2.11.39-build.23`**（`versionCode 211062`、
  APK 131,954,899 B、sha256 `6fd43c398807b309f61c0c4cdf79e0b91a793ca975698557126436e660ac810a`；提交 `bfea5aa6`，CI run `52458147041`）；
  build.22（`db314013`）为独立审查修复前的构建；其后仅文档提交触发的 build.24 应用行为同 build.23，最新版本以 `releases/latest` 为准。
  旧的 fork 签名包（versionCode 更低）可直接覆盖升级（应用内更新或 `adb install -r`，数据保留）；上游 debug 签名的旧包必须先卸载。
- 本次（2026-12-29）验证用 APK 与 E2E 资产（系统临时目录，未入库）：
  - `C:\Users\gusiy\AppData\Local\Temp\opencode\rel-e2e\`：CI release APK（`mihomoexit-android-2.11.39-build.{13,14,16,17,20,23}.Alpha.apk`）、
    本地 debug `...build.100-debug.apk`、本地 release 101/102/103、`serve4.py`、`trimmed2.yaml`、`latest-android.json`。
  - `D:\Code\MihomoExitAndroid\app\build\outputs\apk\alpha\debug\mihomoexit-2.11.39-build.{300,301,302}-alpha-x86_64-debug.apk`
    （第四阶段 debug E2E 构建）。
  - `C:\Users\gusiy\tools\{ui.py,uiraw.py,uiclick.py,uichecks.py,uistate.py,check_strings.py,stage4_doc.md,...}`：uiautomator dump 解析 / 控件 enabled 提取 / 文案一致性检查 / 文档草稿。
- 模拟器 AVD `test35`（Android 15 x86_64，未改动/未删除）：收尾时装的是 **CI Release build.23**（`2.11.39-build.23.Alpha`，
  `versionCode=211062`，release 变体、fork 签名；`adb install -r -d` 覆盖本地 debug build.302，数据保留），已授予「允许安装未知应用」；
  订阅 `mihomoexit-e2e` 处于 Active；`files/clash/exit-ip-pins.json` 为 v3：`mode: "manual"`、`enabledHosts` = hkv6c、usa 两个域名、
  `target: generic`、`intervalMinutes: 2`、`auto.enabled=false`；7 条 pin（hkv6c→47.129.240.10（手动固定，本轮弹层 E2E 最新）、usa→20.230.246.46、
  hk→20.187.105.98、jp→20.243.69.220、sg→4.193.126.248、kr→3.34.99.168、jpa→54.199.162.196；后 5 条未启用：保留但不应用、不巡检、
  不显示在首页快捷区）；`files/clash/exit-ip-presets.json` 为空（E2E 创建的 ipify 预设已删除）；`🚀 节点选择` 选中 `🇲🇾马来-A(通用)`；
  VPN 已停（`am force-stop` 后 Stopped，无残留进程）；AVD 已 `adb shell sync` + `adb emu kill` 关机（数据分区保留）。
  （release 变体不可 `run-as`；以上数据状态来自 build.301/302 debug 的 `run-as` 读取 + release build.23 界面核对。）
- 可安装 APK：直接取 GitHub Release 的 `mihomoexit-android-2.11.39-build.<run>.Alpha.apk`（4 ABI universal，约 132 MB）；
  或本地构建 `--no-daemon :app:assembleAlphaRelease -PbuildNumber=<n> -x downloadGeoFiles`（约 16–21 分钟，`TMP/TEMP/GOCACHE` 放空间
  足够的盘）；debug 变体 `:app:assembleAlphaDebug -PbuildNumber=<n> -x downloadGeoFiles`。
- 构建命令：见上「构建与运行」；`applicationId = org.mihomoexit.android`，默认启动 Activity
  `org.mihomoexit.android/com.github.kr328.clash.MainActivityAlias`。
- 测试 profile：`C:\Users\gusiy\AppData\Local\Temp\opencode\rel-e2e\trimmed2.yaml`（6 KB，裁剪自本机 Clash Party 配置，未入库）；
  emulator 内已导入并设为 active（名为 `mihomoexit-e2e`）。重新导入：在 `rel-e2e` 目录起本地 HTTP 服务（`python serve4.py 18080`），
  再执行 deep link `clash://install-config?url=http://10.0.2.2:18080/trimmed2.yaml` 或应用内 `New Profile → URL`。
- 模拟器启动：`emulator -avd test35 -no-window -no-audio -no-boot-anim -no-snapshot-load -no-snapshot-save
  -gpu swiftshader_indirect -memory 2048`；开机后若无网络（`ip -o addr show up` 只有 lo），执行
  `adb shell cmd wifi connect-network AndroidWifi open` 后等约 30 秒。
- 注意：不同启动方式下 `BaseActivity` 的 insets 会让页面整体上下偏移约 70px（按钮坐标不固定），UAT 请按实际界面位置点击；
  `uiautomator dump` 给出的按钮若落在顶部工具栏区域（约 y < 250）或底部手势区（约 y > 2300）会被挡住/误触发返回，先把页面滚到
  按钮位于屏幕中部再点；代理页（Proxy）的节点卡片是自绘 View（dump 里没有文字），点击 `clickable=true` 的 View 中心即可切节点。
  首页 Exit IP 卡片的 Node 行/`SWITCH` 按钮随上式位置偏移；`SWITCH` 弹层在扫描态与列表态高度不同（按钮行固定在底部 ~2032-2164）。
