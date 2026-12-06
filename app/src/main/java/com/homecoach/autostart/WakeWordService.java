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
 * 状态机：
 *   IDLE(监听中) --命中「豆包豆包」--> 播放提示音 + 释放麦克风 --> 启动豆包 + 点击通话
 *   CALL(通话中) --挂断/离开通话页--> IDLE(重新监听)
 *
 * 关键：命中后必须先停掉 AudioRecord 让出麦克风，再启动豆包，
 * 否则豆包会拿到一个仍被占用的录音通道，表现为「它听不到你说话」。
 *
 * 模型目录（assets/kws/）由 CI 下载解压，仓库里只提交 keywords.txt：
 *   encoder-*.onnx / decoder-*.onnx / joiner-*.onnx / tokens.txt / keywords.txt
 * 文件名按前缀匹配，所以模型换版本也不用改代码。
 */
public class WakeWordService extends Service {

    private static final String TAG = "WakeWordService";
    private static final String CH_ID = "wake_channel";
    private static final int NOTIF_ID = 1002;

    private static final int SAMPLE_RATE = 16000;
    private static final String ASSET_DIR = "kws";

    private static volatile WakeWordService sInstance;

    private final Handler main = new Handler(Looper.getMainLooper());

    private KeywordSpotter kws;
    private AudioRecord audioRecord;
    private Thread worker;
    private volatile boolean listening = false;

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
            s.main.postDelayed(s::startListening, 1500);
        }
    }

    public static boolean isListening() {
        WakeWordService s = sInstance;
        return s != null && s.listening;
    }

    // ------------------------------------------------------------------
    // 诊断输出
    // ------------------------------------------------------------------

    /**
     * 360 OS 只放行 Warning/Error 级别的第三方日志（Log.i 会被吞掉），
     * 所以统一用 Log.w，并同时追加写入外部文件，方便 adb pull 出来看：
     *   /sdcard/Android/data/com.homecoach.autostart/files/status.txt
     */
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
    // 引擎初始化
    // ------------------------------------------------------------------

    private boolean initEngine() {
        if (kws != null) return true;
        try {
            String[] files = getAssets().list(ASSET_DIR);
            if (files == null || files.length == 0) {
                Log.e(TAG, "assets/" + ASSET_DIR + " 为空，模型没被打进 APK");
                return false;
            }

            String encoder = null, decoder = null, joiner = null, tokens = null;
            for (String f : files) {
                String n = f.toLowerCase();
                if (n.equals("tokens.txt")) tokens = f;
                else if (n.endsWith(".onnx")) {
                    if (n.contains("encoder")) encoder = f;
                    else if (n.contains("decoder")) decoder = f;
                    else if (n.contains("joiner")) joiner = f;
                }
            }
            if (encoder == null || decoder == null || joiner == null || tokens == null) {
                Log.e(TAG, "模型文件不全: enc=" + encoder + " dec=" + decoder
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
            cfg.setKeywordsScore(2.0f);      // 越大越容易触发
            cfg.setKeywordsThreshold(0.25f); // 越小越容易触发
            cfg.setMaxActivePaths(4);
            cfg.setNumTrailingBlanks(2);

            kws = new KeywordSpotter(getAssets(), cfg);
            Log.i(TAG, "engine ready: " + encoder);
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "initEngine failed", t);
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
    // 录音 + 检测循环
    // ------------------------------------------------------------------

    private void startListening() {
        if (listening) return;
        if (!initEngine()) return;

        audioRecord = createRecord();
        if (audioRecord == null) {
            Log.e(TAG, "没有可用的录音源，麦克风被拒绝");
            return;
        }

        try {
            audioRecord.startRecording();
            if (audioRecord.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                Log.e(TAG, "startRecording 后状态异常: " + audioRecord.getRecordingState());
                audioRecord.release();
                audioRecord = null;
                return;
            }
        } catch (Throwable t) {
            Log.e(TAG, "启动录音失败", t);
            return;
        }

        listening = true;
        updateNotification("正在等待你说「豆包豆包」");

        worker = new Thread(this::loop, "kws-worker");
        worker.start();
        diag("listening started");
    }

    /**
     * 逐个尝试音频源。实测本机 VOICE_RECOGNITION 会被 AudioFlinger 拒绝
     * （status: -1 / error -20），所以必须降级到 MIC / DEFAULT。
     */
    private AudioRecord createRecord() {
        int[] sources = new int[]{
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.MIC,
                MediaRecorder.AudioSource.DEFAULT,
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
        };
        String[] names = new String[]{"VOICE_RECOGNITION", "MIC", "DEFAULT", "VOICE_COMMUNICATION"};

        int minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        if (minBuf <= 0) minBuf = SAMPLE_RATE * 2;
        diag("minBufSize = " + minBuf);

        for (int i = 0; i < sources.length; i++) {
            AudioRecord ar = null;
            try {
                ar = new AudioRecord(
                        sources[i], SAMPLE_RATE,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        minBuf * 4);   // 给足缓冲，避免 underrun
                if (ar.getState() == AudioRecord.STATE_INITIALIZED) {
                    diag("AudioRecord OK, source=" + names[i]);
                    return ar;
                }
                diag("AudioRecord 失败, source=" + names[i] + " state=" + ar.getState());
            } catch (Throwable t) {
                Log.e(TAG, "AudioRecord 异常, source=" + names[i], t);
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

    private void loop() {
        OnlineStream stream = null;
        short[] pcm = new short[1600];      // 100ms
        float[] samples = new float[pcm.length];
        long lastLevelLog = 0;
        try {
            stream = kws.createStream("");
            while (listening) {
                int n = audioRecord.read(pcm, 0, pcm.length);
                if (n <= 0) continue;

                // 每 5 秒记录一次音量电平，用来确认麦克风是否真的在采集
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
                    double rms = Math.sqrt((double) sum / n);
                    diag("level rms=" + Math.round(rms) + " peak=" + peak);
                }

                for (int i = 0; i < n; i++) samples[i] = pcm[i] / 32768.0f;
                stream.acceptWaveform(samples, SAMPLE_RATE);

                while (listening && kws.isReady(stream)) {
                    kws.decode(stream);
                }

                KeywordSpotterResult r = kws.getResult(stream);
                String keyword = (r == null) ? null : r.getKeyword();
                if (keyword != null && !keyword.isEmpty()) {
                    diag("wake word detected: " + keyword);
                    kws.reset(stream);
                    onWake();
                    break;
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "loop error", t);
        } finally {
            if (stream != null) {
                try {
                    stream.release();
                } catch (Throwable ignore) {
                }
            }
        }
    }

    /** 停止监听并释放麦克风（会被 loop() 的 finally 兜底） */
    private void stopListening() {
        listening = false;
        Thread t = worker;
        worker = null;
        if (t != null) {
            try {
                t.join(600);
            } catch (InterruptedException ignore) {
            }
        }
        if (audioRecord != null) {
            try {
                if (audioRecord.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
                    audioRecord.stop();
                }
            } catch (Throwable ignore) {
            }
            try {
                audioRecord.release();
            } catch (Throwable ignore) {
            }
            audioRecord = null;
        }
        Log.i(TAG, "mic released");
    }

    // ------------------------------------------------------------------
    // 命中唤醒词
    // ------------------------------------------------------------------

    private void onWake() {
        playDing();                    // ① 立即给反馈，别让用户干等
        stopListening();               // ② 让出麦克风
        main.postDelayed(() -> MotionService.fire(this), 300);  // ③ 交给豆包
        updateNotification("已唤醒，正在打开豆包…");
    }

    /** 唤醒提示音，用系统 ToneGenerator 合成，不需要任何音频资源文件 */
    private void playDing() {
        try {
            final ToneGenerator tg = new ToneGenerator(android.media.AudioManager.STREAM_MUSIC, 90);
            tg.startTone(ToneGenerator.TONE_PROP_BEEP, 130);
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
