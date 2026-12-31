# KDE Connect++ — 状态

自用构建，基于官方 KDE Connect Android **1.37.3**。包名保持 `org.kde.kdeconnect_tp`，
与官方版不能共存。GitHub 仓库：`Night5449791/KDE_Connect_Plus_Plus`（代码已推送）。

`plus/` 与 `.plus-patches/` 目录已删除，相关实现按官方代码结构并入 `src/`。

## 已实现

| 功能 | 位置 |
|---|---|
| Shizuku UserService 剪贴板读写 | `src/main/java/org/kde/kdeconnect/plus/ShizukuClipboardService.kt` |
| 以 `com.android.shell` 包名直连 `IClipboard` binder | `src/main/java/org/kde/kdeconnect/plus/ShellClipboardAccess.kt` |
| AIDL 接口 | `src/main/aidl/org/kde/kdeconnect/plus/IClipboardService.aidl` |
| `cmd clipboard` 命令封装（root 模式） | `src/main/java/org/kde/kdeconnect/plus/ShellClipboardCommands.kt` |
| 应用侧桥接 + 自动重启 | `src/main/java/org/kde/kdeconnect/plus/ShizukuClipboardBridge.kt` |
| 独立 shell 看门狗（被杀后自动复活） | `src/main/java/org/kde/kdeconnect/plus/ShellWatchdog.kt` |
| 权限请求 Activity | `src/main/java/org/kde/kdeconnect/plus/ShizukuPermissionActivity.kt` |
| 接入官方 ClipboardListener | `src/main/java/org/kde/kdeconnect/plugins/clipboard/ClipboardListener.kt` |
| 接入官方 ClipboardPlugin | `src/main/java/org/kde/kdeconnect/plugins/clipboard/ClipboardPlugin.kt` |
| Shizuku 设置区块 | `src/main/java/org/kde/kdeconnect/plugins/clipboard/ClipboardSettingsFragment.kt` |
| Manifest provider | `src/main/AndroidManifest.xml` |
| 依赖 | `gradle/libs.versions.toml`、`build.gradle.kts`（Shizuku 13.1.5） |
| Shizuku shell 文件代理（SFTP 访问方式） | `src/main/aidl/org/kde/kdeconnect/plus/IShellFileService.aidl`、`src/main/java/org/kde/kdeconnect/plus/ShizukuFile{Service,Bridge}.kt`、`src/main/java/org/kde/kdeconnect/plugins/sftp/shizuku/`、SFTP 设置页新增访问方式选择 |

### 设计要点

- **shell 模式（adb/无线调试）**：UserService uid 2000，`ShellClipboardAccess` 反射 `ServiceManager`
  拿到 `IClipboard` binder，显式传 callingPackage `com.android.shell`（AOSP 对 uid 2000 的 special-case，
  `mAppOps.checkPackage` + `addActiveOwnerLocked` 全过且免窗口焦点）。不能用 `ClipboardManager`：
  它传的是 `mContext.getOpPackageName()`（仍是应用包），`createPackageContext` 改不了它。
  签名按参数类型分派：AOSP 12/13 为 `getPrimaryClip(String,int)`，14/15 加 `attributionTag`/`deviceId`；
  vivo V2445A 实测扩展为 `getPrimaryClip(String,String,String,String,int,int,boolean)` 与
  `setPrimaryClip(ClipData,String,String,int,int,boolean)`，末尾 boolean 必须填 `false`（填 null 会
  抛 `IllegalArgumentException` 导致回退到公开 API 而失败）。厂商可能继续魔改，故按类型填值而非按位置硬编码。
- **root/Sui 模式**：uid 0 绝不直接碰剪贴板（Android 12+ 会清空），改走 `cmd clipboard`；但当前 V2445A / Android 15 返回 `No shell command implementation.`，该设备上的 root/Sui 剪贴板后端不可用，替代方案待实现。
- **自动重启（被杀后自动复活）**：`ShellWatchdog` 在 UserService 首次启动时用 shell(uid 2000)
  权限拉起一个**独立的 `nohup sh` 看门狗进程**（pid 写 `/data/local/tmp/kc_watchdog.pid`），
  每 20 秒用 `dumpsys activity services` 检测 `BackgroundService`，不在则
  `cmd package unstop` + appops/standby 白名单 + `am start-foreground-service` 拉起。
  关键：看门狗必须是独立进程——曾尝试把定时检测放进 Shizuku UserService，但 App 被 force-stop/
  冻结时 Shizuku 会取消 UserService 的 binder 工作，导致定时检测恰好在最需要时停止（死锁）。
  独立 `nohup` 进程经真机验证在 force-stop 期间持续运行。`BackgroundService` 已设 `exported=true`
  且无条件调用 `startForeground()`（关闭持久通知时用最小通知），否则 shell 拉起后 5 秒被杀。
  `Shizuku.OnBinderReceivedListener` 在 Shizuku 重启后重新 bind 并触发一次立即 relaunch。
- **防回声**：`setText` 先更新 `currentContent`；插件层再用 `lastAppliedFromRemote` 兜底。
- **轮询间隔**：直接读取 700ms，shell 模式 1500ms（每次都要起进程）。

## 省电/性能重写（2026-11-21）

- **剪贴板**：从 700/1500ms 常驻轮询改为 AOSP `IOnPrimaryClipChangedListener` 事件驱动（shell 反射注册），ROM 不支持时指数退避轮询（700ms→2s→5s→10s），无 watcher/熄屏暂停；root `cmd clipboard` 错误即自锁停轮询；反射调用参数模板缓存；防回声改 8 条/30s hash 队列。
- **看门狗**：`dumpsys activity services`（4320 次/天）改为轻量 `pidof`，间隔 20s→60s，`dumpsys` 降为 120s 一次兜底，复活命令合并为单次 exec。
- **SFTP**：新增 `listDirectoryEntries` 批量 AIDL，目录浏览从 O(N) 次 Binder 降为 1 次；2s LRU 元数据缓存；桥接 5s 熔断避免 binder 死亡时 3s 等待风暴；UserService 版本 1→2。
- **SFTP 服务器**：3 分钟无 session 自动 stop（`addSessionListener` 跟踪活跃数），`startBrowsing=false` 主动 stop。
- **mDNS**：发现首个目标即释放 MulticastLock，超时 30s→15s，网段变化/未连接设备才重开 discover，刷新去抖 5s；单测同步更新。
- CI 编译/单测通过（run 44775558669）；**均为静态改动，未真机验证功耗**。需注意：事件驱动注册在 vivo OriginOS 上可能失败并回退轮询；看门狗 pidof 依赖 comm 截断兼容；UserService 改版本后旧 daemon 进程需重启才会加载新 dex。

## Shizuku 修复（2026-11-29，仅 CI 静态验证）

针对「剪贴板异步不工作 + 被杀后不自动启动」：

- **自动启动回归根因**：`ShellWatchdog` 用 `pidof` 判活，但 Linux `comm` 截断到 15 字节，
  `:clipboard` / `:files` 两个 daemon UserService 与主进程共享 `org.kde.kdeconn`。
  force-stop 后主进程已死但 daemon 还在，`pidof` 命中导致 `revive` 与 `dumpsys` 兜底一起被短路。
  现改为 `pidof` 只做候选筛选，再逐个读 `/proc/<pid>/cmdline` 精确匹配主进程包名；
  `dumpsys` 兜底只在确认主进程消失时执行，且不再降频（恢复 60s 复活延迟）。
  PID 文件存活检查增加 marker 校验防 PID 复用；`am start-foreground-service` 当时补了
  `--type connectedDevice`，后于 2026-12-31 真机确认 Android 15 的 `am` 不接受 `--type`，已移除
  （类型由 Manifest + `startForeground()` 提供）。
- **剪贴板异步**：
  - `IClipboardWatcher.onClipboardChanged` 改 `oneway`，避免被冻结的 app 阻塞 shell 看门线程；
    UserService `.version(2)` → `4` 让 daemon 重新加载 dex。
  - Service 端不再因一次回调异常就永久移除 watcher；只有 binder 真死才清理。
  - Bridge 修复 `bindInFlight` 无超时/失败回收的问题：增加 bind latch、失败 cooldown、
    `onBindingDied` / `onNullBinding` / binder death 重绑，并每 30s 幂等重注册 watcher。
  - `onServiceConnected` 先注册 watcher，重量级 relaunch 与首次剪贴板推送移到后台线程，
    避免主线程被 10s 级 shell 命令阻塞导致注册窗口丢失。
  - `ClipboardListener` 的 observers 改 `CopyOnWriteArraySet`，状态字段加 `@Volatile`。
  - `ShellClipboardAccess` 反射失败不再一次性锁死，5s 后重试。
  - 事件注册先置 `eventDriven` 再注册；轮询退避上限从 10s 降回 5s。
- 新增 `ShellWatchdogTest`（3 项）校验生成脚本仍做精确主进程匹配、完整组件名与 FGS 类型。
- 验证：待 GitHub Actions 运行 `./gradlew testDebugUnitTest assembleDebug`（含 3 项新测试），
  **未做真机验证**；上述根因基于静态分析，vivo OriginOS 上 `/proc/<pid>/cmdline` 可读性、
  `oneway` 行为、UserService 被单独杀掉后的重绑频率仍需 logcat/真机确认。

## 真机修复与验证（2026-12-31，vivo V2445A / Android 15）

- **watcher 累积**：每 30s 重注册时 binder 侧每次生成新的代理对象，服务端 `LinkedHashSet` 无法按身份去重，
  旧版 15 分钟内 `count` 累积到 21 并重复回调。`ShizukuClipboardService.registerWatcher` 改为先清理旧
  watcher（并解绑其 death recipient）再登记新代理；UserService `.version(4)` → `5` 使 daemon 重新加载 dex。
- **自动复活失败**：Android 15 的 `am start-foreground-service` 不接受 `--type connectedDevice`
  （`IllegalArgumentException: Unknown option: --type`），此前错误被 `>/dev/null 2>&1` 掩盖；移除 `--type`，
  类型由 Manifest 的 `android:foregroundServiceType="connectedDevice"` 与 `startForeground(..., FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)` 提供。
- **watchdog 脚本修复**：`\0`/`\n` 的 `tr` 参数改用双引号（整段脚本被单引号包裹，单引号会截断命令）；
  marker 版本化为 `kc-watchdog-loop-v2`，启动前清理 PID 文件中仍存活且带旧 marker 的旧看门狗进程；
  `relaunchCommand` 返回 `rc=$?` 便于诊断。
- **CI**：commit `e7ed1ce2`，run [52963454314](https://github.com/Night5449791/KDE_Connect_Plus_Plus/actions/runs/52963454314)
  成功（`testDebugUnitTest` + `assembleDebug` + 上传 APK）；前一 commit `91c8d154`，run
  [52959896667](https://github.com/Night5449791/KDE_Connect_Plus_Plus/actions/runs/52959896667) 成功。
  CI 产物带统一 NebelNight 签名（CN=NebelNight，SHA-256 `C0:B5:18:64:90:5B:7F:EF:7D:52:EA:04:8C:99:58:76:D3:83:7C:1C:AF:46:04:CD:A0:4B:78:32:CE:DA:CA:74`）；
  真机测试用仓库上游 `debug.keystore` 重签后经 `kdeconnect-cli --share` + InstallerX Revived 覆盖安装，数据保留。
- **真机验证（20:29–20:31）**：
  - watcher 稳定性：30s 周期重注册后日志保持 `clipboard watcher registered (count=1)`，不再累积。
  - 自动复活：`am force-stop`（20:30:17，旧主进程 PID 27094）后 watchdog PID 20524 存活，约 6s 内主进程
    以 PID 2578 复活（由 `com.android.shell` 拉起），`BackgroundService` `isForeground=true types=0x00000010`。
  - 剪贴板双向：桌面 `wl-copy` → 手机剪贴板（写方 `com.android.shell`）；`kdeconnect-cli --share-text` →
    桌面 `wl-paste`；Settings 搜索框复制（写方 `com.android.settings`）→ 桌面收到，`ClipSvc` 日志出现
    `direct backend detected clipboard change` 与 `clipboard change from system event`。
  - daemon 重启：杀 `:clipboard` PID 18447 后新 daemon 19392 自动创建并重连，watchdog 保持 PID 20524
    不重复启动（日志 `watchdog already running (pid file present)`）。
  - 旧看门狗清理：安装新版后新 daemon 启动日志 `stopped stale watchdog`，PID 文件更新为 20524。
- 已知限制：该设备上 KDE Connect 主进程日志不在 `logcat` 中可见（`ClipSvc` daemon 日志可见），主进程路径
  以 Shizuku daemon/系统日志、手机剪贴板内容和桌面剪贴板结果验证。

## 待办

- [x] 创建 GitHub 仓库并推送：`Night5449791/KDE_Connect_Plus_Plus`（`master` 已同步）
- [x] CI 构建验证：run [44253139251](https://github.com/Night5449791/KDE_Connect_Plus_Plus/actions/runs/44253139251) 成功，含剪贴板命令错误回归测试，Debug APK 构建和上传均通过
- [x] 端到端真机验证（vivo V2445A / Android 15）：`IClipboard` 直连路径读、写双向均成功。
  读方向日志 `IClipboard read ok (chars=79)`；写方向桌面 `--send-clipboard` 后手机剪贴板由 0 字符变为
  27 字符探针文本。注意：UserService 是 daemon，改代码后需杀掉 `:clipboard` 进程才会用新 dex 重启；
  `am force-stop` 可能破坏 Shizuku provider，需重启 Shizuku manager 恢复。
- [x] 在 V2445A / Android 15 上探测 `cmd clipboard get-primary-clip`：返回 stderr `No shell command implementation.`、stdout 为空且退出码为 0；后端现将该响应判为失败，并由 `ShellClipboardCommandsTest` 覆盖
- [x] 真机验证"被杀后自动复活"：独立 `nohup sh` 看门狗（pid 写 `/data/local/tmp/kc_watchdog.pid`）
  在 `am force-stop` 后持续存活，2 秒内即重新拉起 `BackgroundService`（app 主进程从 4887 变为 6483），
  30 秒后仍在运行。注意：Shizuku UserService 内做定时检测不可行——force-stop 时 Shizuku 取消
  UserService 的 binder 工作，检测恰好停止（死锁），故改用独立进程。依赖：UserService 需被
  首次创建（用户至少打开过一次 App 并授予 Shizuku 权限）；设备重启后 adb 版 Shizuku 需手动重新激活。
  （2026-12-31 修复 Android 15 `--type` 参数与 `tr` 引号问题后重新验证通过，见上节。）
- [ ] root/Sui 模式在该设备上无法使用 `cmd clipboard` shell 接口；需实现并验证替代后端
- [ ] Shizuku 文件代理需真机验证：在 SFTP 插件设置里切到「Shizuku (shell proxy)」，授权后桌面浏览手机文件；测试 `stat`/读写/目录列举/权限位转换，确认不需要「所有文件访问权限」。CI 编译已通过（run 44761202652），但未在设备上运行


## 参考

- 官方源码基线：KDE Connect 1.37.3（tag `baseline-1.37.3`）
- Shizuku API：https://github.com/RikkaApps/Shizuku-API

## 注意

- 仓库自带的 `debug.keystore` 是上游的，不能用于发布签名。
- 本目录不符合 `../AGENTS.md` 的 `<Target>_RE` 命名规范，是源码工作副本。
