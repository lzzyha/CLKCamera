# CLKCamera / CLICK-MB 本地开发环境。
# 用法（在仓库根目录的 PowerShell 中 dot-source）：
#   . .\tools\dev-env-clickmb.ps1
#   gradle :app:assembleDebug --offline
#
# 不修改系统环境变量，只影响当前 PowerShell 进程。

$ErrorActionPreference = "Stop"

if (-not $env:CLK_TOOLCHAIN_ROOT) {
    $env:CLK_TOOLCHAIN_ROOT = "D:\01_Doubao\RemoteCamera\_toolchain"
}

$ToolRoot = $env:CLK_TOOLCHAIN_ROOT
$env:JAVA_HOME = Join-Path $ToolRoot "jdk-17.0.21.1+2"
$env:ANDROID_HOME = Join-Path $ToolRoot "android-sdk"
$env:ANDROID_SDK_ROOT = $env:ANDROID_HOME
$env:GRADLE_USER_HOME = Join-Path $ToolRoot "gradle-home"
$GradleBin = Join-Path $ToolRoot "gradle-8.9\bin"
$AdbDir = Join-Path $env:ANDROID_HOME "platform-tools"
$GitDir = Join-Path $ToolRoot "mingit\cmd"

foreach ($p in @("$env:JAVA_HOME\bin", $AdbDir, $GradleBin, $GitDir)) {
    if (($env:Path -split ';') -notcontains $p) {
        $env:Path = "$p;$env:Path"
    }
}

Write-Host "CLK toolchain: $ToolRoot"
Write-Host "JAVA_HOME=$env:JAVA_HOME"
Write-Host "ANDROID_HOME=$env:ANDROID_HOME"
Write-Host "GRADLE_USER_HOME=$env:GRADLE_USER_HOME"
