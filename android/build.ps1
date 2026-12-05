# Builds the SMS bridge APK without Gradle.
# javac cannot handle UNC paths, so the sources are copied to a local temp
# directory, built there, and the finished APK is copied back.
param(
    [string]$OutName = "sms-bridge.apk"
)

# Native tools write warnings to stderr; with Stop those would abort the build.
$ErrorActionPreference = "Continue"

$root = Split-Path -Parent $PSScriptRoot
$androidDir = Join-Path $root "android"

$sdk = $env:ANDROID_HOME
if (-not $sdk) { $sdk = $env:ANDROID_SDK_ROOT }
if (-not $sdk) { $sdk = Join-Path $env:LOCALAPPDATA "Android\Sdk" }
if (-not (Test-Path $sdk)) { throw "Android SDK not found: $sdk" }

$buildTools = Get-ChildItem (Join-Path $sdk "build-tools") -Directory |
    Sort-Object { [version]$_.Name } -Descending | Select-Object -First 1
if (-not $buildTools) { throw "build-tools not found under $sdk" }
$bt = $buildTools.FullName

$platforms = Get-ChildItem (Join-Path $sdk "platforms") -Directory |
    Sort-Object Name -Descending | Select-Object -First 1
if (-not $platforms) { throw "platforms not found under $sdk" }
$androidJar = Join-Path $platforms.FullName "android.jar"

$javac = "javac"
$keytool = "keytool"
if ($env:JAVA_HOME) {
    $javac = Join-Path $env:JAVA_HOME "bin\javac.exe"
    $keytool = Join-Path $env:JAVA_HOME "bin\keytool.exe"
}

$keystore = Join-Path $androidDir "sms-bridge.keystore"
$ksPass = "android"

$work = Join-Path $env:TEMP "smsmcp_android_build"
Write-Host "SDK      : $sdk"
Write-Host "Build-tls: $bt"
Write-Host "Platform : $($platforms.Name)"
Write-Host "Work     : $work"

if (Test-Path $work) { Remove-Item $work -Recurse -Force }
New-Item -ItemType Directory -Force $work | Out-Null
$classesDir = Join-Path $work "classes"
New-Item -ItemType Directory -Force $classesDir | Out-Null
$dexDir = Join-Path $work "dex"
New-Item -ItemType Directory -Force $dexDir | Out-Null

# ------------------------------------------------ copy sources to local disk
Copy-Item (Join-Path $androidDir "AndroidManifest.xml") (Join-Path $work "AndroidManifest.xml")
$srcRoot = Join-Path $androidDir "src"
$workSrc = Join-Path $work "src"
Copy-Item $srcRoot $workSrc -Recurse

# ------------------------------------------------- vendored AOSP preprocessing
# The AOSP sources use android.compat.annotation.UnsupportedAppUsage, which is
# not part of the public SDK. Strip the annotation and its import.
$sources = @()
Get-ChildItem $workSrc -Recurse -Filter *.java | ForEach-Object {
    $text = Get-Content $_.FullName -Raw
    if ($text -match "UnsupportedAppUsage") {
        $text = $text -replace "import android\.compat\.annotation\.UnsupportedAppUsage;\r?\n", ""
        $text = $text -replace "(?m)^\s*@UnsupportedAppUsage(\([^)]*\))?\s*\r?\n", ""
        $utf8NoBom = New-Object System.Text.UTF8Encoding($false)
        [System.IO.File]::WriteAllText($_.FullName, $text, $utf8NoBom)
    }
    $sources += $_.FullName
}
Write-Host "Sources  : $($sources.Count) java files"

# ------------------------------------------------------------------ javac
$argFile = Join-Path $work "sources.txt"
$quoted = $sources | ForEach-Object { '"' + ($_ -replace '\\', '\\') + '"' }
Set-Content -Path $argFile -Value $quoted -Encoding ASCII

& $javac -source 8 -target 8 -encoding UTF-8 -bootclasspath $androidJar `
    -classpath $androidJar -d $classesDir "@$argFile" 2>&1 | ForEach-Object { Write-Host $_ }
if ($LASTEXITCODE -ne 0) { throw "javac failed" }

# --------------------------------------------------------------------- d8
$classFiles = Get-ChildItem $classesDir -Recurse -Filter *.class | ForEach-Object { $_.FullName }
& (Join-Path $bt "d8.bat") --lib $androidJar --min-api 26 --output $dexDir @classFiles 2>&1 | ForEach-Object { Write-Host $_ }
if ($LASTEXITCODE -ne 0) { throw "d8 failed" }

# --------------------------------------------------------------- aapt2 link
$aapt2 = Join-Path $bt "aapt2.exe"
$baseApk = Join-Path $work "base.apk"
& $aapt2 link --manifest (Join-Path $work "AndroidManifest.xml") `
    -I $androidJar --min-sdk-version 26 --target-sdk-version 34 `
    -o $baseApk 2>&1 | ForEach-Object { Write-Host $_ }
if ($LASTEXITCODE -ne 0) { throw "aapt2 link failed" }

# ------------------------------------------------------- add classes.dex
Add-Type -AssemblyName System.IO.Compression.FileSystem
$unsigned = Join-Path $work "app-unsigned.apk"
Copy-Item $baseApk $unsigned -Force
$dexBytes = [System.IO.File]::ReadAllBytes((Join-Path $dexDir "classes.dex"))
$zip = [System.IO.Compression.ZipFile]::Open($unsigned, 'Update')
try {
    $entry = $zip.CreateEntry("classes.dex", [System.IO.Compression.CompressionLevel]::NoCompression)
    $stream = $entry.Open()
    $stream.Write($dexBytes, 0, $dexBytes.Length)
    $stream.Close()
} finally {
    $zip.Dispose()
}

# --------------------------------------------------------------- zipalign
$aligned = Join-Path $work "app-aligned.apk"
& (Join-Path $bt "zipalign.exe") -f -p 4 $unsigned $aligned 2>&1 | ForEach-Object { Write-Host $_ }
if ($LASTEXITCODE -ne 0) { throw "zipalign failed" }

# --------------------------------------------------------------- keystore
if (-not (Test-Path $keystore)) {
    & $keytool -genkeypair -v -keystore $keystore -alias smsbridge `
        -keyalg RSA -keysize 2048 -validity 10000 `
        -storepass $ksPass -keypass $ksPass `
        -dname "CN=SMS MCP Bridge, OU=Local, O=Local, L=Local, ST=Local, C=KR" 2>&1 |
        ForEach-Object { Write-Host $_ }
    if ($LASTEXITCODE -ne 0) { throw "keytool failed" }
}

# ------------------------------------------------------------------ sign
$outApk = Join-Path $work $OutName
& (Join-Path $bt "apksigner.bat") sign --ks $keystore --ks-pass "pass:$ksPass" `
    --key-pass "pass:$ksPass" --out $outApk $aligned 2>&1 | ForEach-Object { Write-Host $_ }
if ($LASTEXITCODE -ne 0) { throw "apksigner failed" }

$finalDir = Join-Path $androidDir "build"
New-Item -ItemType Directory -Force $finalDir | Out-Null
$finalApk = Join-Path $finalDir $OutName
Copy-Item $outApk $finalApk -Force

Write-Host ""
Write-Host "APK: $finalApk"
Write-Host ("Size: {0:N0} bytes" -f (Get-Item $finalApk).Length)
