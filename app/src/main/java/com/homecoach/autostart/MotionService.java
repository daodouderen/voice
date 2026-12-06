package com.homecoach.autostart;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.ImageFormat;
import android.graphics.SurfaceTexture;
import android.hardware.Camera;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;

import java.util.Calendar;
import java.util.List;

/**
 * 摄像头运动检测前台服务。
 *
 * 流程：Camera 预览帧 -> 灰度降采样 -> 帧差 -> 连续 2 帧确认
 *       -> 时间窗 + 冷却检查 -> 唤醒屏幕 + 启动豆包 + 武装 ClickService
 */
public class MotionService extends Service implements Camera.PreviewCallback {

    private static final String TAG = "MotionService";
    private static final String CH_ID = "motion_channel";
    private static final int NOTIF_ID = 1001;

    // ---- 检测参数（可按现场情况调）----
    private static final int GRID_W = 80;             // 降采样后的宽
    private static final int GRID_H = 60;             // 降采样后的高
    private static final int DIFF_THRESHOLD = 25;     // 单像素灰度差阈值(0-255)
    private static final double CHANGE_RATIO = 0.08;  // 变化像素占比阈值
    private static final int CONFIRM_FRAMES = 2;      // 需要连续确认的帧数
    private static final long CONFIRM_WINDOW_MS = 3000;
    private static final long COOLDOWN_MS = 2 * 60 * 60 * 1000L;  // 触发冷却：2 小时
    private static final long FRAME_INTERVAL_MS = 100;            // 最高 10fps

    // ---- 检测时间窗：17:30 - 23:30 ----
    private static final int WINDOW_START_MIN = 17 * 60 + 30;
    private static final int WINDOW_END_MIN = 23 * 60 + 30;

    public static volatile boolean isRunning = false;

    private Camera camera;
    private int previewW = 640, previewH = 480;
    private byte[] prevGray;
    private long lastTriggerAt = 0;
    private long lastMotionAt = 0;
    private long lastFrameAt = 0;
    private int motionHits = 0;

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
        startForeground(NOTIF_ID, buildNotification());
        isRunning = true;
        openCamera();
        Log.i(TAG, "created, camera=" + (camera != null));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (!isRunning) {
            isRunning = true;
            openCamera();
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        isRunning = false;
        closeCamera();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ------------------------------------------------------------------
    // 摄像头
    // ------------------------------------------------------------------
    @SuppressWarnings("deprecation")
    private void openCamera() {
        if (camera != null) return;
        try {
            camera = Camera.open(0); // 0 = 后置
            Camera.Parameters p = camera.getParameters();
            p.setPreviewFormat(ImageFormat.NV21);

            List<Camera.Size> sizes = p.getSupportedPreviewSizes();
            Camera.Size best = sizes.get(0);
            for (Camera.Size s : sizes) {
                if (s.width >= 320 && (best.width < 320 || s.width < best.width)) best = s;
            }
            p.setPreviewSize(best.width, best.height);
            previewW = best.width;
            previewH = best.height;
            camera.setParameters(p);

            camera.setPreviewTexture(new SurfaceTexture(0));
            camera.setPreviewCallback(this);
            camera.startPreview();
            Log.i(TAG, "camera opened " + previewW + "x" + previewH);
        } catch (Throwable t) {
            Log.e(TAG, "openCamera failed", t);
            camera = null;
        }
    }

    private void closeCamera() {
        if (camera == null) return;
        try {
            camera.setPreviewCallback(null);
            camera.stopPreview();
            camera.release();
        } catch (Throwable ignore) {
        }
        camera = null;
        prevGray = null;
    }

    // ------------------------------------------------------------------
    // 帧处理
    // ------------------------------------------------------------------
    @Override
    public void onPreviewFrame(byte[] data, Camera cam) {
        if (data == null) return;
        long now = System.currentTimeMillis();
        if (now - lastFrameAt < FRAME_INTERVAL_MS) return;
        lastFrameAt = now;

        // 时间窗外释放摄像头，省电 + 降温
        if (!inTimeWindow(now)) {
            closeCamera();
            return;
        }

        byte[] gray = downsample(data);
        if (prevGray != null && isChanged(gray, prevGray)) {
            onMotionFrame(now);
        }
        prevGray = gray;
    }

    /** NV21 的 Y 分量就是灰度图，按步长抽样到 GRID_W x GRID_H */
    private byte[] downsample(byte[] nv21) {
        byte[] out = new byte[GRID_W * GRID_H];
        int stepX = Math.max(1, previewW / GRID_W);
        int stepY = Math.max(1, previewH / GRID_H);
        for (int y = 0; y < GRID_H; y++) {
            int srcRow = (y * stepY) * previewW;
            for (int x = 0; x < GRID_W; x++) {
                int idx = srcRow + x * stepX;
                out[y * GRID_W + x] = (idx < nv21.length) ? nv21[idx] : 0;
            }
        }
        return out;
    }

    private boolean isChanged(byte[] cur, byte[] prev) {
        int changed = 0;
        for (int i = 0; i < cur.length; i++) {
            int d = Math.abs((cur[i] & 0xFF) - (prev[i] & 0xFF));
            if (d > DIFF_THRESHOLD) changed++;
        }
        return changed > (int) (cur.length * CHANGE_RATIO);
    }

    private void onMotionFrame(long now) {
        if (now - lastMotionAt > CONFIRM_WINDOW_MS) motionHits = 0;
        lastMotionAt = now;
        motionHits++;
        if (motionHits < CONFIRM_FRAMES) return;
        motionHits = 0;

        if (now - lastTriggerAt < COOLDOWN_MS) return;
        lastTriggerAt = now;

        Log.i(TAG, "motion confirmed -> fire");
        fire(this);
    }

    private boolean inTimeWindow(long now) {
        Calendar c = Calendar.getInstance();
        int m = c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE);
        return m >= WINDOW_START_MIN && m <= WINDOW_END_MIN;
    }

    // ------------------------------------------------------------------
    // 触发动作（也供 MainActivity 的"立即测试"按钮调用）
    // ------------------------------------------------------------------
    @SuppressWarnings("deprecation")
    public static void fire(Context ctx) {
        try {
            PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            PowerManager.WakeLock wl = pm.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                            | PowerManager.ACQUIRE_CAUSES_WAKEUP
                            | PowerManager.ON_AFTER_RELEASE,
                    "homecoach:wake");
            wl.acquire(20000);

            // 先武装点击服务，再启动豆包，避免时序竞争
            // 25 秒：豆包冷启动要 4-6 秒，重试要持续到稳定为止
            ClickService.arm(25000);

            Intent i = ctx.getPackageManager().getLaunchIntentForPackage("com.larus.nova");
            if (i != null) {
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
                ctx.startActivity(i);
                Log.i(TAG, "doubao launched");
            } else {
                Log.e(TAG, "doubao not installed");
            }
        } catch (Throwable t) {
            Log.e(TAG, "fire failed", t);
        }
    }

    // ------------------------------------------------------------------
    // 通知
    // ------------------------------------------------------------------
    private void createChannel() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        NotificationChannel ch = new NotificationChannel(
                CH_ID, "回家人体检测", NotificationManager.IMPORTANCE_LOW);
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
    }

    private Notification buildNotification() {
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            b = new Notification.Builder(this, CH_ID);
        } else {
            b = new Notification.Builder(this);
        }
        return b.setContentTitle("回家口语教练")
                .setContentText("正在监听客厅画面（仅本地帧差计算）")
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setOngoing(true)
                .build();
    }
}
