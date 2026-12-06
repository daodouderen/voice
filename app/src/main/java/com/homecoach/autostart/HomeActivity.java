package com.homecoach.autostart;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 极简桌面（HOME Activity）。
 *
 * 存在的意义：360 桌面的「场景推荐」广告是启动器内部组件
 * （com.bricks.scene.SceneInsertDialogActivity），不卸载整个启动器就关不掉。
 * 而卸载启动器又会导致手机没有桌面。所以用这个零广告的极简桌面替代。
 *
 * 装好后：按 Home 键 -> 选择「回家口语教练」-> 始终
 * 确认可用后，再卸载 com.qiku.android.launcher3。
 */
public class HomeActivity extends Activity {

    private TextView tvClock;
    private TextView tvState;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final SimpleDateFormat fmt = new SimpleDateFormat("HH:mm", Locale.getDefault());

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            tvClock.setText(fmt.format(new Date()));
            handler.postDelayed(this, 10000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_home);

        tvClock = findViewById(R.id.tvClock);
        tvState = findViewById(R.id.tvState);

        findViewById(R.id.btnDoubao).setOnClickListener(v -> {
            // 复用 fire()：亮屏 + 启动豆包 + 武装点击，一键直达通话
            MotionService.fire(this);
        });

        // 结束通话：豆包的挂断按钮平时是隐藏的，这里会自动先点屏幕再点挂断
        findViewById(R.id.btnHangup).setOnClickListener(v -> ClickService.requestHangup());

        findViewById(R.id.btnSettings).setOnClickListener(v ->
                startActivity(new Intent(Settings.ACTION_SETTINGS)));

        findViewById(R.id.btnConfig).setOnClickListener(v ->
                startActivity(new Intent(this, MainActivity.class)));
    }

    @Override
    protected void onResume() {
        super.onResume();
        ClickService.ensureEnabled(this);   // 每次回桌面都检查一次
        handler.removeCallbacks(tick);
        handler.post(tick);
        refreshState();
    }

    @Override
    protected void onPause() {
        super.onPause();
        handler.removeCallbacks(tick);
    }

    private void refreshState() {
        boolean a11y = isAccessibilityEnabled();
        boolean doubao = getPackageManager().getLaunchIntentForPackage("com.larus.nova") != null;
        boolean listening = WakeWordService.isListening();

        tvState.setText(
                (a11y ? "✅ 无障碍已开启" : "❌ 无障碍未开启")
                        + "\n" + (listening ? "🎧 正在等待「豆包豆包」" : "⏸ 语音唤醒未运行")
                        + "\n" + (doubao ? "✅ 豆包已安装" : "❌ 豆包未安装"));
    }

    private boolean isAccessibilityEnabled() {
        String mine = getPackageName() + "/" + ClickService.class.getName();
        String flat = Settings.Secure.getString(getContentResolver(),
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (TextUtils.isEmpty(flat)) return false;
        return flat.contains(mine);
    }

    @Override
    public void onBackPressed() {
        // 桌面上按返回不回退，避免误退出到空白
    }

    public static Intent makeHomeIntent(Context ctx) {
        Intent i = new Intent(ctx, HomeActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        return i;
    }
}
