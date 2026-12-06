package com.homecoach.autostart;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

import ai.picovoice.porcupine.PorcupineException;
import ai.picovoice.porcupine.PorcupineManager;
import ai.picovoice.porcupine.PorcupineManagerCallback;

/**
 * 唤醒词常驻监听。
 *
 * 状态机：
 *   IDLE(监听中) --命中"豆包豆包"--> RELEASING(让出麦克风) --> 启动豆包 + 点击通话
 *   CALL(通话中, 麦克风归豆包) --挂断/离开通话页--> IDLE(重新监听)
 *
 * 关键点：命中后必须先 stopListening() 让出麦克风，再启动豆包，
 * 否则豆包会拿到一个仍被占用的录音通道，表现为"听不到你说话"。
 */
public class WakeWordService extends Service {

    private static final String TAG = "WakeWordService";
    private static final String CH_ID = "wake_channel";
    private static final int NOTIF_ID = 1002;

    /** 在 Picovoice Console 申请的 AccessKey */
    private static final String ACCESS_KEY = "YOUR_PICOVOICE_ACCESS_KEY";

    /** assets 目录下由 Console 训练出的中文唤醒词模型 */
    private static final String KEYWORD_ASSET = "doubao_doubao_zh.ppn";
    /** 中文通用模型，Porcupine 3.x 需要显式指定 */
    private static final String MODEL_ASSET = "porcupine_params_zh.pv";
    private static final float SENSITIVITY = 0.55f;

    private static volatile WakeWordService sInstance;

    private PorcupineManager manager;
    private boolean listening = false;
    private final Handler main = new Handler(Looper.getMainLooper());

    @Override
    public void onCreate() {
        super.onCreate();
        sInstance = this;
        createChannel();
        startForeground(NOTIF_ID, buildNotification("正在等待你说「豆包豆包」"));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startListening();
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        releaseEngine();
        sInstance = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ------------------------------------------------------------------
    // 对外接口
    // ------------------------------------------------------------------

    /** 通话结束、回到主界面后调用，重新拿回麦克风 */
    public static void resume(Context ctx) {
        WakeWordService s = sInstance;
        if (s != null) {
            s.main.postDelayed(s::startListening, 1500);
        }
    }

    public static boolean isListening() {
        WakeWordService s = sInstance;
        return s != null && s.listening;
    }

    // ------------------------------------------------------------------
    // 引擎
    // ------------------------------------------------------------------

    private void startListening() {
        if (listening) return;
        if (manager == null && !initEngine()) return;
        try {
            manager.start();
            listening = true;
            updateNotification("正在等待你说「豆包豆包」");
            Log.i(TAG, "listening");
        } catch (PorcupineException e) {
            Log.e(TAG, "start failed", e);
        }
    }

    private void stopListening() {
        if (!listening || manager == null) return;
        try {
            // 这一步会释放内部的 AudioRecord，麦克风还给系统
            manager.stop();
        } catch (PorcupineException e) {
            Log.e(TAG, "stop failed", e);
        }
        listening = false;
        Log.i(TAG, "mic released");
    }

    private boolean initEngine() {
        if (!assetsReady()) {
            Log.e(TAG, "缺少 assets：" + KEYWORD_ASSET + " / " + MODEL_ASSET
                    + "，请按 README 从 Picovoice Console 训练并放入 app/src/main/assets/");
            return false;
        }
        try {
            manager = new PorcupineManager.Builder()
                    .setAccessKey(ACCESS_KEY)
                    .setModelPath(MODEL_ASSET)
                    .setKeywordPath(KEYWORD_ASSET)
                    .setSensitivity(SENSITIVITY)
                    .build(this, callback);
            return true;
        } catch (PorcupineException e) {
            Log.e(TAG, "init failed", e);
            return false;
        }
    }

    /** 检查唤醒词模型文件是否已放进 assets，避免运行期出现莫名其妙的静默失败 */
    private boolean assetsReady() {
        try {
            java.util.List<String> files = java.util.Arrays.asList(getAssets().list(""));
            return files.contains(KEYWORD_ASSET) && files.contains(MODEL_ASSET);
        } catch (Throwable t) {
            return false;
        }
    }

    private void releaseEngine() {
        if (manager != null) {
            try {
                manager.delete();
            } catch (Exception ignore) {
            }
            manager = null;
        }
        listening = false;
    }

    private final PorcupineManagerCallback callback = new PorcupineManagerCallback() {
        @Override
        public void invoke(int keywordIndex) {
            Log.i(TAG, "wake word detected");
            onWakeWord();
        }
    };

    private void onWakeWord() {
        // ① 先给用户一个"听到了"的即时反馈（否则 2-4 秒静默会让人以为没反应）
        playDing();
        // ② 让出麦克风，再启动豆包——顺序不能反
        stopListening();
        // ③ 给系统几百毫秒真正释放录音通道，再交给豆包
        main.postDelayed(() -> MotionService.fire(this), 250);
        updateNotification("已唤醒，正在打开豆包…");
    }

    /**
     * 唤醒提示音。
     * 不占用任何音频资源文件，用系统 ToneGenerator 合成一个短促的「叮」。
     * 走 STREAM_MUSIC，所以请把这台手机的通话音量调到能听清的位置。
     */
    private void playDing() {
        try {
            final android.media.ToneGenerator tg =
                    new android.media.ToneGenerator(android.media.AudioManager.STREAM_MUSIC, 90);
            tg.startTone(android.media.ToneGenerator.TONE_PROP_BEEP, 130);
            // 130ms 的提示音结束后再释放，避免把声音掐断
            main.postDelayed(tg::release, 500);
        } catch (Throwable t) {
            Log.w(TAG, "ding failed", t);
        }
    }

    // ------------------------------------------------------------------
    // 通知
    // ------------------------------------------------------------------
    private void createChannel() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        NotificationChannel ch = new NotificationChannel(
                CH_ID, "语音唤醒", NotificationManager.IMPORTANCE_LOW);
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
    }

    private Notification buildNotification(String text) {
        Notification.Builder b = (Build.VERSION.SDK_INT >= 26)
                ? new Notification.Builder(this, CH_ID)
                : new Notification.Builder(this);
        return b.setContentTitle("回家口语教练")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setOngoing(true)
                .build();
    }

    private void updateNotification(String text) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            nm.notify(NOTIF_ID, buildNotification(text));
        } catch (Throwable ignore) {
        }
    }
}
