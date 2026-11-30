param(
    [switch]$UninstallApp
)

Write-Host "[Rollback] Removing SukiSU boot script /data/adb/service.d/skipad_revive.sh..." -ForegroundColor Yellow
Write-Host "[Rollback] Stopping SkipAdDaemon and cleaning /data/local/tmp/skipad..." -ForegroundColor Yellow
@'
rm -f /data/adb/service.d/skipad_revive.sh
pkill -f com.skipad.revive.daemon.SkipAdDaemon 2>/dev/null
rm -rf /data/local/tmp/skipad
ls -la /data/adb/service.d/skipad_revive.sh 2>&1 || true
'@ | adb shell su

if ($UninstallApp) {
    Write-Host "[Rollback] Uninstalling com.skipad.revive..." -ForegroundColor Yellow
    adb uninstall com.skipad.revive
}
Write-Host "[Rollback] Done. Boot script removed and daemon cleaned." -ForegroundColor Green
