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

## 改动清单

新增：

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
- 发布日期/版本号等仍沿用上游 `2.11.39 (211039)`，alpha 变体 `versionName` 带 `.Alpha`。

## 收尾 / UAT 交接信息（2026-12-27）

- 可安装 APK：`D:\Code\MihomoExitAndroid\app\build\outputs\apk\alpha\debug\cmfa-2.11.39-alpha-x86_64-debug.apk`
  （x86_64，debug 签名，91,618,265 字节，SHA-256 `2D7C5E318E35EB1271706135AD8A28212BF342DD1CDD9DD6C4F5B6995011E4D6`；
  构建命令 `.\gradlew.bat :app:assembleAlphaDebug -x downloadGeoFiles`，退出码 0）。
  同目录还有内容相同的 `cmfa-2.11.39-alpha-universal-debug.apk`（单 ABI 时 universal 与分 ABI 相同）。
- 构建命令：见上「构建与运行」；`applicationId = org.mihomoexit.android`，默认启动 Activity
  `org.mihomoexit.android/com.github.kr328.clash.MainActivityAlias`。
- 测试 profile：`C:\Users\gusiy\AppData\Local\Temp\opencode\exitip-e2e\trimmed2.yaml`（6 KB，裁剪自本机 Clash Party 配置，
  未入库）；emulator 内已导入并设为 active（名为 `mihomoexit-e2e`）。
- 重新导入方式：在 `C:\Users\gusiy\AppData\Local\Temp\opencode\exitip-e2e` 运行 `python serve2.py 18080`（仅监听 127.0.0.1），
  再执行上文 deep link 命令或应用内 `New Profile → URL` 填 `http://10.0.2.2:18080/trimmed2.yaml`。
- 模拟器：AVD `test35`（Android 15，x86_64，未改动/未删除）。E2E 时以
  `emulator -avd test35 -no-window -no-audio -no-snapshot-save -gpu swiftshader_indirect -memory 2048` 启动，未使用 `adb reverse`
  （模拟器经 `10.0.2.2` 访问主机回环上的临时 HTTP 服务 18080）；收尾时已 `adb emu kill` 正常关机（数据分区保留）。
  当前 AVD 内的状态：已安装**第二轮修复后的最新 APK**（`org.mihomoexit.android`，SHA-256 `2D7C5E31…11E4D6`），
  `mihomoexit-e2e` 订阅已导入并处于 Active，`files/clash/exit-ip-pins.json` 为空（`{"pins":{}}`），VPN 已停（服务 Stopped），
  无残留进程；`config.yaml` 6189 字节完好；临时 HTTP 服务与模拟器进程均已停止。
- 注意：不同启动方式下 `BaseActivity` 的 insets 会让页面整体上下偏移约 70px（Save 按钮约在 y=212 或 y=142），UAT 请按实际
  界面位置点击，不要依赖固定坐标。
