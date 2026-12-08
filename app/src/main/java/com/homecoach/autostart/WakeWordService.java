package com.homecoach.autostart;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.media.ToneGenerator;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

import com.k2fsa.sherpa.onnx.FeatureConfig;
import com.k2fsa.sherpa.onnx.KeywordSpotter;
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig;
import com.k2fsa.sherpa.onnx.KeywordSpotterResult;
import com.k2fsa.sherpa.onnx.OnlineModelConfig;
import com.k2fsa.sherpa.onnx.OnlineStream;
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig;

import java.io.File;
import java.io.FileOutputStream;

/**
 * 唤醒词常驻监听（sherpa-onnx 离线 KWS，无需任何账号）。
 *
 * 关键约束（都踩过坑）：
 *  1. 命中唤醒词后必须先把麦克风彻底还给系统，再启动豆包；
 *     否则豆包进了通话界面却收不到声音。
 *  2. 释放动作必须在工作线程退出后做（不能在 worker 线程里 join 自己）。
 *  3. 服务被系统重启时（START_STICKY），如果豆包正在通话，绝不能重新抢麦克风。
 *  4. 本机 VOICE_RECOGNITION 源会被 AudioFlinger 拒绝，必须从 MIC 开始降级。
 *  5. 360 OS 只放行 W/E 级日志，所以 diag() 用 Log.w 并落盘。
 */
public class WakeWordService extends Service {

    private static final String TAG = "WakeWordService";
    private static final String CH_ID = "wake_channel";
    private static final int NOTIF_ID = 1002;

    private static final int SAMPLE_RATE = 16000;
    private static final String ASSET_DIR = "kws";

    /** 释放麦克风后等多久再拉起豆包，给音频 HAL 一点时间收回输入通道 */
    private static final long FIRE_DELAY_MS = 1200;

    private static volatile WakeWordService sInstance;

    private final Handler main = new Handler(Looper.getMainLooper());

    private KeywordSpotter kws;
    private volatile AudioRecord audioRecord;
    private Thread worker;
    private volatile boolean listening = false;
    /**
     * "发射窗口"：命中唤醒词后的一段时间内，禁止重新开始监听。
     * 因为豆包从启动到真正拿到麦克风要 4-6 秒，这段时间里
     * 看门狗会看到"没在监听 + 还没进通话"，就急着重启监听，把麦克风抢回去，
     * 结果豆包进了通话却一个字都听不到。
     */
    private volatile long suppressUntil = 0;
    private static final long FIRE_SUPPRESS_MS = 30000;

    @Override
    public void onCreate() {
        super.onCreate();
        sInstance = this;
        createChannel();
        startForeground(NOTIF_ID, buildNotification("正在等待你说「豆包豆包」"));
        main.postDelayed(watchdog, 10000);
    }

    /**
     * 看门狗：每 10 秒自检一次。
     * 能处理两种情况：
     *  1) 通话结束后 resume() 因时序问题没生效 -> 重新开始监听
     *  2) 通话状态标记卡在 true 再也不会更新 -> 超时 60 秒强制解除
     */
    private final Runnable watchdog = new Runnable() {
        @Override
        public void run() {
            try {
                if (!listening) {
                    boolean stale = ClickService.isInCall()
                            && System.currentTimeMillis() - ClickService.lastCallEventAt > 60000;
                    if (stale) {
                        diag("watchdog: 通话状态卡死 60s，强制解除");
                        ClickService.forceClearCall();
                    }
                    if (!ClickService.isInCall()) {
                        diag("watchdog: 未在监听，尝试恢复");
                        startListening();
                    }
                }
            } catch (Throwable t) {
                diag("watchdog error: " + t);
            }
            main.postDelayed(this, 10000);
        }
    };

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // 豆包通话期间绝不抢麦克风（服务可能被系统重启，这里必须拦住）
        if (ClickService.isInCall()) {
            diag("onStartCommand: 豆包通话中，跳过监听");
        } else {
            startListening();
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        main.removeCallbacks(watchdog);
        stopListening();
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

    /** 通话结束后调用，重新拿回麦克风 */
    public static void resume(Context ctx) {
        WakeWordService s = sInstance;
        if (s != null) {
            s.suppressUntil = 0;   // 通话都结束了，发射窗口作废
            s.main.postDelayed(s::startListening, 1500);
        }
    }

    public static boolean isListening() {
        WakeWordService s = sInstance;
        return s != null && s.listening;
    }

    // ------------------------------------------------------------------
    // 诊断
    // ------------------------------------------------------------------

    private void diag(String msg) {
        Log.w(TAG, msg);
        try {
            File dir = getExternalFilesDir(null);
            if (dir == null) return;
            if (!dir.exists()) dir.mkdirs();
            File f = new File(dir, "status.txt");
            if (f.exists() && f.length() > 64 * 1024) f.delete();
            FileOutputStream fos = new FileOutputStream(f, true);
            String ts = new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
                    .format(new java.util.Date());
            fos.write((ts + "  " + msg + "\n").getBytes("UTF-8"));
            fos.close();
        } catch (Throwable ignore) {
        }
    }

    // ------------------------------------------------------------------
    // 引擎
    // ------------------------------------------------------------------

    private boolean initEngine() {
        if (kws != null) return true;
        try {
            String[] files = getAssets().list(ASSET_DIR);
            if (files == null || files.length == 0) {
                diag("assets/" + ASSET_DIR + " 为空");
                return false;
            }

            String encoder = null, decoder = null, joiner = null, tokens = null;
            for (String f : files) {
                String n = f.toLowerCase();
                if (n.equals("tokens.txt")) tokens = f;
                else if (n.endsWith(".onnx")) {
                    // 优先 int8，体积小、加载快
                    if (n.contains("encoder")) {
                        if (encoder == null || n.contains("int8")) encoder = f;
                    } else if (n.contains("decoder")) {
                        if (decoder == null || n.contains("int8")) decoder = f;
                    } else if (n.contains("joiner")) {
                        if (joiner == null || n.contains("int8")) joiner = f;
                    }
                }
            }
            if (encoder == null || decoder == null || joiner == null || tokens == null) {
                diag("模型文件不全 enc=" + encoder + " dec=" + decoder
                        + " joi=" + joiner + " tok=" + tokens);
                return false;
            }

            FeatureConfig feat = new FeatureConfig();
            feat.setSampleRate(SAMPLE_RATE);
            feat.setFeatureDim(80);

            OnlineTransducerModelConfig tr = new OnlineTransducerModelConfig();
            tr.setEncoder(ASSET_DIR + "/" + encoder);
            tr.setDecoder(ASSET_DIR + "/" + decoder);
            tr.setJoiner(ASSET_DIR + "/" + joiner);

            OnlineModelConfig model = new OnlineModelConfig();
            model.setTransducer(tr);
            model.setTokens(ASSET_DIR + "/" + tokens);
            model.setNumThreads(1);
            model.setProvider("cpu");
            model.setModelType("zipformer2");

            KeywordSpotterConfig cfg = new KeywordSpotterConfig();
            cfg.setFeatConfig(feat);
            cfg.setModelConfig(model);
            cfg.setKeywordsFile(ASSET_DIR + "/keywords.txt");
            cfg.setKeywordsScore(3.0f);
            cfg.setKeywordsThreshold(0.30f);
            cfg.setMaxActivePaths(4);
            cfg.setNumTrailingBlanks(2);

            kws = new KeywordSpotter(getAssets(), cfg);
            diag("engine ready: " + encoder);
            return true;
        } catch (Throwable t) {
            diag("initEngine failed: " + t);
            return false;
        }
    }

    private void releaseEngine() {
        if (kws != null) {
            try {
                kws.release();
            } catch (Throwable ignore) {
            }
            kws = null;
        }
    }

    // ------------------------------------------------------------------
    // 监听
    // ------------------------------------------------------------------

    private void startListening() {
        if (listening) return;
        if (System.currentTimeMillis() < suppressUntil) {
            diag("发射窗口内，跳过监听（等豆包先拿麦克风）");
            return;
        }
        if (ClickService.isInCall()) {
            diag("通话中，拒绝监听");
            return;
        }
        if (!initEngine()) return;

        AudioRecord ar = createRecord();
        if (ar == null) {
            diag("没有可用的录音源");
            updateNotification("麦克风不可用，请检查权限");
            return;
        }

        try {
            ar.startRecording();
            if (ar.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                diag("startRecording 状态异常 " + ar.getRecordingState());
                ar.release();
                return;
            }
        } catch (Throwable t) {
            diag("startRecording 异常 " + t);
            try {
                ar.release();
            } catch (Throwable ignore) {
            }
            return;
        }

        audioRecord = ar;
        listening = true;
        updateNotification("正在等待你说「豆包豆包」");
        worker = new Thread(this::loop, "kws-worker");
        worker.start();
        diag("listening started");
    }

    /**
     * 逐个尝试音频源。实测本机 VOICE_RECOGNITION 会被拒绝（status -1 / error -20），
     * 所以从 MIC 开始，而不是从 VOICE_RECOGNITION 开始。
     */
    private AudioRecord createRecord() {
        int[] sources = new int[]{
                MediaRecorder.AudioSource.MIC,
                MediaRecorder.AudioSource.DEFAULT,
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
        };
        String[] names = new String[]{"MIC", "DEFAULT", "VOICE_RECOGNITION", "VOICE_COMMUNICATION"};

        int minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        if (minBuf <= 0) minBuf = SAMPLE_RATE * 2;

        for (int i = 0; i < sources.length; i++) {
            AudioRecord ar = null;
            try {
                ar = new AudioRecord(sources[i], SAMPLE_RATE,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        minBuf * 4);
                if (ar.getState() == AudioRecord.STATE_INITIALIZED) {
                    diag("AudioRecord OK, source=" + names[i]);
                    return ar;
                }
                diag("AudioRecord 失败 source=" + names[i] + " state=" + ar.getState());
            } catch (Throwable t) {
                diag("AudioRecord 异常 source=" + names[i] + " " + t);
            }
            if (ar != null) {
                try {
                    ar.release();
                } catch (Throwable ignore) {
                }
            }
        }
        return null;
    }

    /** 只由工作线程或主线程在 loop 结束后调用；不会 join 自己 */
    private void releaseRecorder() {
        AudioRecord ar = audioRecord;
        audioRecord = null;
        if (ar == null) return;
        try {
            if (ar.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
                ar.stop();
            }
        } catch (Throwable ignore) {
        }
        try {
            ar.release();
        } catch (Throwable ignore) {
        }
        diag("mic released");
    }

    private void loop() {
        OnlineStream stream = null;
        short[] pcm = new short[1600];      // 100ms
        long lastLevelLog = 0;
        long lastDataAt = System.currentTimeMillis();
        boolean detected = false;

        try {
            stream = kws.createStream("");
            while (listening) {
                AudioRecord ar = audioRecord;
                if (ar == null) break;

                // 用非阻塞读：息屏 / HAL 被抢占时 read() 会一直阻塞，
                // 线程会永久卡死，屏幕再亮也不会恢复（在 iQOO 8 上实测过）。
                int n = ar.read(pcm, 0, pcm.length, AudioRecord.READ_NON_BLOCKING);
                if (n <= 0) {
                    long idle = System.currentTimeMillis() - lastDataAt;
                    if (idle > 15000) {
                        // 15 秒没有任何音频数据：重建录音通道
                        diag("音频 " + (idle / 1000) + " 秒无数据，重建 AudioRecord");
                        releaseRecorder();
                        audioRecord = createRecord();
                        AudioRecord fresh = audioRecord;
                        if (fresh == null) {
                            diag("重建失败，退出监听");
                            break;
                        }
                        try {
                            fresh.startRecording();
                            lastDataAt = System.currentTimeMillis();
                            diag("重建成功，恢复监听");
                        } catch (Throwable t) {
                            diag("重建后 startRecording 失败: " + t);
                            break;
                        }
                    } else {
                        try {
                            Thread.sleep(20);
                        } catch (InterruptedException ignore) {
                        }
                    }
                    continue;
                }
                lastDataAt = System.currentTimeMillis();

                long now = System.currentTimeMillis();
                if (now - lastLevelLog > 5000) {
                    lastLevelLog = now;
                    long sum = 0;
                    int peak = 0;
                    for (int i = 0; i < n; i++) {
                        int v = Math.abs(pcm[i]);
                        sum += (long) pcm[i] * pcm[i];
                        if (v > peak) peak = v;
                    }
                    diag("level rms=" + Math.round(Math.sqrt((double) sum / n)) + " peak=" + peak);
                }

                // 关键：非阻塞读返回的 n 经常小于缓冲区长度，
                // 必须只把真实的 n 个样本喂给识别引擎，
                // 否则尾部残留数据会让音频序列错乱，永远识别不出来。
                float[] chunk = new float[n];
                for (int i = 0; i < n; i++) chunk[i] = pcm[i] / 32768.0f;
                stream.acceptWaveform(chunk, SAMPLE_RATE);

                while (listening && kws.isReady(stream)) {
                    kws.decode(stream);
                }

                KeywordSpotterResult r = kws.getResult(stream);
                String keyword = (r == null) ? null : r.getKeyword();
                if (keyword != null && !keyword.isEmpty()) {
                    diag("wake word detected: " + keyword);
                    kws.reset(stream);
                    playDing();          // 立刻给反馈
                    detected = true;
                    break;
                }
            }
        } catch (Throwable t) {
            diag("loop error: " + t);
        } finally {
            if (stream != null) {
                try {
                    stream.release();
                } catch (Throwable ignore) {
                }
            }
            // 在 worker 线程自己身上释放录音，安全
            releaseRecorder();
            listening = false;
        }

        if (detected) {
            // 等音频 HAL 真正收回输入通道，再拉起豆包
            main.postDelayed(this::fireToDoubao, FIRE_DELAY_MS);
        }
    }

    private void fireToDoubao() {
        // 30 秒内禁止恢复监听，给豆包足够时间启动并抢到麦克风
        suppressUntil = System.currentTimeMillis() + FIRE_SUPPRESS_MS;
        diag("firing doubao（30 秒内不恢复监听）");
        updateNotification("已唤醒，正在打开豆包…");
        MotionService.fire(this);
    }

    /** 停止监听（供 onDestroy 等外部调用） */
    private void stopListening() {
        listening = false;
        Thread t = worker;
        worker = null;
        if (t != null && t != Thread.currentThread()) {
            try {
                t.join(800);
            } catch (InterruptedException ignore) {
            }
        }
        releaseRecorder();
    }

    // ------------------------------------------------------------------
    // 提示音
    // ------------------------------------------------------------------

    private void playDing() {
        try {
            final ToneGenerator tg = new ToneGenerator(android.media.AudioManager.STREAM_MUSIC, 90);
            tg.startTone(ToneGenerator.TONE_PROP_BEEP, 130);
            main.postDelayed(tg::release, 500);
        } catch (Throwable t) {
            diag("ding failed: " + t);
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
