# Android 单测与 debug 构建门禁，与 tools/ 下的 Python selftest 并列。
# 用法：pwsh -File tools\android_selftest.ps1 [-Worktree <路径>] [-SkipBuild]
# 默认 Worktree 取本脚本所在仓库根；路径含非 ASCII 字符时自动 subst 一个空闲盘符再构建。

param(
    [string]$Worktree = (Split-Path $PSScriptRoot -Parent),
    [string]$Jdk = "$env:USERPROFILE\.jdks\jdk21.0.13_1",
    [string]$Sdk = "$env:LOCALAPPDATA\Android\Sdk",
    [switch]$SkipBuild
)

$ErrorActionPreference = 'Stop'

function Fail([string]$Message) {
    Write-Host "[FAIL] $Message" -ForegroundColor Red
    exit 1
}

if (-not (Test-Path (Join-Path $Jdk 'bin\java.exe'))) {
    Fail "找不到 JDK 21：$Jdk（用 -Jdk 指定）"
}
if (-not (Test-Path (Join-Path $Sdk 'platform-tools\adb.exe'))) {
    Fail "找不到 Android SDK：$Sdk（用 -Sdk 指定）"
}
$android = Join-Path $Worktree 'android'
if (-not (Test-Path (Join-Path $android 'gradlew.bat'))) {
    Fail "找不到 Gradle 工程：$android"
}

$env:JAVA_HOME = $Jdk
$env:ANDROID_HOME = $Sdk
$env:ANDROID_SDK_ROOT = $Sdk

# Gradle 8.13 在含中文的路径下会让 test worker 抛 ClassNotFoundException，先映射到盘符。
$drive = $null
$ascii = $Worktree -match '^[\x20-\x7E]+$'
if (-not $ascii) {
    $used = (cmd /c subst) 2>$null | ForEach-Object { ($_ -split ':')[0].Trim() }
    foreach ($letter in 'Z','Y','X','W','V','U','T','S','R','Q','P','O','N') {
        if ($used -notcontains $letter) { $drive = $letter; break }
    }
    if (-not $drive) { Fail '没有空闲盘符可用于 subst' }
    cmd /c "subst ${drive}: `"$Worktree`"" | Out-Null
    if ($LASTEXITCODE -ne 0) { Fail "subst ${drive}: 失败" }
    $buildRoot = "$drive`:\android"
} else {
    $buildRoot = $android
}

try {
    Write-Host "[INFO] 工程：$buildRoot"
    Write-Host "[INFO] JAVA_HOME=$Jdk"
    Write-Host "[INFO] ANDROID_HOME=$Sdk"

    $tasks = if ($SkipBuild) { ':app:testDebugUnitTest' } else { ':app:testDebugUnitTest', ':app:assembleDebug' }
    Push-Location $buildRoot
    try {
        & .\gradlew.bat --no-daemon @tasks
        $code = $LASTEXITCODE
    } finally {
        Pop-Location
    }
    if ($code -ne 0) { Fail "gradlew 退出码 $code" }

    if (-not $SkipBuild) {
        $apkDir = Join-Path $android 'app\build\outputs\apk\debug'
        $apk = Get-ChildItem $apkDir -Filter 'app*debug*.apk' -ErrorAction SilentlyContinue |
            Sort-Object LastWriteTime -Descending | Select-Object -First 1
        if (-not $apk) { Fail "构建成功但找不到 APK：$apkDir\app*debug*.apk" }
        $size = $apk.Length
        Write-Host "[INFO] APK：$($apk.FullName)（$size 字节，SHA256 $((Get-FileHash $apk.FullName -Algorithm SHA256).Hash)）"
    }
    Write-Host '[PASS] Android 单测与构建通过' -ForegroundColor Green
    exit 0
} finally {
    if ($drive) { cmd /c "subst ${drive}: /d" 2>&1 | Out-Null }
}
