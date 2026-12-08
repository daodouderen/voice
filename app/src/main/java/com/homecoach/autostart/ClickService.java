package com.homecoach.autostart;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.ContentResolver;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.List;

/**
 * 无障碍服务。职责：
 *   1. 唤醒后点豆包的「打电话」按钮
 *   2. 音量上键作为物理兜底触发
 *   3. 跟踪通话界面状态，供 WakeWordService 判断能否重新占用麦克风
 *
 * 踩过的坑：
 *  - 豆包的 real_time_call_ic_container 是自定义 FrameLayout，
 *    performAction(ACTION_CLICK) 返回 false。
 *  - dispatchGesture 返回 true 只代表"手势被接受"，并不代表真的生效，
 *    实测单次派发经常落空，所以这里做成「多次重试 + 两个入口交替」。
 *  - 两个可用入口：
 *      右上角图标  com.larus.nova:id/real_time_call_ic_container  [814,94][936,216]
 *      底部动作栏  content-desc="打电话"                            [276,1690][514,1795]
 */
public class ClickService extends AccessibilityService {

    private static final String TAG = "ClickService";

    private static final String PKG_DOUBAO = "com.larus.nova";
    private static final String CALL_ACTIVITY = "RealtimeCallActivity";

    private static final String CONTAINER_ID = "com.larus.nova:id/real_time_call_ic_container";
    private static final String CALL_ID = "com.larus.nova:id/real_time_call";
    private static final String HANGUP_ID = "com.larus.nova:id/voice_call_hangup";
    /** 字幕开关。content-desc 是状态指示："显示字幕"=当前关着，"关闭字幕"=当前开着 */
    private static final String SUBTITLE_ID = "com.larus.nova:id/realtime_call_subtitle_button";

    /**
     * 静默自动挂断：通话中如果界面文字（字幕/状态）连续这么久没有变化，
     * 判定为"人已经走了"，自动挂断。
     *
     * 为什么不用音频电平：通话期间麦克风被豆包独占，我们读不到音频，
     * 硬抢会让豆包聋掉。所以改用无障碍读豆包的界面文字作为"有人在说话"的代理信号。
     */
    private static final long SILENCE_TIMEOUT_MS = 10 * 60 * 1000L;
    /** 静默检查的轮询间隔 */
    private static final long SILENCE_TICK_MS = 30 * 1000L;
    /** 按压 Home 离开通话界面后，隔多久自动挂断 */
    private static final long LEAVE_HANGUP_MS = 2000L;

    /**
     * 点击重试节奏。豆包冷启动要 4-6 秒才出现通话图标，
     * 所以窗口必须拉到 15 秒以上，早期几次基本是打在加载页上的。
     */
    private static final long[] ATTEMPT_DELAYS = {
            0, 800, 1600, 2500, 3500, 5000, 7000, 9000, 12000, 15000
    };

    private static volatile ClickService sInstance;

    private final Handler main = new Handler(Looper.getMainLooper());

    private long armedUntil = 0;
    private int attemptIndex = 0;

    /** 豆包是否正处于语音通话界面 */
    private static volatile boolean inCall = false;
    /** 最近一次确认「还在通话中」的时间戳，用于识别卡死状态 */
    public static volatile long lastCallEventAt = 0;

    public static boolean isInCall() {
        return inCall;
    }

    /** 看门狗用：通话状态长时间没更新时强制解除 */
    public static void forceClearCall() {
        inCall = false;
        lastCallEventAt = 0;
    }

    // ------------------------------------------------------------------
    // 对外
    // ------------------------------------------------------------------

    public static void arm(long durationMs) {
        ClickService s = sInstance;
        if (s == null) {
            Log.w(TAG, "arm 忽略：无障碍服务未连接");
            return;
        }
        s.armedUntil = System.currentTimeMillis() + durationMs;
        s.attemptIndex = 0;
        s.main.removeCallbacks(s.retry);
        for (long d : ATTEMPT_DELAYS) {
            s.main.postDelayed(s.retry, d);
        }
        Log.w(TAG, "armed, 开始点击序列");
    }

    public static boolean isConnected() {
        return sInstance != null;
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        sInstance = this;
        main.removeCallbacks(silenceChecker);
        main.postDelayed(silenceChecker, SILENCE_TICK_MS);
        Log.w(TAG, "connected");
    }

    @Override
    public boolean onUnbind(android.content.Intent intent) {
        sInstance = null;
        main.removeCallbacks(retry);
        return super.onUnbind(intent);
    }

    // ------------------------------------------------------------------
    // 点击序列
    // ------------------------------------------------------------------

    /** 最近一次"通话界面有新内容"的时间（有变化说明有人在说话） */
    private volatile long lastCallActivityAt = 0;
    private volatile String lastCallText = "";
    private long lastTextReadAt = 0;

    private final Runnable silenceChecker = new Runnable() {
        @Override
        public void run() {
            try {
                if (inCall && lastCallActivityAt > 0
                        && System.currentTimeMillis() - lastCallActivityAt > SILENCE_TIMEOUT_MS) {
                    Log.w(TAG, "通话静默超过 " + (SILENCE_TIMEOUT_MS / 60000) + " 分钟，自动挂断");
                    lastCallActivityAt = 0;
                    hangup();
                }
            } catch (Throwable t) {
                Log.w(TAG, "silenceChecker error: " + t);
            }
            main.postDelayed(this, SILENCE_TICK_MS);
        }
    };

    /**
     * 进入通话后自动打开字幕。
     *
     * 为什么需要：静默挂断是"看界面文字有没有变化"来判断有没有人在说话。
     * 字幕关掉时，豆包的回答完全不产生文字变化，正常聊天也会被误判成"人走了"。
     * 打开字幕后，豆包每说一句字幕就刷新一次，判断立刻变准。
     *
     * 注意不要盲点：按钮的 content-desc 就是当前状态，
     * "显示字幕" = 当前关闭（要点），"关闭字幕" = 当前已开（别动）。
     */
    private final Runnable enableSubtitle = new Runnable() {
        @Override
        public void run() {
            try {
                AccessibilityNodeInfo root = getRootInActiveWindow();
                if (root == null) return;
                AccessibilityNodeInfo btn = findByViewId(root, SUBTITLE_ID);
                if (btn == null) {
                    Log.w(TAG, "字幕按钮未找到，跳过");
                    return;
                }
                CharSequence d = btn.getContentDescription();
                String desc = (d == null) ? "" : d.toString();
                Log.w(TAG, "字幕按钮状态: " + desc);
                if (desc.contains("显示字幕")) {
                    tapNode(btn, "enable-subtitle");
                } else {
                    Log.w(TAG, "字幕已经是开启状态，不用动");
                }
            } catch (Throwable t) {
                Log.w(TAG, "enableSubtitle error: " + t);
            }
        }
    };

    private final Runnable autoHangup = new Runnable() {
        @Override
        public void run() {
            if (!inCall) return;
            Log.w(TAG, "通话超时，自动挂断");
            hangup();
        }
    };

    private volatile boolean pendingHangup = false;

    private final Runnable afterHangup = new Runnable() {
        @Override
        public void run() {
            if (!inCall) return;
            inCall = false;
            main.removeCallbacks(autoHangup);
            Log.w(TAG, "挂断后收尾 -> 恢复唤醒词监听");
            WakeWordService.resume(getApplicationContext());
        }
    };

    private final Runnable leaveHangup = new Runnable() {
        @Override
        public void run() {
            if (!pendingHangup) return;
            pendingHangup = false;
            Log.w(TAG, "离开通话界面，执行挂断");
            hangup();
        }
    };

    /**
     * 挂断当前通话。
     * 豆包通话界面的挂断按钮平时是隐藏的，需要先点一下屏幕把它唤出来。
     */
    public void hangup() {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return;

        AccessibilityNodeInfo btn = findByViewId(root, HANGUP_ID);
        if (btn != null) {
            tapNode(btn, "hangup");
            return;
        }

        // 控制栏隐藏中：点屏幕中央唤出，再找一次
        Log.w(TAG, "挂断按钮未显示，先点屏幕唤出");
        tapAt(540, 1500);
        main.postDelayed(() -> {
            AccessibilityNodeInfo r2 = getRootInActiveWindow();
            if (r2 == null) return;
            AccessibilityNodeInfo b2 = findByViewId(r2, HANGUP_ID);
            if (b2 != null) {
                tapNode(b2, "hangup-retry");
            } else {
                Log.w(TAG, "仍然找不到挂断按钮");
            }
        }, 500);
    }

    public static void requestHangup() {
        ClickService s = sInstance;
        if (s != null) s.hangup();
    }

    private void tapNode(AccessibilityNodeInfo node, String tag) {
        Rect r = new Rect();
        node.getBoundsInScreen(r);
        if (r.width() <= 0 || r.height() <= 0) return;
        Log.w(TAG, tag + " tap " + r.centerX() + "," + r.centerY());
        if (node.isClickable() && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            Log.w(TAG, tag + " ACTION_CLICK ok");
        } else {
            tapAt(r.centerX(), r.centerY());
        }
    }

    /** 点击过程也写文件，否则出问题时完全抓瞎（360 OS 只放行 W/E 日志） */
    /** 用真实界面节点确认"是否真的在通话页"，比只看事件标记可靠 */
    private boolean isReallyInCall() {
        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root == null) return false;
            return findByViewId(root, "com.larus.nova:id/realtime_call_root") != null
                    || findByViewId(root, "com.larus.nova:id/voice_call_hangup") != null
                    || findByViewId(root, "com.larus.nova:id/realtime_call_root_header") != null;
        } catch (Throwable t) {
            return false;
        }
    }

    private void diag(String msg) {
        Log.w(TAG, msg);
        try {
            java.io.File dir = getExternalFilesDir(null);
            if (dir == null) return;
            if (!dir.exists()) dir.mkdirs();
            java.io.File f = new java.io.File(dir, "click.txt");
            if (f.exists() && f.length() > 64 * 1024) f.delete();
            java.io.FileOutputStream fos = new java.io.FileOutputStream(f, true);
            String ts = new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
                    .format(new java.util.Date());
            fos.write((ts + "  " + msg + "\n").getBytes("UTF-8"));
            fos.close();
        } catch (Throwable ignore) {
        }
    }

    private final Runnable retry = new Runnable() {
        @Override
        public void run() {
            try {
                // inCall 可能是误判：点击后短暂进了通话页又退回聊天页，
                // 但退出事件没到，标记卡在 true，后续重试就全被跳过了。
                // 所以先确认当前真的在通话界面，否则重置继续重试。
                if (inCall) {
                    if (isReallyInCall()) return;
                    Log.w(TAG, "inCall 标记与实际不符，重置后继续重试");
                    diag("inCall 误判，重置后继续重试");
                    inCall = false;
                }
                if (System.currentTimeMillis() > armedUntil) return;  // 窗口过期

                AccessibilityNodeInfo root = getRootInActiveWindow();
                if (root == null) return;
                CharSequence pkg = root.getPackageName();
                if (pkg == null || !PKG_DOUBAO.contentEquals(pkg)) {
                    Log.w(TAG, "attempt: 当前不在豆包界面，跳过");
                    return;
                }

                AccessibilityNodeInfo top = findByViewId(root, CONTAINER_ID);
                if (top == null) top = findByViewId(root, CALL_ID);
                AccessibilityNodeInfo bottom = findByDesc(root, "打电话");

                // 轮流用两个入口，避免某个入口偶发失效
                boolean useTop = (attemptIndex % 2 == 0);
                AccessibilityNodeInfo target = useTop ? top : bottom;
                if (target == null) target = (top != null) ? top : bottom;
                if (target == null) {
                    Log.w(TAG, "attempt: 两个入口都没找到");
                    return;
                }
                attemptIndex++;

                Rect r = new Rect();
                target.getBoundsInScreen(r);
                if (r.width() <= 0 || r.height() <= 0) return;

                Log.w(TAG, "attempt#" + attemptIndex + " tap "
                        + r.centerX() + "," + r.centerY()
                        + " via " + (useTop ? "top" : "bottom"));
                diag("attempt#" + attemptIndex + " tap "
                        + r.centerX() + "," + r.centerY()
                        + " via " + (useTop ? "top" : "bottom"));

                // 先试标准无障碍点击（对底部 ViewGroup 有时有效）
                AccessibilityNodeInfo clickable = target;
                for (int i = 0; i < 3 && clickable != null && !clickable.isClickable(); i++) {
                    clickable = clickable.getParent();
                }
                if (clickable != null && clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    Log.w(TAG, "attempt#" + attemptIndex + " ACTION_CLICK ok");
                }

                // 无论上面成败，都再派发一次真实触摸（更可靠）
                if (tapAt(r.centerX(), r.centerY())) {
                    Log.w(TAG, "attempt#" + attemptIndex + " gesture dispatched");
                }
            } catch (Throwable t) {
                Log.w(TAG, "retry error: " + t);
            }
        }
    };

    private boolean tapAt(int x, int y) {
        try {
            Path path = new Path();
            path.moveTo(x, y);
            GestureDescription.StrokeDescription stroke =
                    new GestureDescription.StrokeDescription(path, 0, 60);
            GestureDescription gesture = new GestureDescription.Builder()
                    .addStroke(stroke)
                    .build();
            return dispatchGesture(gesture, null, null);
        } catch (Throwable t) {
            Log.w(TAG, "tapAt error: " + t);
            return false;
        }
    }

    // ------------------------------------------------------------------
    // 事件
    // ------------------------------------------------------------------

    /**
     * 360 桌面的广告/推广 Activity 特征。
     * 这些是 launcher3 内部的组件（com.bricks.scene 系列），
     * 不能单独卸载，但只要一出现就按返回键秒掉它。
     *   SceneInsertDialogActivity        —— "场景推荐"广告弹窗
     *   CleanBackgroundProcessActivity1  —— "手机加速/清理后台"页面
     */
    private static final String[] AD_MARKERS = {
            "com.bricks.scene",
            "CleanBackgroundProcess",
            "scene.notrigger"
    };

    private void dismissIfAd(String cls) {
        for (String m : AD_MARKERS) {
            if (cls.contains(m)) {
                Log.w(TAG, "检测到 360 广告页面，自动关闭: " + cls);
                main.postDelayed(() -> {
                    try {
                        performGlobalAction(GLOBAL_ACTION_BACK);
                    } catch (Throwable ignore) {
                    }
                }, 350);
                return;
            }
        }
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // ---- 通话中：把界面文字变化当作"有人在说话"的信号 ----
        if (inCall) {
            maybeTrackCallActivity();
        }

        if (event.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return;

        CharSequence cs = event.getClassName();
        String cls = (cs == null) ? "" : cs.toString();

        // 先处理：秒掉 360 桌面的广告/加速页面
        dismissIfAd(cls);

        if (cls.contains(CALL_ACTIVITY)) {
            lastCallEventAt = System.currentTimeMillis();
            if (!inCall) {
                inCall = true;
                pendingHangup = false;
                lastCallActivityAt = System.currentTimeMillis();
                lastCallText = "";
                lastTextReadAt = 0;
                main.removeCallbacks(leaveHangup);
                Log.w(TAG, "进入通话界面（静默 " + (SILENCE_TIMEOUT_MS / 60000) + " 分钟自动挂断）");
                // 等界面稳定后打开字幕，保证静默检测有文字可看
                main.postDelayed(enableSubtitle, 2500);
            }
            return;
        }

        if (!inCall) return;

        // 情况 A：豆包自己切回了聊天页 —— 说明通话真的结束了，可以安全恢复监听
        if (cls.contains(PKG_DOUBAO)) {
            inCall = false;
            main.removeCallbacks(autoHangup);
            main.removeCallbacks(leaveHangup);
            main.removeCallbacks(afterHangup);
            Log.w(TAG, "通话结束（豆包回到聊天页）-> 恢复唤醒词监听");
            WakeWordService.resume(getApplicationContext());
            return;
        }

        // 情况 B：切到别的界面 —— 豆包通话可能仍在后台，绝不抢麦克风。
        // 注意：这里不再对 Home 键做任何特殊处理，Home 就是系统的 Home。
        // 通话是否结束交给「豆包自己切回聊天页」和「静默超时」判断。
        Log.w(TAG, "离开通话界面，通话可能仍在后台，暂不恢复监听");
    }

    // ------------------------------------------------------------------
    // 注意：这里**不再**覆写 onKeyEvent。
    // 之前为了拿音量上键当触发器，返回 true 把它吞掉了，导致用户无法调音量。
    // 而且实测这台机器上系统在 policy 层就把音量键消费了，根本到不了无障碍层。
    // 所以彻底不碰按键，音量键保持系统原生行为。
    // ------------------------------------------------------------------

    // ------------------------------------------------------------------
    // 静默检测：读通话界面文字，变化即视为"有人在说话"
    // ------------------------------------------------------------------

    private void maybeTrackCallActivity() {
        long now = System.currentTimeMillis();
        if (now - lastTextReadAt < 2000) return;   // 最多 2 秒读一次，别太耗
        lastTextReadAt = now;

        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return;
        CharSequence pkg = root.getPackageName();
        if (pkg == null || !PKG_DOUBAO.contentEquals(pkg)) return;

        String t = collectText(root);
        if (t != null && !t.equals(lastCallText)) {
            lastCallText = t;
            lastCallActivityAt = now;
            Log.w(TAG, "通话界面有新内容，重置静默计时");
        }
    }

    private String collectText(AccessibilityNodeInfo root) {
        StringBuilder sb = new StringBuilder();
        try {
            collectInto(root, sb, 0);
        } catch (Throwable ignore) {
        }
        return sb.toString();
    }

    private void collectInto(AccessibilityNodeInfo n, StringBuilder sb, int depth) {
        if (n == null || depth > 12 || sb.length() > 4000) return;
        CharSequence t = n.getText();
        if (t != null && t.length() > 0) sb.append(t);
        CharSequence d = n.getContentDescription();
        if (d != null && d.length() > 0) sb.append(d);
        int c = n.getChildCount();
        for (int i = 0; i < c; i++) {
            collectInto(n.getChild(i), sb, depth + 1);
        }
    }

    // ------------------------------------------------------------------
    // 节点查找
    // ------------------------------------------------------------------

    private AccessibilityNodeInfo findByViewId(AccessibilityNodeInfo root, String viewId) {
        List<AccessibilityNodeInfo> list = root.findAccessibilityNodeInfosByViewId(viewId);
        return (list != null && !list.isEmpty()) ? list.get(0) : null;
    }

    private AccessibilityNodeInfo findByDesc(AccessibilityNodeInfo root, String desc) {
        List<AccessibilityNodeInfo> list = root.findAccessibilityNodeInfosByText(desc);
        if (list != null) {
            for (AccessibilityNodeInfo n : list) {
                CharSequence d = n.getContentDescription();
                if (d != null && desc.contentEquals(d) && n.isClickable()) return n;
            }
            for (AccessibilityNodeInfo n : list) {
                CharSequence d = n.getContentDescription();
                if (d != null && desc.contentEquals(d)) return n;
            }
        }
        return null;
    }

    @Override
    public void onInterrupt() {
    }

    /** 自愈：无障碍服务被强杀清空后重新写回设置（需 WRITE_SECURE_SETTINGS） */
    public static void ensureEnabled(android.content.Context ctx) {
        try {
            String mine = ctx.getPackageName() + "/" + ClickService.class.getName();
            ContentResolver cr = ctx.getContentResolver();
            String cur = Settings.Secure.getString(
                    cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            boolean on = Settings.Secure.getInt(
                    cr, Settings.Secure.ACCESSIBILITY_ENABLED, 0) == 1;
            if (on && cur != null && cur.contains(mine)) return;
            String next = (cur == null || cur.isEmpty()) ? mine : cur + ":" + mine;
            Settings.Secure.putString(
                    cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, next);
            Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1);
            Log.w(TAG, "accessibility auto-restored");
        } catch (Throwable t) {
            Log.w(TAG, "ensureEnabled 失败（缺 WRITE_SECURE_SETTINGS）");
        }
    }
}
