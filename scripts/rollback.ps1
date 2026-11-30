param(
    [switch]$UninstallApp
)

Write-Host "[Rollback] Stopping SkipAdDaemon and cleaning /data/local/tmp/skipad..." -ForegroundColor Yellow
adb shell "su -c 'pkill -f com.skipad.revive.daemon.SkipAdDaemon 2>/dev/null; rm -rf /data/local/tmp/skipad'"

if ($UninstallApp) {
    Write-Host "[Rollback] Uninstalling com.skipad.revive..." -ForegroundColor Yellow
    adb uninstall com.skipad.revive
}
Write-Host "[Rollback] Done. No system partitions or boot scripts were modified." -ForegroundColor Green
