## MihomoExit for Android

MihomoExit（Android 版）是 [Clash Meta for Android](https://github.com/MetaCubeX/ClashMetaForAndroid)（CMFA v2.11.39，GPL-3.0）的 fork：保留上游原有功能，新增「出口 IP 选择」——枚举节点域名轮询到的出口 IP 池、并行探测、把选中的出口 IP 固定到运行时配置的 `hosts`。算法与同源的 Windows 版 MihomoExit 一致。

- 仓库：`https://github.com/fdvecbtwdh/MihomoExitAndroid`
- 应用显示名 `MihomoExit`，`applicationId = org.mihomoexit.android`，可与 CMFA / Clash Meta 同时安装（`clash_meta_for_android` 等字符串改为 `MihomoExit`：VPN 授权弹窗、服务标签、文件视图、帮助页标题等）。
- 上游原始 README：[`README.upstream.md`](README.upstream.md)；开发文档（架构、数据文件、IPC、CI、验证记录）：[`docs/exit-ip-picker-android.md`](docs/exit-ip-picker-android.md)。

### 本分支改动

**出口 IP 选择**

- **出口池发现**：经 DoH（dns.alidns.com）找到权威 NS，直接向 NS 发 UDP DNS 查询收集该域名的 A 记录；不足时用 DoH 递归补充。
- **并行探测**：临时把候选 IP 注入当前内核（克隆节点 + 本地 mixed 监听端口），经每个候选请求探测目标，并用 `api.ipify.org` 校验实际出口 IP。
- **探测目标**：内置 `E-Hentai`、`hanime1.me`、`Generic`（默认 URL `https://api.ipify.org?format=json`，只看状态码与 Cloudflare 拦截），另可自定义目标与保存预设。所有目标默认开启 **Cloudflare 挑战检测**；判定顺序 `banned → blocked → ok → failed / timeout`。
- **快捷生成预设**：输入一个 URL，抓取一次响应，自动识别状态码 / 标题 / Cloudflare 标记 / 候选关键词，填入可编辑表单后保存为预设。
- **固定与 hosts 合并**：结果表点 `PIN` 把出口 IP 写入 `files/clash/exit-ip-pins.json`；每次加载配置都会把生效的固定项合并进运行时 `hosts`（保留配置原有条目，同名条目以固定为准）。`UNPIN` / `CLEAR ALL` 恢复域名轮询。
- **生效状态**：只有当某个策略组当前解析到的节点域名等于固定域名时，才经内核本地端口请求 `api.ipify.org` 与固定 IP 比对（10 秒缓存），否则显示未校验。
- **模式与启用域名**：`Manual`（默认）/ `Auto` / `Off` 三选一；只有「启用的域名」参与自动扫描、固定与巡检（`Off` 不应用固定、不巡检）。
- **自动模式 / 巡检 / 自动切换**：自动扫描启用的域名并自动固定延迟最低的可用 IP（手动固定不覆盖）；定时巡检（默认 5 分钟，1–60 可调）检查自动固定项，不可用先复测，仍不可用则从缓存候选或重扫出口池切换最低延迟的可用 IP，都没有则保留原固定并记 `no-usable`。

**其它**

- **应用身份**：应用名 `MihomoExit`、`applicationId org.mihomoexit.android`；保留 GPL-3.0、原 `LICENSE` / `NOTICE` 与版权声明。
- **签名与 release 变体**：正式发布物为 `release` 变体（R8 + resource shrinking，非 debuggable），fork 签名显式启用 **v1 + v2 + v3**；CI 构建 4 ABI universal APK，`apksigner` / `aapt2` 校验签名与非 debuggable 后发布 GitHub Release。
- **CI**：`.github/workflows/android-build.yml`（push 自动跑单测 → 构建 release APK → 校验 → 发布 Release）。
- **应用内自动更新**：启动自动检查（可关，30 分钟内不重复）与 Settings → `Check for updates`；按 `versionCode` 比较，下载 APK → 校验大小、SHA-256、签名证书、包名与版本 → 系统安装确认升级，升级保留数据。
- **构建开关**：`local.properties` 的 `build.abis` 可只构建部分 ABI（默认 4 个）。

### 使用

1. **安装**：从 GitHub Release 下载 `mihomoexit-android-<versionName>.apk`（release 变体，4 ABI universal，约 132 MB）。fork 签名与上游 debug 签名不同：已装上游 debug 版本的设备需先卸载；fork 签名的 debug/release 变体同证书，可互相覆盖升级并保留数据。
2. **导入订阅**：`Profile` → `+` → `URL` / `File`，或打开 `clash://install-config?url=...` 深链导入，再在 `Profile` 列表点选使其成为 Active（主界面显示 `<name> Activated`）。
3. **启动**：点首页连接卡片（`Tap to start`），按系统提示授权 VPN。
4. **首页「出口 IP」快捷区**（`Off` 以外模式显示）：
   - 标题行：`Exit IP` + 模式短标签（`Manual` / `Auto`）+ `Details`（进 Exit IP 页）。
   - `Node` 行：显示主策略组当前节点，点击弹 `Choose node` 单选对话框，点一项立即切换主策略组节点并刷新首页。
   - `Exit IP` 行：色点 + 当前出口 IP + 短状态（`OK` / `Not active` / `Unverified` / `No usable` / `Not pinned`；内核未运行时显示 `—`）。
   - `SWITCH`：打开底部弹层，列出当前节点域名的候选出口（`IP · 延迟 · 短状态`，已固定打 `✓`）。有上次扫描缓存则直接显示；否则自动扫描并显示 `Scanning x/y…`（可 `Cancel`；`RESCAN` 重扫）。点一行可用候选立即固定并关闭弹层；底部 `Auto` 开关切换自动模式。弹层里只有可用（校验通过且出口一致）的候选可以点。
   - `Off` 模式时卡片只剩 `Exit IP is off` 与 `TURN ON`。
5. **Exit IP 页**（`Settings` → `Exit IP` 或首页 `Details`）：
   - `Mode`：`Manual` / `Auto` / `Off`；
   - `Node`：`All` 或某个节点（默认主策略组当前节点）。`SCAN`：选节点则单节点扫描（目标用全局 `Target`）；选 `All` 则扫描所有启用的域名并自动固定最低延迟；
   - `Target`：当前全局探测目标（`E-Hentai` / `hanime1.me` / `Generic` / 已存预设；当前是自定义目标时也会列出该项）；`TARGETS & PRESETS` 进入目标与预设子页；
   - 结果表：`IP`、出口校验（`✓` / `✗ 实际IP`）、短状态 · 延迟、`PIN`（已固定显示 `PINNED`）；
   - `Pinned` 列表：固定 IP、域名简称、状态（`OK` / `Not active` / `Unverified` / `No usable` / `Not enabled`）、来源 · 延迟 · 时间、`UNPIN`；`CLEAR ALL` 清空；
   - 自动区：`Auto` 开关（= 自动/手动模式）、巡检间隔（分钟）+ `SAVE`、`PATROL NOW`（仅 Auto）、`SCAN ALL & AUTO-PIN` 及运行状态；
   - `Enabled domains n/total`：可折叠，展开后复选参与自动扫描/固定/巡检的域名（`SELECT ALL` / `CLEAR`）。手动 `PIN` 会自动启用该域名。
6. **目标与预设子页**：
   - `Quick preset`：输入 URL → `FETCH` 抓取一次响应并识别，结果填进下方表单；
   - `Preset`：`New` 或已存预设（载入表单；已存预设可 `DELETE`）；
   - 表单：`Name`、`URL`、`OK / Limited / Blocked keywords`、`Status codes`、`Follow redirects`、`Cloudflare check`；`SAVE` 保存；
   - 返回 Exit IP 页后 `Target` 下拉即可选到新预设。
7. **自动模式**：在 Exit IP 页把 `Mode` 设为 `Auto`（或用 `Auto` 开关），选好启用的域名与间隔；届时按间隔巡检。`PATROL NOW` 可立即巡检一轮。
8. **应用内更新**：`Settings` → `Check for updates`（或启动后自动检查）；更新页显示当前/最新版本与更新说明，`DOWNLOAD & INSTALL` → 系统确认 → 升级完成。首次需在系统页允许「安装未知应用」。

注意：扫描、固定/取消固定、切换模式或启用域名都会重载内核配置，现有连接会短暂中断。扫描/巡检期间不要更新订阅或修改覆写（会排队等待），也不要同时固定/取消固定（会被拒绝并提示）。

### 构建

要求：

- JDK **21**（构建脚本使用 `JavaVersion.VERSION_21`）；
- Go 1.26（`core` 的 Gradle 插件调用 PATH 里的 `go` 交叉编译 Android 版 mihomo 内核；官方 go1.26.12 可用）；
- Android SDK：`platforms;android-35`、`build-tools;35.0.0`、`ndk;29.0.14206865`、`cmake;3.22.1`；
- Git 子模块：`git submodule update --init --recursive`（`core/src/foss/golang/clash` → MetaCubeX/mihomo）。

```powershell
git submodule update --init --recursive

# local.properties（不提交，已在 .gitignore）
#   sdk.dir=C\:\\Users\\<you>\\AppData\\Local\\Android\\Sdk
#   build.abis=x86_64            # 可选：只构建指定 ABI（默认 arm64-v8a,armeabi-v7a,x86,x86_64）
#   mihomoexit.signing.keystore / .password / .alias / .key.password   # 可选：fork 签名

$env:JAVA_HOME    = "C:\path\to\jdk-21"
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
$env:Path = "$env:JAVA_HOME\bin;C:\path\to\go\bin;$env:Path"
$env:GOPROXY = "https://goproxy.cn,direct"; $env:GOSUMDB = "sum.golang.google.cn"; $env:GOTOOLCHAIN = "local"

# debug APK
.\gradlew.bat :app:assembleAlphaDebug

# release 变体（正式发布物；首次约 16–21 分钟，TMP/TEMP/GOCACHE 需留足空间）
.\gradlew.bat --no-daemon :app:assembleAlphaRelease -PbuildNumber=<n> -x downloadGeoFiles
```

- `app:downloadGeoFiles` 默认从 GitHub 下载 `geoip.metadb` / `geosite.dat` / `ASN.mmdb` / `BundleMRS.7z` 到 `app/src/main/assets/`（已 gitignore）；本机可先把现有 geo 文件复制进去，再用 `-x downloadGeoFiles` 跳过。
- 产物：debug `app/build/outputs/apk/alpha/debug/mihomoexit-<versionName>-alpha-<abi>-debug.apk`；release `app/build/outputs/apk/alpha/release/mihomoexit-<versionName>-alpha-universal-release.apk`。
- 版本：`versionCode = 211039 + buildNumber`，`versionName = 2.11.39-build.<buildNumber>`（`buildNumber` 取 `-PbuildNumber` → `local.properties` 的 `build.number` → `0`）；alpha flavor 追加 `.Alpha`，debug 变体再加 `.debug`。正式发布物形如 `2.11.39-build.24.Alpha`。
- 没有配置 fork 签名时，debug 变体用默认 debug 签名、release 变体用上游 `release`/`debug` 签名。

### 测试

```powershell
.\gradlew.bat :service:testAlphaDebugUnitTest :app:testAlphaDebugUnitTest
```

共 109 个 JVM 单测：`service` 99 个（出口池发现与探测、响应分类、固定与 hosts 合并、目标与 Cloudflare 检测、预设、自动扫描/巡检决策、首页与候选视图等纯函数），`app` 10 个（更新 manifest 解析、版本比较、下载校验与更新状态机）。各测试类覆盖点见 docs。

### CI 与 Release

- 工作流 `.github/workflows/android-build.yml`：push 到 `feat/exit-ip-picker` / `main` 或 `workflow_dispatch` 触发；PR 只跑单测 + 构建，不发布。
- 每次 push：单测 → `:app:assembleAlphaRelease -PbuildNumber=${github.run_number}`（4 ABI、R8 + resource shrinking、非 debuggable、fork 签名 v1+v2+v3）→ `apksigner` 校验签名与证书、`aapt2` 校验无 `application-debuggable` → 发布 GitHub Release（tag `android-v2.11.39-build.<run_number>`，3 个资产：`mihomoexit-android-<versionName>.apk`、`.apk.sha256`、`latest-android.json`），并断言 `releases/latest` 指向本次 tag。
- 签名：fork 签名 v1 + v2 + v3，证书 SHA-256 `36c772b820039607f174318197d06211842baeb0383260cbafc7da3ebe3c58cb`；keystore 与密码不入库，GitHub Actions 用 Secrets `ANDROID_KEYSTORE_BASE64` / `ANDROID_KEYSTORE_PASSWORD` / `ANDROID_KEY_ALIAS` / `ANDROID_KEY_PASSWORD`，在 runner 临时目录解码并在 job 末尾删除。
- `latest-android.json`：`versionCode` / `versionName` / `apk` / `apkUrl` / `size` / `sha256` / `minSdk` / `changelog` / `commit` / `runUrl` / `publishedAt` / `variant: release` / `debuggable: false` / `signature: v1=true v2=true v3=true cert_sha256=…`。应用内更新默认读取 `https://github.com/fdvecbtwdh/MihomoExitAndroid/releases/latest/download/latest-android.json`（可用 `-PupdateManifestUrl` 或 `local.properties` 的 `update.manifest.url` 覆盖）。

### 已知限制

- 扫描、固定、切换模式/启用域名都会短暂重载内核（内核是进程内 `.so`，没有独立临时内核），现有连接会短暂中断。
- 固定按节点域名生效：同一域名的所有节点共享固定；当前选中的节点域名不是固定域名时，该项显示未校验。
- 只列举 profile 里 inline 的 `proxies` 节点；通过 `proxy-providers` 引入的节点不在节点列表中（`hosts` 固定仍会生效）。
- 大 profile 的 URL 导入：本机实测 ≥ ~48 KB 的订阅通过 URL 导入会在内核读响应体时失败（`unexpected EOF`，4–40 KB 成功），根因未定；可用裁剪到 <40 KB 的 profile 或 `File` 方式（`File` 方式未在设备验证）。
- 定时巡检只在应用进程存活时运行（VPN/代理服务运行时由前台服务保活）；进程被杀后不再巡检，下次打开应用或启动 VPN 时从 `exit-ip-pins.json` 恢复并排下一轮（不补跑，也没有 WorkManager）。
- 自动扫描与巡检使用全局 `Target`（默认 `Generic`）。
- 32 位 ABI 与 arm64 未在真机/模拟器上运行验证（CI 会编译 4 个 ABI，本机 E2E 只在 x86_64 模拟器上做过）。
- 应用内更新必须由用户在系统确认框点「更新」（Android 不允许静默安装）；Android 8+ 首次还需在系统设置页允许「来自此来源的应用」；换签名需卸载重装并清数据。
- 更多边界（弹层候选来源、冲突与并发、未验证项等）见 `docs/exit-ip-picker-android.md`「已知限制」。

### 许可证

与上游 Clash Meta for Android、mihomo 内核相同，以 **GPL-3.0** 发布；保留原 `LICENSE`、`NOTICE` 与全部版权声明。本仓库在原项目基础上做出修改（见上文「本分支改动」与 `docs/exit-ip-picker-android.md`）。
