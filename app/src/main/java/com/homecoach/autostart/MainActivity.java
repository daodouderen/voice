package com.homecoach.autostart;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.TextUtils;
import android.widget.TextView;

public class MainActivity extends Activity {

    private static final int REQ_CAMERA = 1001;
    private TextView tvStatus;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        tvStatus = findViewById(R.id.tvStatus);

        if (Build.VERSION.SDK_INT >= 23) {
            java.util.ArrayList<String> need = new java.util.ArrayList<>();
            if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
                need.add(Manifest.permission.CAMERA);
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
                need.add(Manifest.permission.RECORD_AUDIO);
            if (!need.isEmpty()) requestPermissions(need.toArray(new String[0]), REQ_CAMERA);
        }

        // ① 无障碍设置页
        findViewById(R.id.btnAccessibility).setOnClickListener(v ->
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));

        // ② 电池优化白名单
        findViewById(R.id.btnBattery).setOnClickListener(v -> {
            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            i.setData(Uri.parse("package:" + getPackageName()));
            startActivity(i);
        });

        // ③ 启停服务（唤醒词 + 可选摄像头）
        findViewById(R.id.btnStart).setOnClickListener(v -> {
            Intent wake = new Intent(this, WakeWordService.class);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(wake); else startService(wake);
        });
        findViewById(R.id.btnStop).setOnClickListener(v -> {
            stopService(new Intent(this, WakeWordService.class));
            stopService(new Intent(this, MotionService.class));
        });

        // 立即测试（不经过摄像头，直接走"唤醒 + 启动豆包 + 点击通话"）
        findViewById(R.id.btnTest).setOnClickListener(v -> MotionService.fire(this));
    }

    @Override
    protected void onResume() {
        super.onResume();
        ClickService.ensureEnabled(this);   // 被强杀后自动恢复无障碍
        refresh();
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] p, int[] r) {
        super.onRequestPermissionsResult(req, p, r);
        refresh();
    }

    private void refresh() {
        boolean a11y = isAccessibilityEnabled();
        boolean mic = Build.VERSION.SDK_INT < 23
                || checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
        boolean doubao = getPackageManager().getLaunchIntentForPackage("com.larus.nova") != null;

        String s = "无障碍服务：" + (a11y ? "✅ 已开启" : "❌ 未开启（必须开）")
                + "\n麦克风权限：" + (mic ? "✅ 已授权" : "❌ 未授权")
                + "\n豆包：" + (doubao ? "✅ 已安装" : "❌ 未安装")
                + "\n唤醒词监听：" + (WakeWordService.isListening() ? "✅ 等待「豆包豆包」" : "⏸ 未运行");
        tvStatus.setText(s);
    }

    private boolean isAccessibilityEnabled() {
        String mine = getPackageName() + "/" + ClickService.class.getName();
        String flat = Settings.Secure.getString(getContentResolver(),
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (TextUtils.isEmpty(flat)) return false;
        return flat.contains(mine);
    }
}
