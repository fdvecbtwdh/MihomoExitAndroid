## MihomoExit for Android

MihomoExit（Android 版）是 [Clash Meta for Android](https://github.com/MetaCubeX/ClashMetaForAndroid)（CMFA v2.11.39，GPL-3.0）的
fork，在保持上游原有功能不变的前提下新增「出口 IP 选择」：枚举节点域名轮询到的出口 IP 池、并行探测每个出口 IP、把挑中的
出口 IP 固定到运行时配置的 `hosts` 里。算法与同源的 Windows 版 MihomoExit 一致。

本仓库：`https://github.com/fdvecbtwdh/MihomoExitAndroid`（应用显示名 `MihomoExit`，`applicationId = org.mihomoexit.android`，
可与 CMFA / Clash Meta 并存）。上游 CMFA 的原始 README 保存在 [`README.upstream.md`](README.upstream.md)。

详细原理、代码清单与验证记录见 [`docs/exit-ip-picker-android.md`](docs/exit-ip-picker-android.md)。

### 本分支的改动

- 设置页（Settings）新增「出口 IP / Exit IP」入口，打开新页面：
  - 节点下拉（`server` 为域名的节点优先；IP 节点提示无出口池；默认选中主策略组当前选中的节点）
  - 探测目标：E-Hentai（默认）或自定义 URL（URL、封禁/限流关键词、正常页面关键词）
  - 超时 3–30 秒（默认 8）、并发 1–16（默认 8）
  - 扫描 / 取消、进度与结果汇总
  - 结果表：出口 IP / 出口校验（ipify 实际出口对比）/ 延迟 / 探测结果（可用、被限流、被拦截、超时、不通）/ 固定；
    结果按节点归属显示——切换节点下拉后旧节点的结果与汇总会被隐藏（提示按节点扫描），切回原节点仍可看到其结果
  - 固定状态列表：生效中 / 未生效 / 未校验 + 取消固定 / 全部取消；服务未运行（冷启动未加载内核）时显示
    「未校验 · 内核未运行（启动服务/VPN 后校验）」，与「当前没有策略组选中该域名节点」区分
- 出口池发现：DoH（dns.alidns.com）找权威 NS 的 IP → 直接向 NS 的 53 端口发 UDP DNS 查询收集池 → 不足时 DoH 递归补充。
- 并行探测：临时把「只改 name/server 的克隆节点 + 本地 mixed 监听端口（proxy=克隆名）」注入当前内核配置，经各端口请求目标站点并
  用 `api.ipify.org` 校验出口 IP；判定顺序 `banned → blocked → ok → failed / timeout`。
- 固定：`filesDir/clash/exit-ip-pins.json` 保存 `{ "<节点域名>": "<IP>" }`；每次加载配置（订阅更新 / 覆写变更 / 重启 / 扫描恢复）
  都会合并进运行时 `hosts`（保留配置里已有的其它条目，pin 优先）；固定/取消固定后重载内核，重载前快照各 Selector 组选中节点，
  重载后只恢复变化过的组，失败回滚 pin。
- 生效状态：仅当某个策略组当前解析到的节点 `server` 是该固定域名时，才经内核本地 HTTP 监听端口请求 `api.ipify.org` 与固定 IP
  比对（10 秒缓存），否则显示「未校验」。
- 身份：`applicationId` 改为 `org.mihomoexit.android`（去掉 alpha/meta 的 `.alpha`/`.meta` 后缀）、应用名改为 `MihomoExit`；
  `clash_meta_for_android` 字符串（首次开启 VPN 的系统授权弹窗 service label、文件提供器/帮助页标题等）全部改为 `MihomoExit`；
  保留 GPL-3.0、原 `LICENSE` / `NOTICE` 与版权声明，并在此注明修改。
- 构建：默认仍 4 个 ABI；可在不提交的 `local.properties` 里用 `build.abis=x86_64` 等只构建部分 ABI。
- 新增 Android 构建 CI：`.github/workflows/android-build.yml`（推送后已在 GitHub Actions 实际跑通：单测 + 构建 4 ABI debug APK + 上传 artifact）。
- **应用内自动更新**（第三轮）：启动自动检查更新（设置页开关，默认开，30 分钟内不重复）、Settings → `Check for updates`
  手动入口与更新页（当前版本 / 最新版本 / 更新说明 / 下载进度 / 校验与安装状态）；按单调递增 `versionCode` 比较
  （`versionCode = 211039 + buildNumber`，`versionName = 2.11.39-build.<n>`，CI 用 `github.run_number`）；下载 APK →
  校验大小 + SHA-256（失败/取消删除 `.part`，不会安装半截文件）→ 比对待装 APK 与已装应用的签名证书 → Android 8+ 首次引导
  「允许来自此来源的应用」→ 系统安装确认（`FileProvider` + `ACTION_VIEW`）完成升级；升级保留 profile、设置与
  `exit-ip-pins.json`。CI 发布带 fork 签名的 GitHub Release（非 prerelease、`--latest`，tag
  `android-v2.11.39-build.<run_number>`）作为更新源，资产为 universal APK、`.apk.sha256`、`latest-android.json`。

### 使用

1. 安装 debug APK（见「构建」）；首次启动允许通知权限，与 CMFA 可同时安装。
2. 导入订阅：`Profile` → `+` → `URL`/`File`，或通过 `clash://install-config?url=...` 深链导入，然后在 `Profile` 列表点选使其成为
   Active（主界面显示 `Profile: <name> Activated`）。
3. `Settings` → `Exit IP` → 选择节点（默认主策略组当前节点）→ 需要时切换探测目标/超时/并发 → `Scan exit IPs`。
4. 在结果表里挑「可用 + ✓ 出口 IP 一致」的 IP 点 `Pin`；固定状态列表显示「Active · egress <IP> · Used by: <策略组>」即已生效
   （实际出口经内核本地端口访问 `api.ipify.org` 比对过）。`Unpin` / `Unpin all` 恢复该域名轮询解析。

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
  Release 的 `versionCode` 递增；实际 `versionName` 形如 `2.11.39-build.6.Alpha.debug`（alpha debug 变体的 AGP 后缀）。
- 签名：`debug` 变体在配置了 fork keystore 时用 fork key 签名（`signingConfigs.create("fork")`，读环境变量
  `MIHOMOEXIT_KEYSTORE_PATH` / `MIHOMOEXIT_KEYSTORE_PASSWORD` / `MIHOMOEXIT_KEY_ALIAS` / `MIHOMOEXIT_KEY_PASSWORD`，或
  `local.properties` 的 `mihomoexit.signing.keystore` / `.password` / `.alias` / `.key.password`）。keystore 与密码不入库
  （本机在 `C:\Users\gusiy\tools\mihomoexit-signing\`，证书 SHA-256 `36c772b8…3c58cb`）。GitHub Actions 用仓库 Secrets
  `ANDROID_KEYSTORE_BASE64`（keystore 的 base64）、`ANDROID_KEYSTORE_PASSWORD`、`ANDROID_KEY_ALIAS`、`ANDROID_KEY_PASSWORD`
  在 runner 临时目录解码并在 job 末尾删除。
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

Kotlin 单测（JVM，共 52 个用例）：`service` 42 个——DNS 报文构造/解析/出口池枚举、响应分类顺序（banned/blocked/ok/failed/timeout）、
配置与 pin 合并（`mergeExitIpHosts`、pins JSON）、探测计划、默认节点解析、生效状态三态与「内核未运行」区分、结果按节点归属
（`exitIpJobMatchesNode`），以及经本地 HTTP 代理的探测/重定向/超时/ipify 校验（进程内假代理）；`app` 10 个（`UpdateLogicTest`）——
`latest-android.json` 解析与非法输入拒绝（versionCode、sha256、apk 文件名、apkUrl 协议、size/minSdk 等）、按 versionCode
比较、APK URL 兜底推断、SHA-256、下载文件大小/摘要校验、检查与下载/校验/安装/取消状态机、重新检查时已校验 APK 的复用条件。
详见 docs。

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
  → `android-v2.11.39-build.8`（211047，`latest` 指向它；旧 release 保留、tag 不冲突）。PR/`workflow_dispatch` 只构建上传
  artifact（无 fork 签名、不发 Release）。
- **应用内更新的限制**：安装必须由用户在系统确认框点「更新」（Android 不允许应用静默安装），Android 8+ 首次还要在系统设置页
  允许「来自此来源的应用」；换签名（上游 debug 签名 ↔ fork 签名）需卸载重装并清数据。`latest-android.json`/APK 默认从 GitHub
  Release 下载（VPN 开启时经内核 TUN 转发）。本地测试服务在 62 MB `sendall` 后立刻关闭连接时，经模拟器 SLIRP 偶发
  `Download failed: unexpected end of stream`（`toybox nc` 直下完整，服务加 3 秒关闭延迟后一次成功；失败不残留、可重试）。
  `RETRY` 复用已取得的 manifest（manifest 变更后需先 `CHECK FOR UPDATES`）。本机直连 github.com 超时，设备 E2E 用本地 HTTP
  更新源覆盖 `UPDATE_MANIFEST_URL`，GitHub Release 默认 URL 的设备端完整链路未在模拟器实测（Release 资产/JSON/`latest` 经
  API 与代理校验）。Release 为 debug 变体（约 150 MB，4 ABI universal，`versionName` 带 `.Alpha.debug`）。取消下载、签名不符分支
  只做单测覆盖，未在设备上端到端触发；真机/arm64 未验证。
- 内核 Alpha 分支与上游 CMFA 保持同版本基线（v2.11.39 / mihomo `Alpha` 子模块当前提交）；本 fork 的改动尽量收敛在
  `service/.../exitip/`、`design/ExitIp*`、`ExitIpActivity`、`core` 桥接层和 `ConfigurationModule` 一处加载调用，便于后续同步上游。

### 许可证

本项目与上游 Clash Meta for Android、mihomo 内核同样以 **GPL-3.0** 发布，保留原 `LICENSE`、`NOTICE` 与全部版权声明；
本仓库在原项目基础上做出修改（见上文「本分支的改动」与 `docs/exit-ip-picker-android.md`）。
