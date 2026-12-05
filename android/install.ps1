# Installs the SMS bridge APK and grants the runtime permissions it needs.
param(
    [string]$ApkPath
)

$root = Split-Path -Parent $PSScriptRoot
if (-not $ApkPath) { $ApkPath = Join-Path $root "android\build\sms-bridge.apk" }
if (-not (Test-Path $ApkPath)) { throw "APK not found: $ApkPath (run android\build.ps1 first)" }

$sdk = $env:ANDROID_HOME
if (-not $sdk) { $sdk = $env:ANDROID_SDK_ROOT }
if (-not $sdk) { $sdk = Join-Path $env:LOCALAPPDATA "Android\Sdk" }
$adb = Join-Path $sdk "platform-tools\adb.exe"
if (-not (Test-Path $adb)) { $adb = "adb" }

$package = "com.smsmcp.bridge"

Write-Host "Installing $ApkPath"
& $adb install -r $ApkPath
if ($LASTEXITCODE -ne 0) { throw "adb install failed" }

foreach ($perm in @("READ_SMS", "SEND_SMS", "RECEIVE_MMS", "READ_CONTACTS", "READ_CALL_LOG")) {
    & $adb shell pm grant $package "android.permission.$perm"
}

Write-Host "Verifying bridge..."
& $adb shell "content call --uri content://$package --method ping --arg installcheck --extra req:s:e30="
