# 一键配置这台"回家口语教练"手机
#
# 用法：
#   .\setup-device.ps1
#   .\setup-device.ps1 -Apk "C:\path\to\app-debug.apk"
#   .\setup-device.ps1 -Serial 7937da23
#
# 做四件事：
#   1. 装 APK（可选）
#   2. 授予 WRITE_SECURE_SETTINGS（无障碍自愈需要）
#   3. 开启无障碍服务 + 加入 Doze 白名单
#   4. 收回豆包的相机权限（让通话变成纯语音，省电且保护隐私）
#
# 注意：麦克风权限不能用 pm grant 授，必须让 App 自己弹窗、在手机上点「始终允许」。
# 360 OS 有自己的权限记录，pm grant 会让系统"显示已授权"但底层仍然拒绝录音。

param(
    [string]$AdbPath = "",
    [string]$Serial  = "7937da23",
    [string]$Apk     = ""
)

$ErrorActionPreference = "Stop"

if (-not $AdbPath) {
    foreach ($c in @(
        "E:\Program Files\Microvirt\MEmu\adb.exe",
        "C:\Program Files (x86)\iFlytek\iFlyIME\3.0.1736\adb.exe"
    )) { if (Test-Path $c) { $AdbPath = $c; break } }
}
if (-not $AdbPath -or -not (Test-Path $AdbPath)) { throw "找不到 adb.exe，请用 -AdbPath 指定" }

function Adb { & $AdbPath -s $Serial @args }

$state = (Adb get-state 2>&1 | Out-String).Trim()
if ($state -ne "device") { throw "设备状态是 '$state'，需要 'device'" }
Write-Host "[0] 设备已连接" -ForegroundColor Green

if ($Apk) {
    Write-Host "[1] 安装 $Apk"
    Adb install -r $Apk | Out-Host
}

Write-Host "[2] 授予 WRITE_SECURE_SETTINGS（无障碍自愈）"
Adb shell "pm grant com.homecoach.autostart android.permission.WRITE_SECURE_SETTINGS"

Write-Host "[3] 开启无障碍服务"
Adb shell "settings put secure enabled_accessibility_services com.homecoach.autostart/com.homecoach.autostart.ClickService"
Adb shell "settings put secure accessibility_enabled 1"
$svc = (Adb shell "settings get secure enabled_accessibility_services" | Out-String).Trim()
Write-Host "    -> $svc"

Write-Host "[4] 加入 Doze 白名单"
Adb shell "dumpsys deviceidle whitelist +com.homecoach.autostart" | Out-Host

Write-Host "[5] 收回豆包相机权限（纯语音通话）"
Adb shell "pm revoke com.larus.nova android.permission.CAMERA"

Write-Host ""
Write-Host "===== 还需要你在手机上手动做 =====" -ForegroundColor Yellow
Write-Host " 1. 打开「回家口语教练」"
Write-Host " 2. 点掉摄像头 / 麦克风的权限弹窗，都选「始终允许」"
Write-Host "    （必须点弹窗，不能用 pm grant，否则 360 OS 不认）"
Write-Host " 3. 点「③ 启动检测服务」"
Write-Host " 4. 设置 -> 权限管理 -> 自启动 -> 允许「回家口语教练」"
Write-Host ""
Write-Host "验证：喊一声「豆包豆包」，应听到「叮」并自动进入通话" -ForegroundColor Cyan
Write-Host "日志：adb shell cat /sdcard/Android/data/com.homecoach.autostart/files/status.txt"
