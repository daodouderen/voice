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
 *   3. 监听通话结束，通知 WakeWordService 重新监听
 *
 * 关于点击方式（踩过的坑）：
 *   豆包的 real_time_call_ic_container 是自定义 FrameLayout，
 *   虽然 clickable=true，但 performAction(ACTION_CLICK) 实测返回 false。
 *   真正有效的是「派发一次真实触摸」，所以走 dispatchGesture()。
 *   两条路径：
 *     A. 找到节点 -> 用节点中心坐标点击（自适应，改版也不怕）
 *     B. 10 秒内没找到节点 -> 直接点固定坐标 (875,155) 兜底
 *
 * 已实测节点（豆包 16.0.0 / 360 N7 Pro / 1080x2160）：
 *   com.larus.nova:id/real_time_call_ic_container  clickable=true  [814,94][936,216]
 */
public class ClickService extends AccessibilityService {

    private static final String TAG = "ClickService";

    private static final String PKG_DOUBAO = "com.larus.nova";
    private static final String CALL_ACTIVITY = "RealtimeCallActivity";

    private static final String[] CALL_VIEW_IDS = {
            "com.larus.nova:id/real_time_call_ic_container",
            "com.larus.nova:id/real_time_call"
    };

    /** 右上角「打电话」图标的中心点（本机 1080x2160 实测），仅作兜底 */
    private static final int FIXED_X = 875;
    private static final int FIXED_Y = 155;

    /** 武装后等多久还没找到节点，就用固定坐标兜底 */
    private static final long FALLBACK_DELAY_MS = 10000;

    private static volatile ClickService sInstance;

    private final Handler main = new Handler(Looper.getMainLooper());

    private long armedUntil = 0;
    /** 豆包是否正处于语音通话界面。static：WakeWordService 也要查这个状态 */
    private static volatile boolean inCall = false;
    /** 最近一次确认「还在通话中」的时间戳，用于识别卡死状态 */
    public static volatile long lastCallEventAt = 0;

    public static boolean isInCall() {
        return inCall;
    }

    /** 看门狗用：通话状态长时间没有更新时，强制解除，避免永久卡在"通话中" */
    public static void forceClearCall() {
        inCall = false;
        lastCallEventAt = 0;
    }

    // ------------------------------------------------------------------
    // 对外接口
    // ------------------------------------------------------------------

    /** 由 MotionService / WakeWordService 调用：在 durationMs 内尝试点「打电话」 */
    public static void arm(long durationMs) {
        ClickService s = sInstance;
        if (s == null) {
            Log.w(TAG, "arm ignored: accessibility service not connected");
            return;
        }
        s.armedUntil = System.currentTimeMillis() + durationMs;
        s.main.removeCallbacks(s.fallbackTap);
        s.main.postDelayed(s.fallbackTap, FALLBACK_DELAY_MS);
        Log.i(TAG, "armed for " + durationMs + "ms");
    }

    public static boolean isConnected() {
        return sInstance != null;
    }

    /**
     * 自愈：如果无障碍服务被系统清空，重新写回设置。
     *
     * 实测：`am force-stop`（强杀）会把 enabled_accessibility_services 清空、
     * accessibility_enabled 置 0；而普通的内存回收不会。
     * 所以只能在被强杀后由「下次启动」来恢复。
     *
     * 需要 android.permission.WRITE_SECURE_SETTINGS（signature|development，
     * 可通过 adb 授权）：
     *   adb shell pm grant com.homecoach.autostart android.permission.WRITE_SECURE_SETTINGS
     */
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
            Log.i(TAG, "accessibility auto-restored -> " + next);
        } catch (Throwable t) {
            Log.e(TAG, "ensureEnabled 失败（多半是没授予 WRITE_SECURE_SETTINGS）", t);
        }
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        sInstance = this;
        Log.i(TAG, "connected, capabilities ready");
    }

    @Override
    public boolean onUnbind(android.content.Intent intent) {
        sInstance = null;
        main.removeCallbacks(fallbackTap);
        return super.onUnbind(intent);
    }

    // ------------------------------------------------------------------
    // 物理按键兜底：音量上键
    // ------------------------------------------------------------------
    @Override
    protected boolean onKeyEvent(KeyEvent event) {
        if (event.getKeyCode() == KeyEvent.KEYCODE_VOLUME_UP
                && event.getAction() == KeyEvent.ACTION_DOWN
                && event.getRepeatCount() == 0) {
            Log.i(TAG, "volume-up pressed -> fire");
            MotionService.fire(this);
            return true; // 吞掉，不改变音量
        }
        return false;
    }

    // ------------------------------------------------------------------
    // 主逻辑
    // ------------------------------------------------------------------
    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // 1. 跟踪通话界面，用于恢复唤醒词监听
        if (event.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            CharSequence cs = event.getClassName();
            String cls = (cs == null) ? "" : cs.toString();
            if (cls.contains(CALL_ACTIVITY)) {
                inCall = true;
                lastCallEventAt = System.currentTimeMillis();
            } else if (inCall) {
                inCall = false;
                Log.w(TAG, "call ended -> resume wake word");
                WakeWordService.resume(getApplicationContext());
            }
        }

        // 2. 尝试点击「打电话」
        if (System.currentTimeMillis() > armedUntil) return;

        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return;

        CharSequence pkg = root.getPackageName();
        if (pkg == null || !PKG_DOUBAO.contentEquals(pkg)) return;

        AccessibilityNodeInfo node = findByViewId(root, CALL_VIEW_IDS[0]);
        if (node == null) node = findByViewId(root, CALL_VIEW_IDS[1]);
        if (node == null) node = findByDesc(root, "打电话");
        if (node == null) return;

        Rect r = new Rect();
        node.getBoundsInScreen(r);
        if (r.width() <= 0 || r.height() <= 0) return;

        Log.i(TAG, "found call button at " + r.centerX() + "," + r.centerY()
                + " clickable=" + node.isClickable());

        // 先试标准无障碍点击（有些控件这条更快）
        AccessibilityNodeInfo clickable = node;
        for (int i = 0; i < 4 && clickable != null && !clickable.isClickable(); i++) {
            clickable = clickable.getParent();
        }
        if (clickable != null && clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            Log.i(TAG, "clicked via ACTION_CLICK");
            disarm();
            return;
        }

        // 豆包不认 ACTION_CLICK，改用真实触摸手势
        Log.w(TAG, "ACTION_CLICK rejected, dispatching touch gesture");
        if (tapAt(r.centerX(), r.centerY())) {
            Log.i(TAG, "clicked via dispatchGesture");
            disarm();
        } else {
            Log.e(TAG, "dispatchGesture failed");
        }
    }

    /** 10 秒兜底：还没点到就直接按固定坐标点一次 */
    private final Runnable fallbackTap = new Runnable() {
        @Override
        public void run() {
            if (System.currentTimeMillis() > armedUntil) return; // 已经点到了
            Log.w(TAG, "no node within " + FALLBACK_DELAY_MS + "ms, tap fixed coordinate");
            if (tapAt(FIXED_X, FIXED_Y)) {
                Log.i(TAG, "fallback click at " + FIXED_X + "," + FIXED_Y);
            } else {
                Log.e(TAG, "fallback click failed");
            }
            disarm();
        }
    };

    private void disarm() {
        armedUntil = 0;
        main.removeCallbacks(fallbackTap);
    }

    /** 在 (x,y) 派发一次 60ms 的单击手势，等价于手指点一下 */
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
            Log.e(TAG, "tapAt error", t);
            return false;
        }
    }

    private AccessibilityNodeInfo findByViewId(AccessibilityNodeInfo root, String viewId) {
        List<AccessibilityNodeInfo> list = root.findAccessibilityNodeInfosByViewId(viewId);
        return (list != null && !list.isEmpty()) ? list.get(0) : null;
    }

    private AccessibilityNodeInfo findByDesc(AccessibilityNodeInfo root, String desc) {
        List<AccessibilityNodeInfo> list = root.findAccessibilityNodeInfosByText(desc);
        if (list != null) {
            for (AccessibilityNodeInfo n : list) {
                CharSequence d = n.getContentDescription();
                if (d != null && desc.contentEquals(d)) return n;
            }
            if (!list.isEmpty()) return list.get(0);
        }
        return null;
    }

    @Override
    public void onInterrupt() {
    }
}
