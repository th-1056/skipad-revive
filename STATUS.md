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

## 下一步
- 日常使用中收集遇到的漏跳或新型弹窗（如摇一摇/特殊布局），按需微调正则、中下部弹窗关闭逻辑或补充极简规则。
- 手机实际重启一次后，可在 `/data/local/tmp/skipad/boot.log` 或控制面板确认冷启动自启效果。
- 可在控制面板加入“节点抓取与四角落截图预览”页面，方便遇到顽固 App 时一键查看控件 ID/坐标。

## 约束与坑
- **纯离线约束**：`AndroidManifest.xml` 中必须保留 `INTERNET` / `ACCESS_NETWORK_STATE` 的 `tools:node="remove"`，防止 ML Kit 传递引入网络权限。
- **Android 16 `app_process` 中初始化 ML Kit 的三个关键条件**：
  1. `app/build.gradle.kts` 必须开启 `packaging.jniLibs.useLegacyPackaging = true`，让 `libmlkit_google_ocr_pipeline.so` 解压到 `<apkDir>/lib/arm64`；
  2. `app_process` 启动命令必须传 `-Djava.library.path=<apkDir>/lib/arm64`；
  3. `ActivityThread.systemMain()` 必须在主线程（Main Looper）调用，且 `createPackageContext` 需包一层 `ContextWrapper` 覆写 `getApplicationContext() = this`。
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
