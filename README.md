## MihomoExit for Android

MihomoExit（Android 版）是 [Clash Meta for Android](https://github.com/MetaCubeX/ClashMetaForAndroid)（CMFA v2.11.39，GPL-3.0）的
fork，在保持上游原有功能不变的前提下新增「出口 IP 选择」：枚举节点域名轮询到的出口 IP 池、并行探测每个出口 IP、把挑中的
出口 IP 固定到运行时配置的 `hosts` 里。算法与同源的 Windows 版 MihomoExit 一致。

本仓库：`https://github.com/fdvecbtwdh/MihomoExitAndroid`（应用显示名 `MihomoExit`，`applicationId = org.mihomoexit.android`，
可与 CMFA / Clash Meta 并存）。上游 CMFA 的原始 README 保存在 [`README.upstream.md`](README.upstream.md)。

详细原理、代码清单与验证记录见 [`docs/exit-ip-picker-android.md`](docs/exit-ip-picker-android.md)。

### 本分支的改动

- **UI（第四阶段：首页快捷区 + 单页 Exit IP，Windows 风格精简）**：面向「只想快速联网/切换」——首页只留连接卡片 + 紧凑「出口 IP」卡片，Exit IP 合并成单页，说明性长文案全部删除/缩短（英文 default + `values-zh`）：
  - **首页「出口 IP」卡片**（模式≠关闭时）：`Exit IP` + 模式短标签（`Auto`/`Manual`）+ `Details`；**Node 行**（当前主策略组节点短名，点击弹 `Choose node` 单选对话框，点一项立即 `patchSelector` 切换并刷新首页）；**Exit IP 行**（小色点 + 当前出口 IP + 短状态 `OK`/`Not active`/`Unverified`/`No usable`/`Not pinned`，内核未运行显示 `—`）；**`SWITCH` 按钮** → 底部弹层列出当前节点域名的出口 IP 候选（`IP · 延迟 · 短状态`，已固定打 `✓`；优先上次扫描缓存，无缓存自动扫描并显示 `Scanning x/y…` + `Cancel`；`RESCAN` 重新扫描；`Auto` 开关 = 自动巡检开/关）；点一行立即固定并关闭。模式关闭时卡片只剩 `Exit IP is off` + `TURN ON`。首页不再放启用域名列表/巡检摘要等设置类内容。
  - **Exit IP 页（Settings → Exit IP 直达，`ExitIpActivity`）**：Windows 式单页——`Mode`（Manual/Auto/Off）、`Node`（`All` + 节点，默认主策略组当前节点）、`Target`（E-Hentai / hanime1.me / Generic / 已存预设）+ `TARGETS & PRESETS`、`SCAN`（选节点=单节点扫描；选 `All`=扫描启用域名并自动固定）、结果表（`IP` / `✓` 或 `✗ 实际IP` / 短状态 · 延迟 / `PIN`→`PINNED`）、`Pinned` 列表（IP / 域名简称 / 短状态 / 来源·延迟·时间 / `UNPIN`，`CLEAR ALL`）、自动区（`Auto` 开关、间隔 + `SAVE`、`PATROL NOW`、`SCAN ALL & AUTO-PIN`、短状态 `Scanning…`/`Done…`/`Last · Next`）、可折叠 `Enabled domains n/total`（全选/清空/复选）。
  - **目标与预设子页（`ExitIpTargetsActivity`）**：`Quick preset`（URL + `FETCH` → 状态/标题/耗时/方式 + `OK`/`Blocked`，草稿填入表单）、`Preset` 下拉（`New`/已存预设）、表单（Name/URL/OK/Limited/Blocked keywords/Status codes/Follow redirects/Cloudflare check）、`SAVE`/`DELETE`。
  - 数据/行为沿用第三阶段 v3：**模式三选一**（自动/手动/关闭，默认手动；v2 迁移 `auto.enabled=true`→自动否则手动、已固定域名默认启用）；**只有启用的域名**参与自动扫描/固定/巡检；未启用域名 pin 保留但不应用、不巡检、不覆盖、不删除；手动 `PIN` 会自动启用该域名；`exit-ip-pins.json` v3（`version/mode/enabledHosts/target/auto/pins/items`，兼容 v2/v1）；`IClashManager` 保留全部旧接口并新增 `exitIpHome`/`exitIpSetMode`/`exitIpSetEnabledHosts`/`exitIpSetTarget`/`exitIpNodePicker`/`exitIpCandidates`；单节点扫描未带 target 时用全局 target。
- 出口池发现：DoH（dns.alidns.com）找权威 NS 的 IP → 直接向 NS 的 53 端口发 UDP DNS 查询收集池 → 不足时 DoH 递归补充。
- 并行探测：临时把「只改 name/server 的克隆节点 + 本地 mixed 监听端口（proxy=克隆名）」注入当前内核配置，经各端口请求目标站点并
  用 `api.ipify.org` 校验出口 IP；判定顺序 `banned → blocked → ok → failed / timeout`。
- 固定：`filesDir/clash/exit-ip-pins.json` 保存固定记录与设置——**v3** 格式 `{ version: 3, mode: "auto"|"manual"|"off",
  enabledHosts: ["<域名>", …], target: {…}?, auto: { enabled, intervalMinutes, lastRunAt, lastResult }, pins:
  { "<节点域名>": "<IP>" }, items: { "<域名>": { source, target, node, delayMs, timeoutSeconds, pinnedAt, lastCheck*,
  lastSwitch*, lastError, status, candidates } } }`（兼容 v2 与 v1：v2 `auto.enabled=true`→`auto` 否则 `manual`；缺
  `enabledHosts` 时已有 pin 的域名默认启用；`auto.enabled` 仍写出 = `mode=="auto"`）；生效固定 = `off`→空，否则
  `enabledHosts ∩ pins`；每次加载配置（订阅更新 / 覆写变更 / 重启 / 扫描恢复）都会把生效的 `pins` 合并进运行时 `hosts`
  （保留配置里已有的其它条目，pin 优先）；固定/取消固定/切模式/启用域名后重载内核，重载前快照各 Selector 组选中节点，
  重载后只恢复变化过的组，失败回滚整份记录。
- 生效状态：仅当某个策略组当前解析到的节点 `server` 是该固定域名时，才经内核本地 HTTP 监听端口请求 `api.ipify.org` 与固定 IP
  比对（10 秒缓存），否则显示「未校验」。
- 身份：`applicationId` 改为 `org.mihomoexit.android`（去掉 alpha/meta 的 `.alpha`/`.meta` 后缀）、应用名改为 `MihomoExit`；
  `clash_meta_for_android` 字符串（首次开启 VPN 的系统授权弹窗 service label、文件提供器/帮助页标题等）全部改为 `MihomoExit`；
  保留 GPL-3.0、原 `LICENSE` / `NOTICE` 与版权声明，并在此注明修改。
- 构建：默认仍 4 个 ABI；可在不提交的 `local.properties` 里用 `build.abis=x86_64` 等只构建部分 ABI。
- 新增 Android 构建 CI：`.github/workflows/android-build.yml`（单测 + 构建 4 ABI **release** APK（R8 + resource shrinking、
  非 debuggable、fork 签名 v1+v2+v3）+ 校验签名/非 debuggable + 发布 GitHub Release）。
- **应用内自动更新**（第三轮）：启动自动检查更新（设置页开关，默认开，30 分钟内不重复）、Settings → `Check for updates`
  手动入口与更新页（当前版本 / 最新版本 / 更新说明 / 下载进度 / 校验与安装状态）；按单调递增 `versionCode` 比较
  （`versionCode = 211039 + buildNumber`，`versionName = 2.11.39-build.<n>.Alpha`（release 变体，debug 变体再加 `.debug`），
  CI 用 `github.run_number`；比较只看 `versionCode`）；下载 APK →
  校验大小 + SHA-256（失败/取消删除 `.part`，不会安装半截文件）→ 比对待装 APK 与已装应用的签名证书 → Android 8+ 首次引导
  「允许来自此来源的应用」→ 系统安装确认（`FileProvider` + `ACTION_VIEW`）完成升级；升级保留 profile、设置与
  `exit-ip-pins.json`。CI 发布带 fork 签名的 GitHub Release（非 prerelease、`--latest`，tag
  `android-v2.11.39-build.<run_number>`）作为更新源，资产为 release 变体的 universal APK
  `mihomoexit-android-<versionName>.apk`（如 `mihomoexit-android-2.11.39-build.13.Alpha.apk`）、`…apk.sha256`、
  `latest-android.json`（含 `variant: release`、`debuggable: false`、`signature`）。
- **多站点探测预设 / Cloudflare 拦截 / 自动固定 + 定时巡检**（第二阶段，移植自 Windows 版 `09c3988f`）：
  - 探测目标：内置 `E-Hentai`（原行为）、`hanime1.me`、`通用 Generic`（状态码 + CF 拦截，任意 URL）+ 自定义预设
    （`files/clash/exit-ip-presets.json`，可保存/编辑/删除）；所有目标默认开启 **Cloudflare 挑战检测**（`cf-mitigated:
    challenge`、503+cloudflare、`Just a moment` / `Attention Required` / `Checking your browser` / `Verify you are human` /
    `cf-chl` / `challenge-platform` / `__cf_chl`；不用 `cf-ray` 误判）；判定顺序 banned → blocked → ok → failed；
    自定义选项：正常/封禁/拦截关键词、可接受状态码、是否跟随重定向、CF 检测开关。
  - 快捷生成预设：输入 URL → 抓一次响应（走当前内核本地 HTTP 监听或直连）→ 识别状态码/标题/CF 标记/候选关键词 →
    预填可编辑表单，保存为预设。
  - 自动模式：`扫描全部节点并自动固定`（按域名去重 → 枚举出口池 → 并行探测 → 每域名固定延迟最低且「ok + 出口校验一致」的
    IP；手动固定过的域名跳过）；**定时巡检**（默认 5 分钟、1–60 可调、默认关闭、开启后持久化）检查自动固定 IP 是否仍可用，
    失败先复测一次，仍不可用则从缓存候选 → 重扫出口池里选最低延迟可用 IP 切换（重载内核 + Selector 快照恢复 + 失败回滚），
    都没有则记 `no-usable` 保留原 pin 下轮再试。`exit-ip-pins.json` 升到 v2（`auto` / `pins` / `items` 元数据，兼容旧
    `{ "pins": {...} }`）；手动固定优先（自动扫描/巡检不覆盖）。
  - 调度在 `:background` 进程内（`ExitIpRuntime` + `ExitIpManager` 协程循环）：VPN/代理服务运行时持续巡检；进程被杀后不再巡检，
    下次打开应用或启动 VPN 时从持久化设置恢复（详见 docs 限制）。
- **签名补强**：fork 签名显式启用 **v1 + v2 + v3**（AGP 默认只有 v1+v2，build.9 在真机报「缺少证书」）；CI 在发布前用
  `apksigner verify --verbose --print-certs` 校验 v1/v2/v3 全为 true 且证书为 fork 证书，失败即 job 失败，并把结果写进
  Release notes 与 `latest-android.json`。
- **Release 变体（提交 `8a41dc68`）**：正式发布物从 debug 变体改为 **release 变体**（非 debuggable、R8 + resource
  shrinking、fork 签名 v1+v2+v3）：`versionName` 为 `2.11.39-build.<n>.Alpha`（不带 `.debug`）；CI 构建
  `:app:assembleAlphaRelease`，并用 `apksigner` 断言 v1/v2/v3 + 证书、用 `aapt2 dump badging` 断言没有
  `application-debuggable` 且 versionName 不含 debug；PR/dispatch 无 secrets 时回退 debug keystore 签名（只跑单测+构建，
  不发布）。`app/proguard-rules.pro` 补了 kotlinx.serialization keep（`Signature`/注解属性、`@Serializable` 类、生成的
  `$$serializer`、`Companion` / `serializer(...)`）与 JNI 桥接 keep（修 R8 下 `Serializer for class '…' is not found`
  导致 Exit IP pins/presets 与更新配置读不出的问题）。release 变体已在 AVD test35 全量回归（含定时巡检/切换、预设、
  UNPIN/UNPIN ALL、设置页、更新页、debug→release 与 release→release 应用内升级、数据保留）；详情见 docs「Release 变体」一节。

### 使用

1. 安装 release APK（GitHub Release 资产，fork 签名、非 debuggable）或本地 debug APK（见「构建」）；首次启动允许通知权限，
   与 CMFA 可同时安装。旧的上游 debug 签名版本需卸载重装；fork 签名的 debug/release 变体同证书，可互相覆盖升级并保留数据。
2. 导入订阅：`Profile` → `+` → `URL`/`File`，或通过 `clash://install-config?url=...` 深链导入，然后在 `Profile` 列表点选使其成为
   Active（主界面显示 `Profile: <name> Activated`）。
3. `Settings` → `Exit IP`（配置页）：选模式（`自动` / `手动` / `关闭`）；在「启用的配置」里勾选要管理的节点域名
   （可用搜索/全选/清空，只显示/处理当前 profile 里 `server` 为域名的节点）；选全局探测目标（E-Hentai / hanime1.me /
   通用 Generic / 已保存预设；自定义预设的编辑与「快捷生成预设」在 `Targets & presets management…` 的详情页里）；
   设巡检间隔（1–60 分钟）→ `Apply interval`；`Scan enabled & pin lowest latency` 扫描启用的配置并按域名固定延迟最低的
   可用 IP；`Patrol now` 立即巡检（仅自动模式）。
4. 回到首页查看「出口 IP」卡片：当前节点（主策略组选中项）、当前出口 IP + 状态（`Active` 生效中 / `Not active` 未生效 /
   `Unverified…` 未校验 / `No usable IP` / `Not pinned`）+ 来源/延迟/最近检查、启用的配置列表与快捷操作
   （`Patrol now` / `Scan & pin`、`Configs`、`Details`）。卡片只在模式≠关闭时显示。
5. 需要单节点扫描/结果表/手动固定/取消固定/预设编辑时进 `Exit IP details`（设置页底部或首页卡片 `Details`）：选节点 →
   选目标/超时/并发 → `Scan exit IPs`；在结果表里点 `Pin`；固定列表显示 `Active · egress <IP> · Used by: <策略组>` 即生效
   （实际出口经内核本地端口访问 `api.ipify.org` 比对过）；`Unpin` / `Unpin all` 恢复该域名轮询解析。手动 `Pin` 会自动
   启用该域名；模式为关闭时固定/扫描被拒绝（先去设置开启）。

注意：扫描会临时重载内核配置，现有连接会短暂中断（与修改覆写设置类似）；扫描期间不要更新订阅或修改覆写（会排队等待），
也不要同时固定/取消固定（会被拒绝并提示）。

### 自动更新（应用内 + GitHub Release）

- 更新源：`https://github.com/fdvecbtwdh/MihomoExitAndroid/releases/latest/download/latest-android.json`
  （`BuildConfig.UPDATE_MANIFEST_URL`，可用 `-PupdateManifestUrl=<url>` 或 `local.properties` 的 `update.manifest.url` 覆盖）。
- 入口：启动 `MainActivity` 时自动检查（Settings → `Check for updates` 页有 `Check for updates on startup` 开关，默认开；
  30 分钟内不重复检查）；也有 `Settings → Check for updates` 手动入口。
- 更新页显示当前版本 / 最新版本 / 更新说明（changelog）/ 下载进度；`Download & install` 后：下载到 `filesDir/updates/*.part`
  → 校验 `size` + SHA-256 → 校验 APK 签名与已装应用一致 → 首次需在系统「Install unknown apps」页打开 `Allow from this source`
  → 返回后自动弹出系统确认框（`Do you want to update this app?`）→ 确认升级。失败（网络、校验不符、大小不符等）都会显示原因
  并删除残留文件，可重试。升级后 profile、设置、`exit-ip-pins.json` 保留。
- 版本号：`versionCode = 211039 + buildNumber`、`versionName = 2.11.39-build.<buildNumber>`；`buildNumber` 依次取
  `-PbuildNumber`、`local.properties` 的 `build.number`、`0`。CI 传 `-PbuildNumber=${github.run_number}`，所以每次 push 的新
  Release 的 `versionCode` 递增；release 变体 `versionName` 形如 `2.11.39-build.13.Alpha`（alpha flavor 的 `.Alpha` 后缀，
  正式发布物不带 `.debug`），debug 变体形如 `2.11.39-build.6.Alpha.debug`。
- 签名：`debug` 与 `release` 变体在配置了 fork keystore 时都用 fork key 签名（`signingConfigs.create("fork")`，读环境变量
  `MIHOMOEXIT_KEYSTORE_PATH` / `MIHOMOEXIT_KEYSTORE_PASSWORD` / `MIHOMOEXIT_KEY_ALIAS` / `MIHOMOEXIT_KEY_PASSWORD`，或
  `local.properties` 的 `mihomoexit.signing.keystore` / `.password` / `.alias` / `.key.password`）。keystore 与密码不入库
  （本机在 `C:\Users\gusiy\tools\mihomoexit-signing\`，证书 SHA-256 `36c772b8…3c58cb`）。GitHub Actions 用仓库 Secrets
  `ANDROID_KEYSTORE_BASE64`（keystore 的 base64）、`ANDROID_KEYSTORE_PASSWORD`、`ANDROID_KEY_ALIAS`、`ANDROID_KEY_PASSWORD`
  在 runner 临时目录解码并在 job 末尾删除。fork 签名显式启用 **v1 + v2 + v3**（`enableV1Signing/enableV2Signing/
  enableV3Signing = true`；build.9 只有 v1+v2，真机报「缺少证书」）；CI 在构建后用 `apksigner verify --verbose --print-certs`
  校验 v1/v2/v3 全为 true 且证书为 fork 证书，失败即 job 失败，并把签名摘要写进 Release notes 与 `latest-android.json`。
- 本地复现：`gh release download` 或本地自建更新源即可，例如 `python -m http.server 18080 --bind 127.0.0.1`（模拟器内经
  `http://10.0.2.2:18080/latest-android.json` 访问，需用 `-PupdateManifestUrl=http://10.0.2.2:18080/latest-android.json` 编译
  APK；`network_security_config.xml` 已对 `10.0.2.2`/`127.0.0.1`/`localhost` 放开 cleartext）。用
  `-PbuildNumber=1` / `-PbuildNumber=2` 各编一个 APK，生成 `latest-android.json`（`versionCode` 211041、`apk`、`size`、
  `sha256`、`apkUrl`、`changelog`），先装 build.1 再走更新页即可复现整条链路。
- 换签名（旧 debug 签名 → fork 签名）必须卸载重装，会清应用数据：E2E 时先在 build.1 上重新导入 profile、固定一个出口 IP，
  再升级到 build.2 校验数据保留。

### 构建

要求：

- JDK **21**（上游 `build.gradle.kts` 使用 `JavaVersion.VERSION_21`，JDK 17 或 25 都不行）；
- Go 1.26（`core` 的 `gradle-plugin` 会调用 PATH 里的 `go` 交叉编译 Android 版 mihomo 内核；本机用官方 go1.26.12）；
- Android SDK：`platforms;android-35`、`build-tools;35.0.0`、`ndk;29.0.14206865`、`cmake;3.22.1`；
- Git 子模块：`git submodule update --init --recursive`（`core/src/foss/golang/clash` → MetaCubeX/mihomo）。

```powershell
git submodule update --init --recursive

# local.properties（不提交，已在 .gitignore）
#   sdk.dir=C\:\\Users\\<you>\\AppData\\Local\\Android\\Sdk
#   build.abis=x86_64        # 可选，只构建指定 ABI（默认 arm64-v8a,armeabi-v7a,x86,x86_64）

$env:JAVA_HOME  = "C:\path\to\jdk-21"
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
$env:Path = "$env:JAVA_HOME\bin;C:\path\to\go\bin;$env:Path"
$env:GOPROXY = "https://goproxy.cn,direct"; $env:GOSUMDB = "sum.golang.google.cn"; $env:GOTOOLCHAIN = "local"

.\gradlew.bat :app:assembleAlphaDebug
```

`app:downloadGeoFiles` 默认会从 GitHub 下载 `geoip.metadb` / `geosite.dat` / `ASN.mmdb` / `BundleMRS.7z` 到
`app/src/main/assets/`（已被 gitignore）。本机 GitHub 下载慢时，可先把现有 Clash Party 的这几个文件复制进 `app/src/main/assets/`，
再用 `.\gradlew.bat :app:assembleAlphaDebug -x downloadGeoFiles` 跳过下载。

产物：`app/build/outputs/apk/alpha/debug/mihomoexit-<versionName>-alpha-<abi>-debug.apk`（未配置 fork keystore 时为上游 debug
签名，配置后为 fork 签名；例如 `mihomoexit-2.11.39-build.2-alpha-universal-debug.apk` 或本机不传 buildNumber 时的
`mihomoexit-2.11.39-alpha-x86_64-debug.apk`）。加 `-PbuildNumber=<n>` 生成递增版本（见「自动更新」）。

release 变体（正式发布物，R8 + resource shrinking、非 debuggable）：

```powershell
# 本机首次 release 构建约 16–21 分钟；TMP/TEMP/GOCACHE 放到空间足够的盘（C 盘不足时 Go 链接会 not enough space）
$env:TMP = "F:\buildtmp"; $env:TEMP = "F:\buildtmp"; $env:GOCACHE = "F:\gocache"
.\gradlew.bat --no-daemon :app:assembleAlphaRelease -PbuildNumber=<n> -x downloadGeoFiles
```

产物：`app/build/outputs/apk/alpha/release/mihomoexit-<versionName>-alpha-universal-release.apk`（`versionName` 形如
`2.11.39-build.13.Alpha`；x86_64 单 ABI 约 52 MB，CI 4 ABI universal 约 132 MB）。

### 使用已有 AVD 的模拟器（如 test35）

```powershell
$adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
& "$env:LOCALAPPDATA\Android\Sdk\emulator\emulator.exe" -avd test35 -no-window -no-audio -no-snapshot-save
& $adb install -r app\build\outputs\apk\alpha\debug\cmfa-2.11.39-alpha-x86_64-debug.apk
& $adb shell am start -n org.mihomoexit.android/com.github.kr328.clash.MainActivityAlias
# 关闭：& $adb emu kill
```

测试订阅不要提交到仓库。可以只读复制一份本机 Clash Party 的 profile 到临时目录，起一个本地 HTTP 服务（仅监听 127.0.0.1），
模拟器里用 `http://10.0.2.2:<port>/<file>` 导入（应用内 `New Profile → URL` 或深链 `clash://install-config?url=...`）。

### 测试

```powershell
.\gradlew.bat :service:testAlphaDebugUnitTest :app:testAlphaDebugUnitTest
```

Kotlin 单测（JVM，共 84 个用例）：`service` 74 个——
- 第一阶段 42 个：DNS 报文构造/解析/出口池枚举、响应分类顺序（banned/blocked/ok/failed/timeout）、配置与 pin 合并
  （`mergeExitIpHosts`、pins JSON）、探测计划、默认节点解析、生效状态三态与「内核未运行」区分、结果按节点归属
  （`exitIpJobMatchesNode`），以及经本地 HTTP 代理的探测/重定向/超时/ipify 校验（进程内假代理）；
- 第二阶段 32 个：`ExitIpAutoTest` 11（可用性判定、按延迟排序/排除、`decideExitIpPatrol` 的 keep/confirm/confirm 恢复/
  缓存候选切换/重扫/重扫切换/无可用、`pickNodeForHost`/`groupExitIpNodesByHost`、间隔钳制、存储的 target 解析）、
  `ExitIpPresetsPinsTest` 11（pins v1 兼容、v2 items/auto 解析清洗与钳制、损坏回退、v2 保存回环、预设解析跳非法/重复、
  保存回环、upsert 新建/更新保留 createdAt、非法输入、删除）、`ExitIpInspectTest` 10（HTML 实体/标题、JSON 接口不猜词、
  CF 挑战页识别/预填、正常 HTML 关键词、错误兜底、hanime1/Generic 分类、CF 关键词与检测开关、状态码/重定向选项、显式空关键词、
  内置目标归一化）。
`app` 10 个（`UpdateLogicTest`）：`latest-android.json` 解析与非法输入拒绝（versionCode、sha256、apk 文件名、apkUrl 协议、
size/minSdk 等）、按 versionCode 比较、APK URL 兜底推断、SHA-256、下载文件大小/摘要校验、检查与下载/校验/安装/取消状态机、
重新检查时已校验 APK 的复用条件。详见 docs。

### 验证记录（2026-12-27，本机 Windows + AVD test35）

- `.\gradlew.bat :service:testAlphaDebugUnitTest` → `BUILD SUCCESSFUL`，42 tests / 0 failed。
- `.\gradlew.bat :app:assembleAlphaDebug -x downloadGeoFiles` → `BUILD SUCCESSFUL`，产出
  `cmfa-2.11.39-alpha-x86_64-debug.apk`（91,618,265 字节，SHA-256 `2D7C5E318E35EB1271706135AD8A28212BF342DD1CDD9DD6C4F5B6995011E4D6`；
  `applicationId=org.mihomoexit.android`，启动 Activity `org.mihomoexit.android/com.github.kr328.clash.MainActivityAlias`）。
  本机只编了 x86_64。
- 本机 AVD `test35`（Android 15 x86_64）端到端：导入裁剪后的测试订阅（6 KB，真实 alidns 轮询域名节点，未入库）→
  Exit IP 页选择默认节点 `🇲🇾马来-A(通用)` → **一次** E-Hentai 扫描：约 3 秒完成，池 7 个 IP，
  `Done: ok 2 · rate-limited 5 · blocked 0 · timeout 0 · failed 0`，7 个 IP 的 ipify 出口校验全部一致（2 个可用 IP：
  `52.198.161.122` 862ms、`172.197.203.152` 1155ms；其余被限流并显示 ban 到期时间）→ 自定义目标
  `https://api.ipify.org?format=json`（关键词 `ip`）扫描 `ok 7` → 固定 `52.198.161.122`：
  `files/clash/exit-ip-pins.json` 写入对应域名→IP，固定状态显示 `Active · egress 52.198.161.122 · Used by: 🚀 节点选择`，
  logcat 可见经本地端口 `--> api.ipify.org` 匹配 `🚀 节点选择[🇲🇾马来-A(通用)]` → 取消固定后 pins 清空、状态恢复、
  结果与节点选择保留。
- 协调者 UAT（Orca / AVD test35，用户视角手动）：Settings → Exit IP 入口/布局正常；Custom URL 扫描在 VPN 关闭与开启下均
  `Done: ok 7`、出口校验一致；PIN → `Active · egress` 匹配且 pins 正确；force-stop 冷重启后 pin 保留、启动 VPN 后恢复 `Active`；
  单个 UNPIN、UNPIN ALL、节点下拉切换正常，UNPIN ALL 后 pins 为 `{}`。
- 第二轮修复验证（UAT 发现的问题）：`clash_meta_for_android` 编译值为 `MihomoExit`（VPN 授权弹窗/服务标签等）；
  切到 `🇯🇵日本-A(通用)` 后 Done 汇总消失、结果区提示按节点扫描、旧结果与 PIN 按钮隐藏，切回 `🇲🇾马来-A(通用)` 结果恢复；
  冷启动未起服务时固定项显示 `Unverified · core not running (start service/VPN to verify)`，启动 VPN 后变为 `Active`。
- 第三轮应用内更新验证：单测 51/51 通过（`service` 42 + `app` 9）；AVD `test35` E2E 用本地 HTTP 更新源
  （`http://10.0.2.2:18080/latest-android.json`，fork 签名）从 `2.11.39-build.1.Alpha.debug (211040)` 升到
  `2.11.39-build.2.Alpha.debug (211041)`：启动自动检查弹 `Update available: …` → 更新页显示
  当前/最新版本与 changelog → bad sha256 manifest 报 `SHA-256 verification failed; the downloaded file was discarded`
  且 `files/updates` 无残留 → good manifest 下载校验后提示 `Allow Install unknown apps for MihomoExit…` →
  系统 `Install unknown apps` 打开 `Allow from this source` → 自动弹系统 `Do you want to update this app?` → `UPDATE` →
  `App installed.`；升级后 `versionCode=211041`，profile 仍 Active（`mihomoexit-e2e Activated`）、`exit-ip-pins.json`
  仍保留 `48.198.72.124` 且启动 VPN 后恢复 `Active · egress 48.198.72.124`，更新页显示 `You are on the latest version`；
  期间发现并修复启动自动检查在主线程做网络请求的 bug（`bbc4b074`）。CI 推送发布 Release：`android-v2.11.39-build.5`
  （Publish 步骤因 `--json … isLatest` 字段不存在报错，release 本身已发布）→ 修复后 `android-v2.11.39-build.6`
  （`versionCode 211045`）→ `android-v2.11.39-build.7`（211046）→ 第四轮审查修复后 `android-v2.11.39-build.8`（`versionCode 211047`，
  APK 150,576,404 字节、`sha256 d21399a7…92e40a`，3 资产齐全、非 prerelease、`Latest`，`releases/latest/download/latest-android.json`
  的 `sha256` 与 `.apk.sha256`/资产 digest 一致，旧 release 保留、tag 不冲突）。E2E 未用 e-hentai 目标（自定义
  `https://api.ipify.org?format=json`，`Done: ok 8`）。
- 独立审查后的第四轮修复（`977910c0`）：PR 构建不再需要签名 secrets（回退 debug 签名，只有 push 发布 fork 签名 Release）；
  安装前额外校验 APK 包名与 `versionCode`（`archive.packageName == 应用包名`、`versionCode == manifest.versionCode`）；下载加
  硬上限（300 MB）与「超过 manifest 声明大小立即中止」、`Content-Length` 与声明不符直接失败；安装流程加互斥防止重复拉起系统
  安装器；重新检查时若 manifest 未变且本地文件仍匹配则复用已校验 APK；启动自动检查只在检查完成后写节流时间戳，启动时清理
  残留 `.part`。单测 52 个通过；AVD 上再做一轮 E2E：已装的 build.2（211041）→ 启动自动检查弹 `Update available:
  2.11.39-build.3.Alpha.debug` → 更新页 → `DOWNLOAD & INSTALL`（权限已授予，直接）系统 `Do you want to update this app?` →
  `UPDATE` → `App installed.` → `versionCode=211042`、profile 仍 Active、pin 保留、`files/updates` 在 `UpToDate` 后清空、
  启动 VPN 后 `Active · egress 48.198.72.124`。期间 `Download failed: unexpected end of stream` 已定位为本地测试服务
  `sendall` 后立刻关闭连接经模拟器 SLIRP 的竞态（`toybox nc` 直下完整、服务加 3 秒关闭延迟后一次成功），非应用逻辑问题。
- 签名补强（`9a7fd321`，真机报「缺少证书」）：fork 签名显式开 v1+v2+v3；本地 APK 与 CI Release `android-v2.11.39-build.10`
  （run `52149872656`，`versionCode 211049`，APK 150,576,394 字节，`sha256 115a8a23…3513d`）`apksigner verify --verbose
  --print-certs` 均为 `v1=true v2=true v3=true`，证书 `36c772b8…3c58cb`；CI 在发布前校验并在 notes/`latest-android.json` 写入
  `Signature: v1=true v2=true v3=true cert_sha256=…`。当时 Release 仍是 debug 变体（随后已切到 release 变体，见下条）。
- 第二阶段（预设/CF/自动/巡检）验证：单测 84 个全过（`service` 74 + `app` 10）；AVD 上从 `build.3`（211042）经应用内更新升到
  本地 `build.11`（211050，v1+v2+v3 fork 签名）后（`serve4.py` 本地源、第一次流错误后 RETRY 成功、系统确认、`App installed`），
  再用 `adb install -r` 装 `build.12`/`build.13`（UI 修复）验证：快捷生成 `https://api.ipify.org?format=json` → `HTTP 200 ·
  via proxy · OK`，预填表单并保存预设 `ipify` → 改名 `ipify-v2`（`okStatuses [200]`、`followRedirects false`、createdAt 保留）
  → 删除；`Scan all nodes & auto-pin`（目标 ipify-v2）`Done: 10/10 domains processed, 7 auto-pinned`（另 3 个域名 DNS 无 A 记录），
  `exit-ip-pins.json` 为 v2（`auto` + `source:auto` + target 快照 + candidates），选中域名 `Active · egress …`；开自动模式、间隔 1
  分钟 → 定时轮次 `checked 7 auto pin(s): keep 7` 并更新每项 `lastCheck*`；把 `hkv6c…` 的 pin 改成 `192.0.2.123` 后「立即巡检」
  → 复测 → 缓存候选 → 切换 `172.197.201.219`（`lastSwitchFrom=192.0.2.123`、`switched 1`、`hot-reloaded core`），页面显示
  `Active · egress 172.197.201.219`；重装/重启进程后 `auto.enabled/intervalMinutes` 与 7 条 pin 保留；关自动模式后 72 秒
  `lastRunAt` 不再变化；手动 `PIN` 记 `source:manual` + 目标/延迟/`manual pin`，随后 `Scan all` 该域名 `Manual pin kept …
  (skipped)`、巡检 `checked 6 auto pin(s)`；`UNPIN`/`UNPIN ALL` 正常；hanime1 预设 1 次单节点扫描（`🇯🇵日本-A(通用)`，池 2 个）→
  `Done: ok 0 · blocked 2`，两条 `Cloudflare challenge · Cloudflare challenge page (attention required)` 且出口校验一致
  （hanime1 共 2 次请求，E-Hentai 0 次）。
- release 变体 / R8（提交 `8a41dc68`）：单测 84 个全过；CI run `52212639676` → Release `android-v2.11.39-build.13`
  （`versionCode 211052`、`2.11.39-build.13.Alpha`、APK `mihomoexit-android-2.11.39-build.13.Alpha.apk`
  131,905,386 字节、`sha256 af34797b…a169e`、`variant: release`、`debuggable: false`、`signature: v1=v2=v3=true`）；
  AVD test35 全新安装该 release APK 回归（profile Active、单节点扫描 `ok 6`、PIN/egress 匹配、快捷生成 `HTTP 200`、预设保存、
  VPN、`SCAN ALL` `Done: 10/10 domains processed, 6 auto-pinned`、`PATROL NOW`、设置各页、VPN 关时真实 GitHub 更新检查
  `You are on the latest version`、VPN 开时 GitHub `Connection reset` 不崩）；本地 release 构建（R101–R103）验证
  debug→release 与 release→release 应用内升级（`D100 211139` → `R101 211140` → `R102 211141`，系统确认框 → `App installed.`，
  数据保留）、定时巡检连续多轮 keep/真实切换（`Switched 13.78.27.229 → 20.243.69.220` 等，热重载）、自动模式关→开重排、
  UNPIN / UNPIN ALL、预设删除、`SCAN ALL` 恢复 7 条 auto pin。详见 docs「Release 变体」一节。
- release 变体后续（`ac84c807`，run `52231599156` → Release `android-v2.11.39-build.14`，`versionCode 211053`、APK
  `mihomoexit-android-2.11.39-build.14.Alpha.apk` 131,905,873 字节、`sha256 45ff3f57…a6fb2`，本机 `apksigner` v1/v2/v3=true +
  证书一致、`aapt2` 无 `application-debuggable`）；AVD 上装该 CI release APK：更新页对默认 GitHub 源显示
  `Current/Latest 2.11.39-build.14.Alpha (211053)` / `You are on the latest version`，开自动模式后正好 +60s 出现
  `timer patrol starting (interval=1 min)` → `patrol (timer) completed: checked 7 auto pin(s): keep 7`。调度器补了
  `timer patrol skipped: <reason>`（仅状态变化一条）；docs/README 与 `lastSkipReason` 清理随后的提交再触发一次 CI（应用行为相同）。
- UI 重构（第三阶段）：单测 102 个全过（原 84 + 新增 `ExitIpHomeSettingsTest` 18：模式/迁移、启用域名清洗、生效固定、
  全局目标往返、首页当前节点/出口状态推导）；本地 debug 构建（`-PbuildNumber=200/201`，x86_64）AVD test35 E2E：旧 v2 数据
  迁移为 v3（`mode=manual`、7 个已固定域名启用）→ 首页卡片显示 `Manual` / `Enabled configs (7)` / 各行 pin；启动 VPN 后
  当前节点 `🚀 节点选择 → 🇲🇾马来-A(通用)`、出口 IP `48.198.72.225` `Active`；Proxy 页切到 `🇺🇸美国-A(通用)` 后首页节点/出口 IP
  随之刷新；设置页（模式/间隔/启停/启用域名复选与全选清空/全局目标下拉/摘要）、`Scan enabled & pin lowest latency`（只扫
  2 个启用域名）、`Patrol now`、模式 Off（首页卡片隐藏、hosts 不应用）、模式 Auto（+60s `timer patrol starting` →
  `checked 2 auto pin(s): keep 2`，真实切换 `184.32.88.59 → 20.230.135.129` 后首页/设置页自动更新）；首页快捷
  `Scan & pin` / `Patrol now`；详情页（模式说明、目标下拉回显、禁用域名 pin 标注 `Not applied (host not enabled)`）；详见 docs
  「第三阶段：UI 重构」。独立审查后修复（`30461934`、`17c74c17`、`dc0d5cd5`）：内核未加载时 pin 一律显示未校验（不再误报
  `Not active`）；扫描/巡检失败回滚只回滚 pins、保留并发修改的 v3 设置；设置页连续快速勾选不丢更新（pending 集合 + CheckBox
  原地更新）；详情页 Generic 表单字段持久化为全局目标。CI：run `52289556279` → Release `android-v2.11.39-build.20`
  （`versionCode 211059`、APK 131,974,192 B、sha256 `cce1c7c3…f60662`，`apksigner` v1/v2/v3=true + 证书一致、`aapt2` 无
  `application-debuggable`），AVD 上覆盖安装 build.20 后首页卡片/设置页/详情页正常。
- UI 重构（第四阶段：首页快捷区 + 单页 Exit IP）：单测 109 个全过（原 102 + 新增 7：`buildExitIpNodePicker` 主组/嵌套/兜底/主组只含嵌套组时的回退、`buildExitIpCandidates` 排序/固定项兜底/空 job/取消的 job 只保留已固定行）；本地 debug 构建（`-PbuildNumber=300/301/302`，x86_64）AVD test35 E2E：首页紧凑 Exit IP 卡片（`Exit IP / Manual / DETAILS`、`Node 🇲🇾马来-A(通用) ›`、`● — Unverified` → VPN 后 `● 20.230.246.46 OK`）；`Choose node` 对话框（主组 10 节点单选，当前项打勾）点选即切并刷新；`SWITCH` 弹层首次无缓存自动扫描 → 候选按延迟排序（`IP · 延迟 · 短状态`）→ 点行即固定并关闭、首页变 `85.211.255.50 OK`；重开立显缓存且 `✓` 迁移；`RESCAN` 进度 `Scanning 0/4…` + `CANCEL`；弹层 `Auto` 开关 = mode auto/manual；Exit IP 页（Settings → Exit IP 直达）`Mode/Node(默认主组当前节点)/Target` 三行下拉 + `TARGETS & PRESETS`、`SCAN`（Generic 目标，logcat 仅 `api.ipify.org`）→ `OK 4 · …`、`PIN`→`PINNED`、Pinned 列表（含禁用域名 `Not enabled`）、间隔 `SAVE`、`Auto` 开关（`Last 04:50 · Next 04:57`）、`PATROL NOW`（`checked 1 auto pin(s): keep 1`）、`SCAN ALL & AUTO-PIN`（`Done 2/2 · 1 pinned`）、`Enabled domains 2/10` 折叠/勾选/取消；Mode→Off 首页只剩 `Exit IP is off` + `TURN ON`，切回 Manual 恢复；目标与预设子页 `FETCH`（`HTTP 200 · - · 1336 ms · proxy / OK`）→ `SAVE` → Target 下拉出现 `ipify` 并选中 → 切回 Generic → `DELETE` 清空；期间修复两个 bug（单节点 SCAN 未带 target 误用 E-Hentai → 改用全局 target；Exit IP 页 Node 默认成 `All` → 默认 `defaultNode`）；独立审查（`db314013`）发现 1 重要 + 4 次要并全部修复（取消的扫描只保留已固定行、弹层仅可用候选可点；`beginScan`/`PIN` 加 off 守卫；主组只含嵌套组时节点对话框用解析节点所在组；`Design.onDestroy` 关闭弹层/对话框；`ExitIpActivity` 恢复 500 ms ticker），AVD 复验：`RESCAN` 中途 `CANCEL` 后弹层只剩 `48.198.72.225 ✓`、重开走缓存；Off 时 `SCAN`/`PIN` 均禁用。CI 结果见下一条（文档提交触发）。
- 第四阶段 CI release：`db314013` → run `52454796953`（#22）→ `android-v2.11.39-build.22`（`versionCode 211061`，审查修复前，已被 #23 取代）；`bfea5aa6` → run `52458147041`（#23）→ `android-v2.11.39-build.23`（`versionCode 211062`、APK 131,954,899 B、sha256 `6fd43c39…ac810a`，本机 `apksigner` v1/v2/v3=true + 证书 `36c772b8…3c58cb`、`aapt2` `2.11.39-build.23.Alpha` + 无 `application-debuggable`），AVD 上覆盖安装后首页卡片 / `Choose node` / `SWITCH` 弹层扫描与固定 / Exit IP 页冒烟通过；其后仅文档提交触发的 build.24 应用行为相同，最新以 `releases/latest` 为准。
- 完整命令原文、输出与未验证项见 `docs/exit-ip-picker-android.md`。

### 已知限制

- **扫描会短暂重载内核**、现有连接会短暂中断（Android 内核是进程内 `.so`，没有独立临时内核）。
- **大 profile 的 URL 导入**：本机实测 ≥ ~48 KB 的订阅通过 URL 导入会在内核 `component/http` 读响应体时失败
  （`unexpected EOF`，4–40 KB 成功）；与上游/Go/模拟器环境的根因未确认。可用裁剪到 <40 KB 的 profile 或 `File` 方式（未验证）导入。
- **固定按节点域名生效**：同一域名的所有节点共享固定；选择其它节点的策略组不触发校验，固定状态显示
  「未校验 · 当前没有策略组选中该域名节点」；服务未运行冷启动时显示「未校验 · 内核未运行（启动服务/VPN 后校验）」。
- 通过 `proxy-providers`（远程节点集）引入的节点不在 `proxies` 列表中，无法在出口 IP 页选择扫描（`hosts` 固定对其仍生效）。
- **未验证**：取消扫描的 UI 端到端流程；设备上「未生效」固定状态；E-Hentai 目标在 VPN 开启下的扫描（VPN 开启验证的是自定义目标）；
  其他语言与深色主题；真实手机。CI 已用 MetaCubeX Go 1.26 + GOROOT 补丁成功编译 4 个 ABI（arm64-v8a / armeabi-v7a / x86 / x86_64）
  并产出 APK，但 32 位与 arm64 未在设备上运行；本机只运行验证了 x86_64（官方 Go 1.26.12，未套补丁）。
- **CI 已验证**：推送 `feat/exit-ip-picker` 后 GitHub Actions 多次运行 `.github/workflows/android-build.yml` 均 `success`
  （首轮 `51993087613`；UAT 修复提交 `2ff0f742` 的 run `51997107240`，2026-12-26T19:38:50Z）：Kotlin 单测（42 个）+
  `app:assembleAlphaDebug`（4 ABI）+ artifact 上传全部成功。第三轮更新提交：run `52118510176`（`b873459e`）发布
  `android-v2.11.39-build.5` 但校验步骤报错（`isLatest` 字段），修复 `bbc4b074` 后 run `52120608707`（首跑遇
  `raw.githubusercontent.com` 503 瞬时失败，`gh run rerun --failed` 后 success）发布 `android-v2.11.39-build.6`
  （`versionCode 211045`）；docs 提交 run `52122264183` → `android-v2.11.39-build.7`（211046）；第四轮修复 run `52123723826`
  → `android-v2.11.39-build.8`（211047，`latest` 指向它；旧 release 保留、tag 不冲突）。PR/`workflow_dispatch` 只跑单测 +
  构建 APK（无 fork 签名、不做签名校验/不生成资产/不发 Release）。
- **应用内更新的限制**：安装必须由用户在系统确认框点「更新」（Android 不允许应用静默安装），Android 8+ 首次还要在系统设置页
  允许「来自此来源的应用」；换签名（上游 debug 签名 ↔ fork 签名）需卸载重装并清数据。`latest-android.json`/APK 默认从 GitHub
  Release 下载（VPN 开启时经内核 TUN 转发）。本地测试服务在 62 MB `sendall` 后立刻关闭连接时，经模拟器 SLIRP 偶发
  `Download failed: unexpected end of stream`（`toybox nc` 直下完整，服务加 3 秒关闭延迟后一次成功；失败不残留、可重试）。
  `RETRY` 复用已取得的 manifest（manifest 变更后需先 `CHECK FOR UPDATES`）。本机直连 github.com 超时，设备 E2E 的下载/安装
  用本地 HTTP 更新源覆盖 `UPDATE_MANIFEST_URL`；模拟器 VPN 关闭时可直连 GitHub，release 变体实测拉到真实
  `releases/latest/download/latest-android.json` 并显示 `You are on the latest version`，但「从 GitHub Release 下载 APK → 安装」
  未在设备端走通（Release 资产/JSON/`latest` 经 API 与代理校验）。
  Release 现为 **release 变体**（约 132 MB，4 ABI universal，`versionName` 形如 `2.11.39-build.13.Alpha`）。取消下载、签名不符分支
  只做单测覆盖，未在设备上端到端触发；真机/arm64 未验证。
- **第二阶段（预设 / 自动模式）的限制**：定时巡检调度在 `:background` 进程内（`ExitIpRuntime` 协程循环），只在进程存活时
  运行（VPN/代理服务运行时由前台服务保活）；进程被杀/强制停止后停止，下次打开应用或启动 VPN 时从 `exit-ip-pins.json` 的
  `auto.*` 恢复并排下一轮（不补跑，没有 WorkManager）。VPN/代理服务未运行时跳过巡检轮次；调度器在 logcat 打
  `exit-ip: timer patrol starting (interval=…)` 与 `exit-ip: timer patrol skipped: <patrol already running | scan in progress |
  service not running>`（每次状态变化一条），便于定位「定时巡检没跑」。自动扫描目标沿用页面当前选择
  （默认 E-Hentai，大范围扫描请先选「通用」或自定义 ipify 预设）。每次探测会请求目标站点 1 次 + ipify 1 次；10 个域名自动扫描约
  2 分钟。自动扫描进度结果只在内存（进程重启清空；pin/元数据持久化）。快捷生成只抓 1 次（最多 3 次重定向、正文 ≤64 KB、
  不执行 JS）；内核未加载时直连。未在设备验证：自动扫描取消按钮端到端、`no-usable` 分支展示、hanime1 的 ok 出口、真机/arm64。
- **签名 / release 变体**：Release 现为 **release 变体**（`application-debuggable` 不存在、R8 + resource shrinking、
  `versionName` 形如 `2.11.39-build.13.Alpha`、4 ABI universal 131,905,386 字节，fork 签名 v1+v2+v3，CI 逐项校验）。
  此前的 R8 问题（`Serializer for class … is not found`，pins/auto/presets 读不出）已通过 `proguard-rules.pro` 的
  kotlinx.serialization / JNI keep 规则修复并回归（见 docs「Release 变体」）。注意：`proguard-rules.pro` 里
  `com.github.kr328.clash.**` 的 serialization keep（含 `-keepattributes Signature, *Annotation*, …`）与 JNI keep 不能删，
  否则 release 变体会再次读不出 Exit IP 数据/更新配置；本地构建 release APK 需要给 `TMP/TEMP/GOCACHE` 留足空间。
  release 变体的运行验证只在 AVD x86_64（模拟器）上做过，真机 / arm64 / 32 位 release APK 未运行验证。
- **UI（第四阶段）的限制**：「切换」弹层的候选只来自当前主策略组选中节点域名的出口池（上一次单节点扫描/弹层自动扫描的 `job`
  内存缓存，进程重启后需重新扫描；不可切换其它域名，先切节点或到 Exit IP 页扫描）；弹层内取消扫描后该域名缓存变为已取消的空结果
  （再次打开只显示已固定行，需 `RESCAN`）；首页 `Choose node` 对话框只列主策略组（优先 `🚀 节点选择`）的节点成员，嵌套组选中的
  当前项按解析结果打勾（不列组名、不能选策略组）；节点切换用现有 `patchSelector` 不重载内核，固定仍重载内核（连接短暂中断）；
  首页 3 秒轮询 + 事件刷新、弹层扫描中每秒轮询、出口 IP 10 秒缓存；Exit IP 页的 `All` 节点=扫描启用的域名并自动固定（不再有
  「扫描全部节点（含未启用）」入口）。
- 内核 Alpha 分支与上游 CMFA 保持同版本基线（v2.11.39 / mihomo `Alpha` 子模块当前提交）；本 fork 的改动尽量收敛在
  `service/.../exitip/`、`design/ExitIp*`、`ExitIpActivity`、`core` 桥接层和 `ConfigurationModule` 一处加载调用，便于后续同步上游。

### 许可证

本项目与上游 Clash Meta for Android、mihomo 内核同样以 **GPL-3.0** 发布，保留原 `LICENSE`、`NOTICE` 与全部版权声明；
本仓库在原项目基础上做出修改（见上文「本分支的改动」与 `docs/exit-ip-picker-android.md`）。
