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

### 使用

1. 安装 debug APK（见「构建」）；首次启动允许通知权限，与 CMFA 可同时安装。
2. 导入订阅：`Profile` → `+` → `URL`/`File`，或通过 `clash://install-config?url=...` 深链导入，然后在 `Profile` 列表点选使其成为
   Active（主界面显示 `Profile: <name> Activated`）。
3. `Settings` → `Exit IP` → 选择节点（默认主策略组当前节点）→ 需要时切换探测目标/超时/并发 → `Scan exit IPs`。
4. 在结果表里挑「可用 + ✓ 出口 IP 一致」的 IP 点 `Pin`；固定状态列表显示「Active · egress <IP> · Used by: <策略组>」即已生效
   （实际出口经内核本地端口访问 `api.ipify.org` 比对过）。`Unpin` / `Unpin all` 恢复该域名轮询解析。

注意：扫描会临时重载内核配置，现有连接会短暂中断（与修改覆写设置类似）；扫描期间不要更新订阅或修改覆写（会排队等待），
也不要同时固定/取消固定（会被拒绝并提示）。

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

产物：`app/build/outputs/apk/alpha/debug/cmfa-2.11.39-alpha-<abi>-debug.apk`（debug 签名）。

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
.\gradlew.bat :service:testAlphaDebugUnitTest
```

Kotlin 单测（JVM，42 个用例）覆盖：DNS 报文构造/解析/出口池枚举、响应分类顺序（banned/blocked/ok/failed/timeout）、
配置与 pin 合并（`mergeExitIpHosts`、pins JSON）、探测计划、默认节点解析、生效状态三态与「内核未运行」区分、结果按节点归属
（`exitIpJobMatchesNode`），以及经本地 HTTP 代理的探测/重定向/超时/ipify 校验（进程内假代理）。详见 docs。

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
  `app:assembleAlphaDebug`（4 ABI）+ artifact 上传全部成功。
- 内核 Alpha 分支与上游 CMFA 保持同版本基线（v2.11.39 / mihomo `Alpha` 子模块当前提交）；本 fork 的改动尽量收敛在
  `service/.../exitip/`、`design/ExitIp*`、`ExitIpActivity`、`core` 桥接层和 `ConfigurationModule` 一处加载调用，便于后续同步上游。

### 许可证

本项目与上游 Clash Meta for Android、mihomo 内核同样以 **GPL-3.0** 发布，保留原 `LICENSE`、`NOTICE` 与全部版权声明；
本仓库在原项目基础上做出修改（见上文「本分支的改动」与 `docs/exit-ip-picker-android.md`）。
