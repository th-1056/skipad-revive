param(
    [switch]$SkipBuild,
    [switch]$StartDaemon,
    [string]$Device = ""
)

$ErrorActionPreference = "Stop"
$jdk = (Get-ChildItem "C:\Program Files\Eclipse Adoptium" -Directory | Select-Object -First 1).FullName
if ($jdk) {
    $env:JAVA_HOME = $jdk
    $env:PATH = "$jdk\bin;$env:PATH"
}

if (-not $SkipBuild) {
    Write-Host "[1/3] Compiling SkipAdRevive..." -ForegroundColor Cyan
    & "$PSScriptRoot\..\gradlew.bat" assembleDebug --no-daemon
    if ($LASTEXITCODE -ne 0) { throw "Gradle build failed" }
}

if ($Device -match ":") {
    adb connect $Device | Out-Null
}
$adbArgs = if ($Device) { @("-s", $Device) } else { @() }

$apk = "$PSScriptRoot\..\app\build\outputs\apk\debug\app-debug.apk"
Write-Host "[2/3] Installing APK to device..." -ForegroundColor Cyan
& adb @adbArgs install -r $apk
if ($LASTEXITCODE -ne 0) { throw "adb install failed" }

if ($StartDaemon) {
    Write-Host "[3/3] Starting Root UiAutomation daemon..." -ForegroundColor Cyan
    @'
pkill -f com.skipad.revive.daemon.SkipAdDaemon 2>/dev/null
rm -f /data/local/tmp/skipad/daemon.pid /data/local/tmp/skipad/daemon.stopped
mkdir -p /data/local/tmp/skipad && chmod 755 /data/local/tmp/skipad
APK=$(pm path com.skipad.revive | head -n 1 | cut -d: -f2)
LIBDIR="$(dirname "$APK")/lib/arm64"
nohup sh -c "CLASSPATH=$APK app_process -Djava.library.path=$LIBDIR / com.skipad.revive.daemon.SkipAdDaemon" >/dev/null 2>&1 </dev/null &
sleep 3
cat /data/local/tmp/skipad/daemon.pid 2>/dev/null
echo ""
tail -n 20 /data/local/tmp/skipad/daemon.log 2>/dev/null
'@ | & adb @adbArgs shell su
}
