# skipad-revive 进度交接

每次收工更新这份文件，下一个接手的 agent（或你自己）先读它。

## 当前进度
- 2026-11-30 已完成原版 `Li_tiaotiao.2.2.apk` 静态架构拆解（确认其使用腾讯乐固加固、Kotlin+Coroutines+MMKV、零网络权限、逆序剪枝控件树与三元组弹窗规则）。
- 2026-11-30 已从零完成 **SkipAd Revive v1.0.0-alpha**（`com.skipad.revive`），采用**单 APK 双态架构**：
  1. **Root `UiAutomation` 守护进程**（`com.skipad.revive.daemon.SkipAdDaemon`）：通过 `app_process` 以 root 身份直连底层 `UiAutomation`，零系统无障碍槽位占用、零目标进程注入（兼容 KernelSU / SukiSU 等 Root 环境）。
  2. **三层零规则实时跳过引擎**：
     - 控件树逆序剪枝 + 严格开屏关键词正则（带冒号/句号/诱导词防误触 + 窗口归属包名强校验）；
     - 四角落（左上/右上/左下/右下，顶带 `2%–25%`、底带 `66%–98.5%` 覆盖贴底及底白条上方广告底角）View ID / 倒计时启发式 + 开屏中下部居中弹窗 `×` 关闭识别 + 青少年模式联合条件弹窗关闭；
     - **四角落拼接局部截屏 + 离线 ML Kit 中英文 OCR 兜底**（100% 离线，APK 清单显式移除 `INTERNET` / `ACCESS_NETWORK_STATE` 权限）。
  3. **纯离线 Material 3 控制面板**：一键启停守护进程、实时热更新策略开关、应用白名单/强制手势管理、可选兜底规则 JSON 导入导出、实时日志查看。
- 2026-11-30 已在小米 15（Android 16 / API 36，1200x2670）真机编译、安装、运行并验证：
  - `aapt2` 验证零网络权限；
  - `UiAutomation` 39ms 连接成功，无障碍服务列表保持空白；
  - 离线四角落 ML Kit OCR 初始化成功（`ocrReady: true`，80ms）；
  - 真机冷启动实测：铁路 12306（56ms，`右上:tv_skip`）、知乎（130ms，`text:跳过5`）零规则秒跳，回归验证退场窗口零误触。
- 2026-11-30 已添加 **SukiSU Ultra 开机自启（`/data/adb/service.d/skipad_revive.sh`）** 与控制面板内“重启手机后自动拉起守护进程”开关：
  - 后台子 shell 非阻塞运行，等待 `sys.boot_completed=1` 后动态通过 `pm path` 解析最新 APK 与 `lib/arm64` 路径，最多重试 3 次拉起并记录 `/data/local/tmp/skipad/boot.log`；
  - 已在小米 15 上完成语法检查（`SYNTAX_OK`）与模拟开机拉起实测（PID `15502`，`ocrReady: true`）；
  - 一键安装脚本 `scripts/install-autostart.ps1` 与一键回滚脚本 `scripts/rollback.ps1`（同步删除 `/data/adb/service.d/skipad_revive.sh` 并停机清理）已更新。
- 2026-12-01 发布 **v1.0.1-alpha** 修复日常浏览误触问题（基于 24 小时 41 条真机日志实证分析：28 次误触 100% 来自 `tree_corner_countdown` 裸数字 + `count`/`ad` 宽泛词根，并由系统浮层假切换与未提前收窗放大）：
  - `SkipMatcher.kt`：倒计时启发式改为强制带秒单位 `^[1-9]\s*[sS秒]$`，移除 `count`/`ad` 宽泛子串，仅保留 `splash`/`skip`/`countdown`；单会话开屏跳过与居中弹窗关闭各限一次；命中结果携带 `viewId`。
  - `UiAutomationBridge.kt` & `SkipAdDaemon.kt`：接入 `TYPE_VIEW_SCROLLED` 实现“用户滑动即收窗”，完成开屏跳过后自动缩短剩余窗口；内置瞬态系统浮层忽略表（音量条/负一屏/搜索/权限/输入法等不改写 `currentPackage`）+ 非桌面 10 秒内短时回切冷却。
  - 小米 15 真机正反双测通过：B 站国际版（含音量浮层 + 列表上滑）0 误触且滑动即收窗；知乎冷启动正常跳过 `跳过5`（`id=btn_skip`）。
- 2026-12-15 发布 **v1.0.2-alpha** 根治重启锁屏期崩溃导致的掉线与后台耗电隐患（零常驻脚本架构）：
  - **根因（系统 `/data/system/dropbox` 堆栈证实）**：重启后未输入锁屏密码前（FBE CE 区未解密），ML Kit 内部线程读写 `SharedPreferences` 抛 `IllegalStateException` 触发 `KillApplicationHandler` 在启动 16ms 后杀死 `app_process`，若超过 25s 才解锁（或清晨自动重启）则 3 次重试耗尽永久退出。
  - **根治与续航优化**：
    1. `FourCornerVisualRecognizer.kt`：ML Kit 上下文切换至 `createDeviceProtectedStorageContext()`（DE 区 `/data/user_de/0/`，锁屏前即可读写）并附加 `InMemorySharedPreferences` 兜底；`SkipAdDaemon.kt` 增加全局 `UncaughtExceptionHandler` 隔离辅助线程异常，锁定 `oom_score_adj=-900`。
    2. **纯事件驱动（0 后台定时器）**：移除 `SkipAdDaemon` 原每秒 1 次的 `scheduleAtFixedRate` 轮询（每天减少 86,400 次唤醒），配置热更新改为收到窗口事件时按需懒检查，息屏期 0 唤醒；补充 `com.lbe.security.miui`、`com.miui.contentextension`、`com.miui.voiceassist`、`com.android.intentresolver` 到瞬态忽略表。
    3. **零常驻双触发自启**：`service.d/skipad_revive.sh` 保持一次性拉起后立即 `exit 0`（零常驻 shell）；新增清单接收器 `BootAndUpgradeReceiver`（仅响应 `BOOT_COMPLETED` 首次解锁单次兜底与 `MY_PACKAGE_REPLACED` APK 覆盖升级自动平滑重启，执行完即销毁）。
  - 小米 15 真机验证通过：`com.google.mlkit.internal.xml` 已落盘至 `/data/user_de/0/`，`service.d` 一次拉起后零残留脚本，`SkipAdDaemon` 正常运行（`ocrReady: true`）。
- 2026-12-23 发布 **v1.0.3-alpha** 针对酷安（`com.coolapk.market`）等“顶部诱导陷阱 + 背景叠字圆形跳过 + 慢加载 + 底层列表假滚动”开屏专项加固：
  - `FourCornerVisualRecognizer.kt`：四角落裁剪缩放从 `0.6x` 提升至 `0.85x` 保证低对比度白底灰字清晰度；新增 `line.elements` 词级精细匹配与粘连拆词兜底，避免背景大字粘行导致漏判。
  - `SkipAdDaemon.kt`：收紧 `TYPE_VIEW_SCROLLED` 提前收窗条件（需实际滚离顶部或明显位移且停留 ≥ 800ms，屏蔽酷安底层 `RecyclerView` 初始化假滚动）；新增第 3 轮延迟视觉兜底（`+1800ms`）覆盖慢加载开屏；新增 `--test-image` 离线单图真机 OCR 回归测试入口。
  - 小米 15 真机验证通过：使用酷安实拍开屏原图跑 `--test-image`，**54ms** 精准命中白圈 `跳过` 中心（`norm=(0.904, 0.154)`），完全忽略顶部 `立即进入 >>` 陷阱；同时核实 `v1.0.2-alpha` 开机自启当日 4/4 全部一次拉起成功。
- 2026-12-27 发布 **v1.0.4-alpha** 修复双屏设备事件风暴、OCR 高内存常驻（227 MB PSS）与日志轮转问题（小米 17 Pro `pandora`, HyperOS 4 / Android 17 实测验证）：
  - **主屏过滤与内置跳过名单**：`UiAutomationBridge.kt` 新增 `isEventFromDefaultDisplay(event)`（优先 `event.displayId == 0`，缺失时按 `windowId` 查 `windowsOnAllDisplays` 缓存）并在 `getActiveWindowRoots()` 强制限定 `displayId == 0`；`SkipAdDaemon.kt` 将 `com.xiaomi.subscreencenter`（及 `com.xiaomi.subscreen*` 前缀）、`android`、`com.miui.securitycenter`、`com.resukisu.resukisu` 等纳入瞬态浮层隔离表；`SkipConfig.kt` 新增内置默认跳过名单 `BUILTIN_IGNORE_PACKAGES`（由 `useBuiltinIgnoreList` 控制，含背屏/系统 UI/桌面/安全中心/商店/无开屏工具，对已有旧配置自动生效）以及可选白名单模式（`targetOnlyMode` + `targetPackages`）。
  - **OCR 按需懒加载 + 空闲释放 + 默认关闭**：`SkipConfig.kt` 新增 `enableOcr`（默认 `false`，旧配置缺失时自动补全为 `false`）与 `ocrIdleReleaseMs`（默认 30s）；移除启动阶段预加载 `ActivityThread`/ML Kit 与启动截屏（改用 `DisplayManagerGlobal` 读取主屏分辨率）；仅在 `enableOcr=true` 且控件树未命中开屏时于主线程按需准备上下文并加载 `TextRecognizer`，空闲超时或热关闭配置后自动 `close()` 释放。
  - **日志 256 KB 轮转与系统调用权限**：`SkipAdDaemon.kt` 的 `log()` 加锁并在达到 256 KB 时轮转为单份 `daemon.log.old`，同时用 `android.system.Os.chmod` 替代原先每行日志 fork 一次 `chmod` 子进程的开销。
  - **小米 17 Pro (`pandora`) 真机实测对比**：升级前 PID `10147` TOTAL PSS `227.3 MB`（Native Heap `94.6 MB`、GPU/EGL `26.7 MB`、54 线程、118 FD）→ 升级后 PID `26883` Native Heap 降至 `4.98 MB`（-94.7%）、GPU/EGL `0 KB`（`kgsl-3d0` / `mlkit` 均未加载）、线程 `17`、FD `79`、应用私有脏页仅 ~13 MB（刚启动含 ART boot image 与 `.apk`/`.so` 干净页 TOTAL PSS `74.8 MB`，稳态回收后 ~25–35 MB）；256 KB 轮转与零网络权限（`aapt2`）均实测通过。

## 下一步
- 日常使用中收集遇到的漏跳或新型弹窗（如摇一摇/特殊布局），按需微调正则、中下部弹窗关闭逻辑或补充极简规则。
- 手机实际重启一次后，可在 `/data/local/tmp/skipad/boot.log` 或控制面板确认冷启动自启效果。
- 可在控制面板加入“节点抓取与四角落截图预览”页面，方便遇到顽固 App 时一键查看控件 ID/坐标。

## 约束与坑
- **纯离线约束**：`AndroidManifest.xml` 中必须保留 `INTERNET` / `ACCESS_NETWORK_STATE` 的 `tools:node="remove"`，防止 ML Kit 传递引入网络权限。
- **Android 16 `app_process` 中初始化 ML Kit 的三个关键条件**：
  1. `app/build.gradle.kts` 必须开启 `packaging.jniLibs.useLegacyPackaging = true`，让 `libmlkit_google_ocr_pipeline.so` 解压到 `<apkDir>/lib/arm64`；
  2. `app_process` 启动命令必须传 `-Djava.library.path=<apkDir>/lib/arm64`；
  3. `ActivityThread.systemMain()` 必须在主线程（Main Looper）调用，`createPackageContext` 必须切到 `createDeviceProtectedStorageContext()`（防止重启未输锁屏密码前 FBE CE 区未解密崩溃）并包装 `ContextWrapper` 覆写 `getApplicationContext() = this`。
- **窗口过渡期防误触**：`getActiveWindowRoots(targetPackage = pkg)` 必须按包名过滤窗口，避免应用切换动画期间扫到退场白名单窗口。
- **一键部署脚本**：
  - 部署与启动：`pwsh -File scripts/deploy.ps1 -StartDaemon`

## 最近修改
| 日期 | agent | 做了什么 |
|---|---|---|
| 2026-11-30 | antigravity | 创建项目 |
| 2026-11-30 | antigravity | 搭建 SkipAd Revive 工程，实现 Root UiAutomation 实时跳过引擎、四角落离线 OCR 兜底、控制面板 UI 并在小米 15 Android 16 真机实测通过 |
| 2026-11-30 | antigravity | 添加 SukiSU `/data/adb/service.d/skipad_revive.sh` 开机自启脚本、控制面板自启开关与一键回滚脚本，并在小米 15 模拟开机实测通过 |
| 2026-11-30 | antigravity | 补充 README.md、清理本机路径并推送至 GitHub 公开仓库 `th-1056/skipad-revive` |
| 2026-12-01 | antigravity | v1.0.1-alpha：修复应用内正常浏览误触（收紧倒计时正则与词根、滑动/跳过即收窗、隔离瞬态系统浮层与短时回切冷却），小米 15 正反双测通过 |
| 2026-12-03 | antigravity | 清理 `scripts/rollback.ps1`（移入回收站并同步移除文档引用），双推 GitHub 与 Forgejo |
| 2026-12-15 | antigravity | v1.0.2-alpha：切换 ML Kit 至 DE 存储根治重启锁屏期 FBE 崩溃、移除内部 1s 轮询定时器改为纯事件驱动、新增零常驻 `BootAndUpgradeReceiver`，小米 15 无线实测通过 |
| 2026-12-23 | antigravity | v1.0.3-alpha：升级四角落 0.85x 词级 OCR 抠词、3 轮视觉兜底与防假滚动收窗，酷安实拍原图真机实测 54ms 精准命中白圈“跳过” |
| 2026-12-27 | antigravity | v1.0.4-alpha：过滤双屏副屏事件（displayId=0）与背屏/系统/商店包、OCR 改为默认关闭+按需懒加载+空闲释放、日志 256KB `.old` 轮转与 `Os.chmod` 优化，小米 17 Pro 实测 Native Heap 由 94.6MB 降至 4.98MB、GPU 显存归零 |
