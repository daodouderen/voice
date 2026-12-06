package com.homecoach.autostart;

import android.accessibilityservice.AccessibilityService;
import android.util.Log;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.List;

/**
 * 无障碍服务，承担三件事：
 *   1. 点击豆包的「打电话」按钮（跨 App 点击，免 root 的唯一合法通道）
 *   2. 以「音量上键」作为唤醒词的物理兜底
 *   3. 监听通话界面是否结束，通知 WakeWordService 重新拿回麦克风
 *
 * 已实测确认的豆包节点（16.0.0 / 360 N7 Pro / Android 8.1）：
 *   real_time_call_ic_container : FrameLayout, clickable=true, bounds=[814,94][936,216]
 *   real_time_call              : ImageView,   clickable=false, content-desc="打电话"
 *   底部动作栏                    : ViewGroup,   clickable=true, content-desc="打电话"
 *
 * 注意：RealtimeCallActivity 是 not exported，只能靠点击进入，不能 am start。
 */
public class ClickService extends AccessibilityService {

    private static final String TAG = "ClickService";

    private static final String PKG_DOUBAO = "com.larus.nova";
    private static final String CALL_ACTIVITY = "RealtimeCallActivity";

    private static final String[] CALL_VIEW_IDS = {
            "com.larus.nova:id/real_time_call_ic_container",
            "com.larus.nova:id/real_time_call"
    };

    private static volatile ClickService sInstance;

    private long armedUntil = 0;
    private boolean inCall = false;

    public static void arm(long durationMs) {
        ClickService s = sInstance;
        if (s != null) {
            s.armedUntil = System.currentTimeMillis() + durationMs;
            Log.i(TAG, "armed for " + durationMs + "ms");
        } else {
            Log.w(TAG, "arm ignored: accessibility service not connected");
        }
    }

    public static boolean isConnected() {
        return sInstance != null;
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        sInstance = this;
        Log.i(TAG, "connected");
    }

    @Override
    public boolean onUnbind(android.content.Intent intent) {
        sInstance = null;
        return super.onUnbind(intent);
    }

    // ------------------------------------------------------------------
    // 物理按键兜底：喊不出来就按音量上键
    // 需要在 accessibility_config.xml 里开 canRequestFilterKeyEvents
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

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // ---- 1. 跟踪通话界面，用于恢复唤醒词监听 ----
        if (event.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            CharSequence cs = event.getClassName();
            String cls = (cs == null) ? "" : cs.toString();
            boolean nowInCall = cls.contains(CALL_ACTIVITY);
            if (nowInCall) {
                inCall = true;
            } else if (inCall) {
                inCall = false;
                Log.i(TAG, "call ended -> resume wake word");
                WakeWordService.resume(getApplicationContext());
            }
        }

        // ---- 2. 点击「打电话」----
        if (System.currentTimeMillis() > armedUntil) return;

        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return;

        CharSequence pkg = root.getPackageName();
        if (pkg == null || !PKG_DOUBAO.contentEquals(pkg)) return;

        AccessibilityNodeInfo node = findByViewId(root, CALL_VIEW_IDS[0]);
        if (node == null) node = findByViewId(root, CALL_VIEW_IDS[1]);
        if (node == null) node = findByDesc(root, "打电话");
        if (node == null) return;

        AccessibilityNodeInfo clickable = node;
        for (int i = 0; i < 4 && clickable != null && !clickable.isClickable(); i++) {
            clickable = clickable.getParent();
        }
        if (clickable == null) clickable = node;

        if (clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            armedUntil = 0;
            Log.i(TAG, "clicked call button (" + clickable.getClassName() + ")");
        } else {
            Log.w(TAG, "performAction(CLICK) returned false");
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
