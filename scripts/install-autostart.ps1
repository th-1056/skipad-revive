param(
    [switch]$TestRun,
    [string]$Device = ""
)

$ErrorActionPreference = "Stop"
$localScript = "$PSScriptRoot\skipad_revive.sh"
if (-not (Test-Path $localScript)) { throw "Missing $localScript" }

if ($Device -match ":") {
    adb connect $Device | Out-Null
}
$adbArgs = if ($Device) { @("-s", $Device) } else { @() }

# Enforce Unix LF line endings before base64 encoding
$lfContent = (Get-Content -Raw -Path $localScript) -replace "`r`n", "`n"
$b64 = [Convert]::ToBase64String([System.Text.Encoding]::UTF8.GetBytes($lfContent))

Write-Host "[1/2] Installing /data/adb/service.d/skipad_revive.sh (chmod 755)..." -ForegroundColor Cyan
$cmd = @"
mkdir -p /data/adb/service.d
echo '$b64' | base64 -d > /data/adb/service.d/skipad_revive.sh
chmod 755 /data/adb/service.d/skipad_revive.sh
chown root:root /data/adb/service.d/skipad_revive.sh
sh -n /data/adb/service.d/skipad_revive.sh && echo "SYNTAX_OK"
ls -la /data/adb/service.d/skipad_revive.sh
"@
$cmd | & adb @adbArgs shell su
if ($LASTEXITCODE -ne 0) { throw "Failed to install boot script" }

if ($TestRun) {
    Write-Host "[2/2] Simulating one-shot boot execution of /data/adb/service.d/skipad_revive.sh..." -ForegroundColor Cyan
    @'
pkill -f com.skipad.revive.daemon.SkipAdDaemon 2>/dev/null
rm -f /data/local/tmp/skipad/daemon.pid /data/local/tmp/skipad/boot.log
sh /data/adb/service.d/skipad_revive.sh
sleep 12
echo "=== BOOT LOG ==="
cat /data/local/tmp/skipad/boot.log 2>/dev/null
echo "=== PID ==="
PID=$(cat /data/local/tmp/skipad/daemon.pid 2>/dev/null)
echo "$PID"
echo "=== OOM_SCORE_ADJ ==="
cat "/proc/$PID/oom_score_adj" 2>/dev/null
echo "=== VERIFY ZERO RESIDENT SHELL SCRIPTS FROM SKIPAD ==="
ps -ef | grep -E "skipad_revive|SkipAd" | grep -v grep
echo "=== VERIFY DE STORAGE SHARED_PREFS ==="
ls -la /data/user_de/0/com.skipad.revive/shared_prefs 2>/dev/null
echo "=== STATS ==="
cat /data/local/tmp/skipad/stats.json 2>/dev/null
'@ | & adb @adbArgs shell su
}
