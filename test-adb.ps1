<#
.SYNOPSIS
    不装 APK，直接用 adb 验证「回家 -> 自动开启豆包语音通话」整条链路。

.DESCRIPTION
    步骤：唤醒屏幕 -> 启动豆包主界面 -> dump 界面 -> 找到「打电话」按钮
          -> 点击 -> 校验是否进入 RealtimeCallActivity。
    已验证环境：360 N7 Pro / Android 8.1 / 豆包 16.0.0

.PARAMETER AdbPath
    adb.exe 路径。默认自动探测本机已有的两个 adb。

.PARAMETER Serial
    设备序列号。默认 7937da23。

.PARAMETER Hangup
    验证完成后是否挂断（默认 true）。

.EXAMPLE
    .\test-adb.ps1
    .\test-adb.ps1 -Hangup:$false
#>
param(
    [string]$AdbPath = "",
    [string]$Serial  = "7937da23",
    [switch]$Hangup  = $true
)

$ErrorActionPreference = "Stop"

# ---------- 定位 adb ----------
if (-not $AdbPath) {
    $cands = @(
        "E:\Program Files\Microvirt\MEmu\adb.exe",
        "C:\Program Files (x86)\iFlytek\iFlyIME\3.0.1736\adb.exe"
    )
    foreach ($c in $cands) { if (Test-Path $c) { $AdbPath = $c; break } }
}
if (-not $AdbPath -or -not (Test-Path $AdbPath)) {
    throw "找不到 adb.exe，请用 -AdbPath 指定。"
}
Write-Host "adb: $AdbPath" -ForegroundColor DarkGray

function Adb { & $AdbPath -s $Serial @args }

# ---------- 0. 检查设备 ----------
$state = (Adb get-state 2>&1 | Out-String).Trim()
if ($state -ne "device") {
    throw "设备状态是 '$state'，需要 'device'。请先在手机上允许 USB 调试。"
}
Write-Host "[0] 设备已连接" -ForegroundColor Green

# ---------- 1. 唤醒屏幕 ----------
Adb shell input keyevent KEYCODE_WAKEUP 2>$null | Out-Null
Start-Sleep -Milliseconds 500
Adb shell wm dismiss-keyguard 2>$null | Out-Null
Start-Sleep -Milliseconds 500
$wake = (Adb shell "dumpsys power | grep -o 'mWakefulness=[A-Za-z]*'" 2>$null | Out-String).Trim()
Write-Host "[1] 屏幕状态: $wake" -ForegroundColor Green

# ---------- 2. 启动豆包 ----------
Adb shell am start -n com.larus.nova/com.larus.home.impl.MainActivity | Out-Null
Start-Sleep -Seconds 6

$focus = (Adb shell "dumpsys window | grep mCurrentFocus" | Out-String).Trim()
Write-Host "[2] 当前焦点: $focus" -ForegroundColor Green

if ($focus -match "AccountLoginActivity") {
    throw "豆包停留在登录页，请先在手机上登录。"
}

# ---------- 3. dump 界面并定位按钮 ----------
$tmp = Join-Path $env:TEMP "homecoach_ui.xml"
Adb shell "rm -f /sdcard/hc.xml; uiautomator dump /sdcard/hc.xml 2>&1" | Out-Null
Adb pull /sdcard/hc.xml $tmp 2>&1 | Out-Null

[xml]$x = Get-Content $tmp -Raw -Encoding UTF8
$node = $x.SelectNodes("//node") |
        Where-Object { $_.'resource-id' -like "*real_time_call*" -and $_.clickable -eq "true" } |
        Select-Object -First 1

if (-not $node) {
    $node = $x.SelectNodes("//node") |
            Where-Object { $_.'content-desc' -eq "打电话" -and $_.clickable -eq "true" } |
            Select-Object -First 1
}

if (-not $node) {
    Write-Host "[3] 未找到可点击的通话按钮，界面节点如下：" -ForegroundColor Red
    $x.SelectNodes("//node") | Where-Object { $_.text -or $_.'content-desc' } |
        ForEach-Object { "    $($_.'content-desc') | $($_.text) | $($_.'resource-id') | $($_.bounds)" }
    throw "定位失败，豆包可能改版了。"
}

if ($node.bounds -match '\[(\d+),(\d+)\]\[(\d+),(\d+)\]') {
    $cx = [int](([int]$matches[1] + [int]$matches[3]) / 2)
    $cy = [int](([int]$matches[2] + [int]$matches[4]) / 2)
} else {
    throw "坐标解析失败: $($node.bounds)"
}
Write-Host "[3] 命中节点 id=$($node.'resource-id') desc=$($node.'content-desc') -> 点击 ($cx,$cy)" -ForegroundColor Green

# ---------- 4. 点击并校验 ----------
Adb shell input tap $cx $cy | Out-Null
Start-Sleep -Seconds 4

$after = (Adb shell "dumpsys window | grep mCurrentFocus" | Out-String).Trim()
Write-Host "[4] 点击后焦点: $after" -ForegroundColor Green

if ($after -match "RealtimeCallActivity") {
    Write-Host ""
    Write-Host "==== 成功：已进入豆包语音通话 ====" -ForegroundColor Cyan
} else {
    Write-Host ""
    Write-Host "==== 失败：未进入 RealtimeCallActivity ====" -ForegroundColor Red
    if ($Hangup) { exit 1 }
}

# ---------- 5. 收尾 ----------
if ($Hangup) {
    Start-Sleep -Seconds 2
    Adb shell "am force-stop com.larus.nova" | Out-Null
    Start-Sleep -Seconds 1
    Adb shell input keyevent KEYCODE_HOME | Out-Null
    $end = (Adb shell "dumpsys window | grep mCurrentFocus" | Out-String).Trim()
    Write-Host "[5] 已结束通话并回到桌面: $end" -ForegroundColor DarkGray
}
