# SkipAd Revive

一款**纯离线、零网络权限、免占用系统无障碍槽位**的 Android 开屏广告与弹窗实时跳过工具（Root 版）。

灵感源自经典的离线跳过工具思路，针对 Android 14–16 新系统与 Root 环境重新设计：**默认零规则开箱即用**，在开屏瞬间实时读取控件树并结合四角落离线视觉兜底完成跳过。

---

## 核心特性

- **零网络权限（100% 离线）**：`AndroidManifest.xml` 显式移除 `INTERNET` 与 `ACCESS_NETWORK_STATE`，所有匹配逻辑与中文 OCR 模型均在本地完成。
- **不占系统无障碍服务槽位**：通过 Root `app_process` 直连 Android 底层 `UiAutomation`，系统“已开启的无障碍服务”列表保持空白，避免部分 ROM 开启无障碍后的音量条滞留、触控掉帧与后台查杀，也完全不向目标 App 进程注入代码。
- **四角落全覆盖实时引擎**：
  1. **控件树逆序剪枝匹配（主力，几十毫秒）**：进入非白名单应用后开启 5.5 秒开屏时间窗，倒序遍历 UI 树（优先顶层广告浮层），结合长度剪枝、严格跳过词正则与防诱导黑名单，找到即点击；节点点击失败时自动切换底层 `InputManager.injectInputEvent` 真实触摸注入。
  2. **四角落 View ID / 倒计时启发式**：覆盖左上、右上、左下、右下四个角——顶部 `2%–25%`、底部 `66%–98.5%`（同时涵盖贴底跳过键与“底白条 Logo 上方彩色广告区底角跳过键”）。
  3. **居中活动弹窗与青少年弹窗关闭**：识别开屏期中下部居中卡片的 `×` 关闭按钮，以及基于“锚点 + 动作”联合条件的青少年模式弹窗。
  4. **四角落离线中文 OCR 视觉兜底**：应对自绘 Canvas / 无节点开屏，在控件树未命中时无弹窗截屏，裁剪四个角拼成 2×2 紧凑小图，单次调用本地离线 ML Kit 中文 OCR 并将命中框映射回全屏坐标注入点击。
  5. **可选规则兜底**：支持三元组 `(包名, 定位锚点, 关闭动作/返回键)` JSON 导入导出，应对顽固弹窗。
- **单 APK 双态交付**：控制面板与守护进程打包在同一个 APK 内，内置 KernelSU / SukiSU Ultra `/data/adb/service.d` 开机自启开关。

---

## 架构概览

```text
app/src/main/java/com/skipad/revive/
├── daemon/
│   ├── SkipAdDaemon.kt                # app_process Root 守护进程主循环与窗口状态机
│   ├── UiAutomationBridge.kt          # Android 13–16 UiAutomation 反射桥与底层触摸注入
│   ├── SkipMatcher.kt                 # 逆序剪枝控件树匹配器（关键词/四角落ID/弹窗/规则）
│   ├── FourCornerGeometry.kt          # 屏幕四角落 ROI 几何划分
│   └── FourCornerVisualRecognizer.kt  # 四角落 2x2 拼接 + 离线 ML Kit 中文 OCR
├── root/
│   └── RootDaemonController.kt        # 控制端 su 进程管理、热更新配置与 service.d 开关
├── shared/
│   └── SkipConfig.kt                  # 守护进程与 UI 共用的配置与事件模型
└── ui/
    ├── MainActivity.kt                # 状态面板、策略热开关、自启开关与实时日志
    ├── AppsActivity.kt                # 应用白名单与单应用强制手势设置
    └── RulesActivity.kt               # 可选兜底规则管理与剪贴板 JSON 导入导出
```

---

## 构建与部署

### 环境要求
- JDK 17
- Android SDK（`platforms/android-35`、`build-tools/35.0.0`）
- 已 Root 的 Android 设备（arm64-v8a，推荐 Android 10–16，KernelSU / SukiSU Ultra / Magisk）并连接 ADB

### 一键编译、安装并启动守护进程（Windows PowerShell）

```powershell
# 编译 debug APK、安装到手机并立即拉起 Root 守护进程
pwsh -File scripts/deploy.ps1 -StartDaemon
```

### 安装开机自启（KernelSU / SukiSU `service.d`）

```powershell
# 推送 /data/adb/service.d/skipad_revive.sh 并执行一次模拟开机拉起验证
pwsh -File scripts/install-autostart.ps1 -TestRun
```

也可以直接在手机端 **SkipAd Revive** 主界面打开「重启手机后自动拉起守护进程」开关（需先在 Root 管理器中放行本应用超级用户权限）。

### 一键停止与回滚清理

```powershell
# 移除开机自启脚本、停止守护进程并清理 /data/local/tmp/skipad
pwsh -File scripts/rollback.ps1

# 如需同时卸载应用
pwsh -File scripts/rollback.ps1 -UninstallApp
```

---

## 运行目录说明（设备端）

守护进程仅读写 `/data/local/tmp/skipad/`（可选自启脚本位于 `/data/adb/service.d/skipad_revive.sh`），不修改任何系统分区：
- `config.json`：实时热加载配置文件
- `daemon.pid` / `stats.json`：进程 PID 与跳过统计
- `daemon.log` / `events.jsonl` / `boot.log`：运行日志、命中事件流与开机自启日志
