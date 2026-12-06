# 回家口语教练 · Android 端

一台 **360 N7 Pro（Android 8.1 / API 27）** 常驻客厅，用摄像头检测有人进入，
自动点亮屏幕 → 启动豆包 → 点击「打电话」进入实时语音通话。全程离线、不依赖 PC。

---

## 一、已实测确认的事实（别再猜）

| 项目 | 结论 |
|---|---|
| 设备 | 360 N7 Pro，`1809-A01`，Android 8.1.0，API 27，1080×2160 |
| 豆包 | `com.larus.nova`，版本 **16.0.0**，已登录，minSdk 21 |
| 麦克风权限 | `RECORD_AUDIO: granted=true`（**不需要再申请**） |
| 主界面入口 | `com.larus.nova/com.larus.home.impl.MainActivity`（可 `am start`） |
| 通话界面 | `com.larus.voicecall.impl.ui.RealtimeCallActivity` — **not exported，不能直接启动，只能点击进入** |
| 通话按钮节点 | `com.larus.nova:id/real_time_call_ic_container`（FrameLayout，`clickable=true`，`[814,94][936,216]`） |
| 备用节点 | 底部动作栏 ViewGroup，`content-desc="打电话"`，`[276,1690][514,1795]` |
| 点击后行为 | 直接进入通话，状态显示「你可以开始说话」，**无二次确认** |

> 关键教训：`RealtimeCallActivity` 不是 exported，`adb shell am start` 和第三方 App 都启动不了
> （实测报 `Permission Denial: ... not exported from uid 10091`）。
> 所以**必须**走无障碍点击，没有捷径。

---

## 二、App 结构

```
WakeWordService.java  唤醒词常驻监听（Porcupine）—— 主入口
MotionService.java    摄像头方案（可选备选）：帧差检测触发
ClickService.java     无障碍：点「打电话」+ 音量键兜底 + 跟踪通话结束
MainActivity.java     配置页：权限、无障碍、启停、立即测试
BootReceiver.java     开机自启 WakeWordService
```

### 唤醒词状态机（推荐主路径）

```
IDLE 监听中 ──命中「豆包豆包」──> stopListening() 让出麦克风
                                        │ 250ms 等系统真正释放
                                        ▼
                              MotionService.fire()
                              = 亮屏 + 启动豆包 + 武装点击
                                        ▼
                              ClickService 点 real_time_call
                                        ▼
CALL 通话中（麦克风归豆包，KWS 全程关闭，不会自触发）
                                        │ 检测到离开 RealtimeCallActivity
                                        ▼
                              WakeWordService.resume() 重新监听
```

**顺序不能反**：必须先 `manager.stop()` 释放录音通道，再启动豆包。
反过来的话豆包会拿到一个仍被占用的麦克风，表现为"它听不到你说话"。

### 唤醒词需要的两个文件

放在 `app/src/main/assets/`：

| 文件 | 来源 |
|---|---|
| `doubao_doubao_zh.ppn` | [Picovoice Console](https://console.picovoice.ai/) 用「豆包豆包」训练，选中文 |
| `porcupine_params_zh.pv` | Porcupine 官方中文模型包（GitHub releases） |

并在 `WakeWordService.ACCESS_KEY` 填上 Console 给你的免费 AccessKey。

> 不想用 Porcupine 的话，可换开源的 sherpa-onnx KWS（Apache-2.0，无需账号，
> 关键词直接在 `keywords.txt` 里写拼音），只需替换 `initEngine()` 的实现。

### 物理按键兜底

喊不出来就**按一下音量上键**——`ClickService.onKeyEvent` 会吞掉这次按键并直接触发。
零误唤醒、零麦克风冲突、零延迟。

**刻意做成零第三方依赖**（不用 AndroidX、不用 CameraX、不用 Kotlin），
只用 Android Framework API。这样只要装好 Android SDK 就能编译，
不需要从 maven 拉依赖——适合离线/弱网环境。

### 检测参数（`MotionService` 顶部常量）

| 常量 | 默认 | 说明 |
|---|---|---|
| `GRID_W × GRID_H` | 80×60 | 降采样分辨率，越小越省 CPU |
| `DIFF_THRESHOLD` | 25 | 单像素灰度差阈值 |
| `CHANGE_RATIO` | 0.08 | 变化像素超过 8% 判为一帧有运动 |
| `CONFIRM_FRAMES` | 2 | 连续 2 帧确认，抑制灯光突变 |
| `COOLDOWN_MS` | 2 小时 | 触发冷却 |
| 时间窗 | 17:30–23:30 | 窗口外**自动关闭摄像头**，省电降温 |

---

## 三、编译

本机（`C:\Users\hp`）**没有 JDK、没有 Android SDK、外网不通**，所以代码写好了但编译不了。
三种方式任选：

### 方式 A：Android Studio（最省事）
1. 安装 [Android Studio](https://developer.android.com/studio)（需能联网）
2. `File → Open` 选择本 `android-app` 目录
3. 等待 Gradle 同步完成（首次会下载 AGP，约 200MB）
4. `Build → Build Bundle(s)/APK(s) → Build APK(s)`
5. 产物在 `app/build/outputs/apk/debug/app-debug.apk`

### 方式 B：GitHub Actions 云端编译（推荐，不占本机、不用装 Android Studio）

工程里已经带好 [`.github/workflows/android.yml`](.github/workflows/android.yml)。

1. 在 GitHub 新建一个空仓库（私有也行，Actions 对私有仓库同样免费）
2. 把 **`android-app` 目录里的内容**作为仓库根目录推上去：

```bash
cd android-app
git init
git add .
git commit -m "init"
git branch -M main
git remote add origin https://github.com/<你的账号>/<仓库名>.git
git push -u origin main
```

3. 打开仓库的 **Actions** 标签页，等 3–5 分钟
4. 点进那次运行，页面底部 **Artifacts** 里下载 `homecoach-debug-apk`
5. 解压得到 `app-debug.apk`

> 关键点：workflow 里**没有用 `./gradlew`**，而是用 `gradle/actions/setup-gradle`
> 现场装 Gradle 8.5 再跑 `gradle assembleDebug`。这样你不需要提交
> `gradle/wrapper/gradle-wrapper.jar` 那个二进制文件——本机没有 SDK 也生成不了它。

如果仓库根不是 android-app 的内容（例如放在子目录），给 workflow 里两个 `run`
步骤加一行 `working-directory: android-app` 即可，文件顶部注释里也写了。

### 方式 C：命令行 SDK
装 `Android SDK Command-line Tools` 后：
```bash
sdkmanager "platforms;android-34" "build-tools;34.0.0"
./gradlew assembleDebug
```

---

## 四、安装与首次配置

```powershell
$adb = "E:\Program Files\Microvirt\MEmu\adb.exe"   # 本机现成的 adb
& $adb install -r app-debug.apk

# 授权 + 白名单
& $adb shell pm grant com.homecoach.autostart android.permission.CAMERA
& $adb shell dumpsys deviceidle whitelist +com.homecoach.autostart
```

然后在手机上：

1. 打开 App → 点「① 开启无障碍服务」→ 在系统列表里找到「回家口语教练」→ 打开
2. 点「② 忽略电池优化」
3. 点「③ 启动检测服务」
4. **360 OS 额外一步（ADB 改不了）**：设置 → 权限管理 → 自启动 → 允许本 App
5. 点「立即测试一次」验证整条链路

---

## 五、已知风险与对策

| 风险 | 对策 |
|---|---|
| 豆包大改版导致 view id 变化 | 代码里已做三级兜底：两个 view id → content-desc「打电话」 |
| 灯光/窗帘/电视画面误触发 | 连续 2 帧确认 + 8% 像素阈值；可缩小检测区域（改 `downsample` 只取局部） |
| 摄像头常开 + 长期充电发热 | 只在 17:30–23:30 开摄像头；配合智能插座定时供电 |
| 360 OS 杀后台 | Doze 白名单 + 系统自启动白名单 |
| 夜间低光误判 | 可加亮度均值判断，低于阈值时降低灵敏度 |
| 通话结束后残留 | 下一次触发前不清理，豆包自己会回到主界面；如需可加 `am force-stop` |

---

## 六、先别编译：可以用 ADB 直接验证整条链路

见同目录 `test-adb.ps1`，它不依赖 APK，直接用 adb 复现
「唤醒 → 启动豆包 → 点击通话 → 校验界面」的完整流程。
先用它确认现场可靠，再去编译 App。
