package com.clawd.android;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.Settings;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

/**
 * Clawd on Desk (Android) 主界面
 * 开关悬浮窗 + 悬浮窗权限/存储权限引导
 */
public class MainActivity extends Activity {

    /** 预热的 WebView：打开 App 时后台加载，点开启悬浮窗直接复用（避免冷启动慢） */
    public static ClawdWebView prewarmed = null;

    private Button toggleBtn;
    private boolean overlayRunning = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        buildUi();
        checkPermissions();
        prewarm();
    }

    /** 预热 WebView：创建并加载 pet.html + idle 螃蟹 */
    private void prewarm() {
        if (prewarmed == null || !prewarmed.isAlive()) {
            prewarmed = new ClawdWebView(getApplicationContext());
            prewarmed.setState("idle");
        }
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        root.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("🦀 Clawd on Desk (Android)");
        title.setTextSize(20);
        root.addView(title);

        TextView desc = new TextView(this);
        desc.setText("像素螃蟹桌宠 · 实时反映 OpenClaw 工作状态\n"
                + "思考/干活/睡觉/庆祝都由 OpenClaw 插件驱动\n"
                + "基于 rullerzhou-afk/clawd-on-desk (AGPL-3.0)");
        desc.setTextSize(13);
        desc.setPadding(0, 4, 0, 12);
        root.addView(desc);

        toggleBtn = new Button(this);
        toggleBtn.setText("▶ 开启悬浮窗");
        root.addView(toggleBtn);

        toggleBtn.setOnClickListener(v -> {
            if (overlayRunning) {
                stopService(new Intent(this, OverlayService.class));
                overlayRunning = false;
                toggleBtn.setText("▶ 开启悬浮窗");
            } else {
                ensureOverlayPermission();
                ensureStoragePermission();
                Intent i = new Intent(this, OverlayService.class);
                if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
                else startService(i);
                overlayRunning = true;
                toggleBtn.setText("⏸ 关闭悬浮窗");
                Toast.makeText(this, "Clawd 已上线 🦀", Toast.LENGTH_SHORT).show();
            }
        });

        Button a11yBtn = new Button(this);
        a11yBtn.setText("⌨ 开启键盘检测（可选）");
        root.addView(a11yBtn);
        a11yBtn.setOnClickListener(v -> {
            try {
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
                Toast.makeText(this, "在列表里找到 Clawd 并开启", Toast.LENGTH_LONG).show();
            } catch (Exception e) {
                Toast.makeText(this, "请在 设置→无障碍 里开启 Clawd", Toast.LENGTH_LONG).show();
            }
        });

        TextView tip = new TextView(this);
        tip.setText("\n使用前提：\n"
                + "1. OpenClaw 已安装 clawd-on-desk 插件\n"
                + "   （插件会把 AI 工作状态推送到本机 23333 端口）\n"
                + "2. 本应用需「悬浮窗」和「所有文件访问」权限\n"
                + "3. 「键盘检测」需要无障碍权限：\n"
                + "   只看你有没有在打字，不读你打了什么");
        tip.setTextSize(12);
        tip.setPadding(0, 12, 0, 0);
        root.addView(tip);

        setContentView(root);
    }

    private void checkPermissions() {
        if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "需要悬浮窗权限，请授权", Toast.LENGTH_LONG).show();
        }
        if (Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager()) {
            Toast.makeText(this, "需要\"所有文件访问\"权限", Toast.LENGTH_LONG).show();
        }
    }

    private void ensureOverlayPermission() {
        if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(this)) {
            Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + getPackageName()));
            startActivity(i);
        }
    }

    private void ensureStoragePermission() {
        if (Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager()) {
            try {
                Intent i = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:" + getPackageName()));
                startActivity(i);
            } catch (Exception e) {
                startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 用服务真实运行状态恢复按钮（服务被系统杀/用户手动停都会反映）
        overlayRunning = OverlayService.running;
        toggleBtn.setText(overlayRunning ? "⏸ 关闭悬浮窗" : "▶ 开启悬浮窗");
    }
}
