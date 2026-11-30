# skipad-revive

纯离线 Root `UiAutomation` 开屏跳过 Android 应用（SkipAd Revive）。

本文件是这个项目规则的权威来源，Codex 和 Antigravity 直接读取，Claude Code 通过 `CLAUDE.md` 导入。全局约定以本机已同步的 agent 规则为准，这里仅记录本项目规则。

## 项目约定
- **离线底线**：`app/src/main/AndroidManifest.xml` 必须保持移除 `INTERNET` 和 `ACCESS_NETWORK_STATE` 权限。
- **构建与部署**：`pwsh -File scripts/deploy.ps1 -StartDaemon`
- **安装开机自启**：`pwsh -File scripts/install-autostart.ps1 -TestRun`
- **一键回滚清理**：`pwsh -File scripts/rollback.ps1`（加 `-UninstallApp` 同时卸载应用）

## 交接
- 进度和下一步写在 `STATUS.md`，收工时更新。
