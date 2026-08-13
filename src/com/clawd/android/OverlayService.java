package com.clawd.android;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.app.AlertDialog;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Locale;

/**
 * 悬浮窗服务：Clawd 螃蟹 + 状态机
 * - SYSTEM_ALERT_WINDOW 悬浮窗（透明 WebView）
 * - 内嵌状态服务器（23333）接收 OpenClaw 插件事件
 * - 触摸拦截拖拽（WebView 会消费触摸，必须在父容器 onInterceptTouchEvent 拦截）
 */
public class OverlayService extends Service {

    private static final String CHANNEL_ID = "clawd_overlay";
    private static final int NOTIF_ID = 1;
    private static final int WIN_W = 500;   // 悬浮窗宽（放大后螃蟹跟着铺满）
    private static final int WIN_H = 420;   // 悬浮窗高

    /**
     * 是否显示右上角「命中率/成本」徽章。
     * 该徽章读的是 OpenClaw 侧脚本（compute_stats.py）输出的 stats_all.json。
     * 默认路径 /sdcard/OpenClaw/clawd/stats_all.json，可通过 SharedPreferences
     * 键 stats_file 覆盖（适配 OpenClaw 安装在其他位置的用户）。
     * 面向无 OpenClaw 的普通用户时，设为 false 关闭。
     */
    private static final boolean SHOW_STATS_BADGE = true;

    /** 统计文件路径（默认 OpenClaw Android 标准位置，可被 SharedPreferences 覆盖） */
    private static final String DEFAULT_STATS_FILE = "/sdcard/OpenClaw/clawd/stats_all.json";

    /**
     * 是否启动本地状态服务器（23333 端口，接收 OpenClaw 插件推送）。
     * 纯桌宠版（无 OpenClaw）设为 false，螃蟹仅靠打字检测 + 待机池 + 点击切换。
     */
    private static final boolean ENABLE_STATE_SERVER = true;

    /** 服务运行状态（供 MainActivity 恢复按钮） */
    public static volatile boolean running = false;

    private WindowManager wm;
    private ClawdWebView petView;
    private StateServer stateServer;
    private DraggableFrameLayout overlayLayout;
    private WindowManager.LayoutParams params;
    private PlaceholderView placeholder;
    private TextView badge;
    private Handler statsHandler;
    private Runnable statsRunnable;
    /** 当前选中的统计窗口 key（10m/1h/today/3d/7d/30d） */
    private String currentWindow = "today";
    /** 窗口选项（key, 显示名） */
    private static final String[][] WINDOWS = {
            {"2m", "近2分钟"}, {"10m", "近10分钟"}, {"1h", "近1小时"}, {"today", "今天"},
            {"3d", "近3天"}, {"7d", "近7天"}, {"30d", "近30天"},
    };

    /** 待机池：idle 时随机轮换播放的动作 */
    private static final String[] IDLE_POOL = {
            "idle", "dizzy", "yawning", "dozing", "waking",
            "collapsing", "roam", "notification", "juggling", "sweeping",
    };
    /** 点击循环切换的顺序 */
    private static final String[] MANUAL_ORDER = {
            "idle", "thinking", "working", "carrying", "attention",
            "error", "sleeping", "notification", "juggling", "dizzy",
            "yawning", "dozing", "waking", "collapsing", "roam", "sweeping",
    };
    private Handler idleHandler;
    private Runnable idleRunnable;
    /** 睡觉时段：晚 22:00 至次日 06:00（含边界） */
    private static final int NIGHT_START = 22;
    private static final int NIGHT_END = 6;
    /** 睡觉概率：夜间 70%，白天 10%（其余按池子随机） */
    private static final float SLEEP_PROB_NIGHT = 0.70f;
    private static final float SLEEP_PROB_DAY = 0.10f;
    private Handler backToIdleHandler;
    private int manualIndex = 0;
    private boolean manualLocked = false;
    private final java.util.Random random = new java.util.Random();
    /** 散步动画 + 方向（+1 向右 / -1 向左，每次反向） */
    private ValueAnimator roamAnimator;
    private int roamDir = 1;
    /** 键盘检测接入：打字 → thinking，停止 → 回待机 */
    private final KeyboardDetectorService.TypingListener typingListener =
            new KeyboardDetectorService.TypingListener() {
                @Override
                public void onTyping() {
                    applyState("thinking", true);
                }

                @Override
                public void onTypingStopped() {
                    if (running && !manualLocked) {
                        applyState("idle", false);
                    }
                }
            };

    @Override
    public void onCreate() {
        super.onCreate();
        running = true;
        createChannel();
        startForeground(NOTIF_ID, buildNotification());
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        addOverlay();

        // 状态服务器：OpenClaw 插件事件 → 动画切换（纯桌宠版关掉）
        if (ENABLE_STATE_SERVER) {
            stateServer = new StateServer(state -> {
                if (petView != null) applyState(state, true);
            });
            stateServer.start();
        }

        // 键盘检测监听
        KeyboardDetectorService.listener = typingListener;

        // 初始进入待机池
        applyState("idle", true);
    }

    /** 应用状态：事件驱动（fromEvent）自动解除手动锁定 */
    private void applyState(String state, boolean fromEvent) {
        if (fromEvent) manualLocked = false;
        // 任何非散步状态切换都停下正在走的动画；打断时强制立即切（不等最短展示排队，避免"原地小跑"）
        boolean interruptingRoam = roamAnimator != null && !"roam".equals(state);
        if (!"roam".equals(state)) stopRoam();
        // 睡觉：取消"回待机"定时，且不受待机池打扰（一直睡）
        if ("sleeping".equals(state)) {
            cancelBackToIdle();
            stopIdlePool();
            if (petView != null) petView.setState(state, interruptingRoam);
            return;
        }
        if ("idle".equals(state) && !manualLocked) {
            startIdlePool();
        } else {
            stopIdlePool();
            // 工作结束态（庆祝/报错）：播几秒后自动回待机随机池
            if (fromEvent && ("attention".equals(state) || "error".equals(state))) {
                scheduleBackToIdle();
            }
        }
        if (petView != null) petView.setState(state, interruptingRoam);
    }

    private void cancelBackToIdle() {
        if (backToIdleHandler != null) {
            backToIdleHandler.removeCallbacksAndMessages(null);
        }
    }

    /** 结束态几秒后回待机池 */
    private void scheduleBackToIdle() {
        if (backToIdleHandler != null) {
            backToIdleHandler.removeCallbacksAndMessages(null);
        } else {
            backToIdleHandler = new Handler();
        }
        backToIdleHandler.postDelayed(() -> {
            if (!manualLocked && running) {
                applyState("idle", false);
            }
        }, 6000);
    }

    /** 待机随机池：idle 时每 8-15 秒随机换一个动作；抽中散步则真的横穿屏幕；夜间睡觉概率 70% */
    private void startIdlePool() {
        stopIdlePool();
        int hour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY);
        boolean isNight = hour >= NIGHT_START || hour < NIGHT_END;
        // 夜间（22:00-06:00）不跑待机池：睡就睡到底，省 WebView 重渲染，有事件才醒
        if (isNight) {
            if (petView != null) petView.setState("sleeping");
            return;
        }
        idleHandler = new Handler();
        idleRunnable = new Runnable() {
            @Override
            public void run() {
                if (idleHandler == null) return;
                String s = pickIdleAction();
                if ("roam".equals(s)) {
                    startRoam(); // 真走：走完由 onAnimationEnd 回待机池
                } else if ("sleeping".equals(s)) {
                    // 睡觉：睡 20-60 分钟再醒回待机池（来事件会立即打断）
                    if (petView != null) petView.setState("sleeping");
                    idleHandler.postDelayed(this, 20 * 60 * 1000L + random.nextInt(40 * 60 * 1000));
                } else {
                    if (petView != null) petView.setState(s);
                    // 60-120 秒再切（原 30-60 秒），减少 SVG 重渲染频率，省性能
                    idleHandler.postDelayed(this, 60 * 1000 + random.nextInt(60 * 1000));
                }
            }
        };
        idleHandler.postDelayed(idleRunnable, 60 * 1000 + random.nextInt(30 * 1000));
    }

    /** 按时间选待机动作：夜间（22:00-06:00）70% 概率睡觉，其余 30% 分给池子；白天 10% 睡觉 */
    private String pickIdleAction() {
        int hour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY);
        boolean isNight = hour >= NIGHT_START || hour < NIGHT_END;
        float sleepProb = isNight ? SLEEP_PROB_NIGHT : SLEEP_PROB_DAY;
        if (random.nextFloat() < sleepProb) {
            return "sleeping";
        }
        return IDLE_POOL[random.nextInt(IDLE_POOL.length)];
    }

    /** 散步：mini 螃蟹横穿屏幕（窗口缩小到 62%，速度约 100px/s，最短 4 秒），到头回待机池 */
    private void startRoam() {
        stopRoam();
        int screenW = getResources().getDisplayMetrics().widthPixels;
        int miniW = WIN_W;   // 散步保持窗口原尺寸，避免窗口来回缩放导致视觉跳变
        int miniH = WIN_H;
        int currentX = params.x;
        int targetX = roamDir > 0 ? screenW - WIN_W - 16 : 16;
        roamDir = -roamDir;
        int distance = Math.abs(targetX - currentX);
        if (distance < 8) {
            applyState("idle", false);
            return;
        }
        if (petView != null) petView.setState("roam");
        long duration = Math.max(4000L, distance * 10L);
        // 封顶 8 秒：避免长距离漫步长时间逐帧 updateViewLayout（耗能大户）
        duration = Math.min(duration, 8000L);
        roamAnimator = ValueAnimator.ofInt(currentX, targetX);
        roamAnimator.setDuration(duration);
        // 降低帧率到 ~30fps（默认 60fps）：散步是横移，30fps 视觉足够，updateViewLayout 次数减半
        try {
            roamAnimator.setFrameDelay(32);
        } catch (Throwable ignored) {}
        roamAnimator.addUpdateListener(a -> {
            params.x = (int) a.getAnimatedValue();
            // 保持窗口尺寸不变（散步时迷你蟹在窗口内对齐），避免大小来回跳
            try {
                wm.updateViewLayout(overlayLayout, params);
            } catch (Exception ignored) {}
        });
        roamAnimator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                roamAnimator = null;
                applyState("idle", false);
            }
            @Override
            public void onAnimationCancel(Animator animation) {
                roamAnimator = null;
            }
        });
        roamAnimator.start();
    }

    /** 恢复窗口原始尺寸 */
    private void restoreWindowSize() {
        if (params != null && overlayLayout != null) {
            params.width = WIN_W;
            params.height = WIN_H;
            try {
                wm.updateViewLayout(overlayLayout, params);
            } catch (Exception ignored) {}
        }
    }

    private void stopRoam() {
        if (roamAnimator != null) {
            roamAnimator.cancel();
            roamAnimator = null;
            restoreWindowSize();
        }
    }

    private void stopIdlePool() {
        if (idleHandler != null) {
            idleHandler.removeCallbacksAndMessages(null);
            idleHandler = null;
        }
    }

    /** 点击螃蟹：手动循环切换状态（锁定，直到新事件到来） */
    private void manualCycle() {
        manualLocked = true;
        stopIdlePool();
        boolean interruptingRoam = roamAnimator != null;
        stopRoam();
        cancelBackToIdle();
        manualIndex = (manualIndex + 1) % MANUAL_ORDER.length;
        if (petView != null) petView.setState(MANUAL_ORDER[manualIndex], interruptingRoam);
    }

    private void addOverlay() {
        overlayLayout = new DraggableFrameLayout(this);
        // 1) 原生占位螃蟹：毫秒级显示，WebView 就绪前先看到它
        placeholder = new PlaceholderView(this);
        placeholder.setLayoutParams(new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        overlayLayout.addView(placeholder);

        // 2) WebView：优先复用预热实例，就绪后隐藏占位
        petView = MainActivity.prewarmed;
        if (petView == null || !petView.isAlive()) {
            petView = new ClawdWebView(getApplicationContext());
            MainActivity.prewarmed = petView;
        }
        petView.setLayoutParams(new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        petView.setReadyListener(() -> {
            if (placeholder != null) {
                overlayLayout.removeView(placeholder);
                placeholder.release();  // 停止无限浮动动画，防内存泄漏
                placeholder = null;
            }
        });
        overlayLayout.addView(petView);

        params = new WindowManager.LayoutParams(
                WIN_W, WIN_H,
                Build.VERSION.SDK_INT >= 26
                        ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                        : WindowManager.LayoutParams.TYPE_PHONE,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.TOP | Gravity.START;
        params.x = 40;
        params.y = 220;
        wm.addView(overlayLayout, params);

        if (SHOW_STATS_BADGE) {
            addStatsBadge();
            scheduleStatsRefresh();
        }
    }

    /** 右上角命中率徽章 */
    private void addStatsBadge() {
        badge = new TextView(this);
        badge.setTextSize(11);
        badge.setTextColor(0xFFFFFFFF);
        badge.setPadding(dp(6), dp(2), dp(6), dp(2));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xCC000000);
        bg.setCornerRadius(dp(10));
        badge.setBackground(bg);
        badge.setText("命中 --");
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.START);
        // 左对齐螃蟹开头，贴近头顶（身体约从窗口 40dp 处开始），留 8dp 间隙不遮挡
        lp.topMargin = dp(20);
        lp.leftMargin = dp(8);
        overlayLayout.addView(badge, lp);

        // 点击徽章 → 弹窗选择统计时间段
        badge.setOnClickListener(v -> showStatsDialog());
    }

    /** 实际统计文件路径：SharedPreferences stats_file 优先，默认 DEFAULT_STATS_FILE */
    private String getStatsFile() {
        try {
            return getSharedPreferences("clawd", MODE_PRIVATE)
                    .getString("stats_file", DEFAULT_STATS_FILE);
        } catch (Exception e) {
            return DEFAULT_STATS_FILE;
        }
    }

    /** 点击徽章弹出时间段选择对话框（显示命中率 + 成本） */
    private void showStatsDialog() {
        // 先读一次最新数据，用于对话框展示
        String[] labels = new String[WINDOWS.length];
        int checked = 0;
        try {
            File f = new File(getStatsFile());
            String content = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
            JSONObject root = new JSONObject(content);
            JSONObject windows = root.optJSONObject("windows");
            for (int i = 0; i < WINDOWS.length; i++) {
                JSONObject w = windows != null
                        ? windows.optJSONObject(WINDOWS[i][0]) : null;
                if (WINDOWS[i][0].equals(currentWindow)) checked = i;
                if (w != null) {
                    double hit = w.optDouble("hit_rate", -1);
                    double cny = w.optDouble("cost_cny", -1);
                    String hitStr = hit >= 0 ? String.format(Locale.US, "%.1f%%", hit * 100) : "--";
                    String costStr = cny >= 0 ? String.format(Locale.US, "¥%.2f", cny) : "¥--";
                    labels[i] = String.format("%s    %s · %s", WINDOWS[i][1], hitStr, costStr);
                } else {
                    labels[i] = WINDOWS[i][1];
                }
            }
        } catch (Exception ignored) {
            for (int i = 0; i < WINDOWS.length; i++) labels[i] = WINDOWS[i][1];
        }
        AlertDialog.Builder b = new AlertDialog.Builder(this,
                android.R.style.Theme_DeviceDefault_Dialog_Alert);
        // 标题带官方今日已用 + 余额
        String title = "命中率 · 成本";
        try {
            File f = new File(getStatsFile());
            JSONObject root = new JSONObject(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
            double spend = root.optDouble("today_spend", -1);
            JSONObject balance = root.optJSONObject("balance");
            if (spend >= 0) {
                title = "今日已用 ¥" + String.format(Locale.US, "%.2f", spend);
                if (balance != null && balance.optDouble("total", -1) >= 0) {
                    title += " · 余额 ¥" + String.format(Locale.US, "%.2f", balance.optDouble("total"));
                }
                title += "  · 命中率 · 成本";
            }
        } catch (Exception ignored) {}
        b.setTitle(title);
        b.setSingleChoiceItems(labels, checked, (dialog, which) -> {
            currentWindow = WINDOWS[which][0];
            refreshStats();
            dialog.dismiss();
        });
        b.setNegativeButton("取消", null);
        AlertDialog d = b.create();
        if (Build.VERSION.SDK_INT >= 26) {
            d.getWindow().setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY);
        } else {
            d.getWindow().setType(WindowManager.LayoutParams.TYPE_PHONE);
        }
        d.show();
    }

    /** 每 10 分钟读一次 stats.json 刷新徽章（命中率/余额不需要高频刷新，降频省磁盘 IO） */
    private void scheduleStatsRefresh() {
        statsHandler = new Handler();
        statsRunnable = new Runnable() {
            @Override
            public void run() {
                refreshStats();
                if (statsHandler != null) {
                    statsHandler.postDelayed(this, 10 * 60 * 1000);
                }
            }
        };
        statsHandler.post(statsRunnable);
    }

    /** 读 OpenClaw 写的统计文件（默认 /sdcard/OpenClaw/clawd/stats_all.json，可被 SharedPreferences stats_file 覆盖） */
    private void refreshStats() {
        try {
            File f = new File(getStatsFile());
            if (!f.exists()) return;
            String content = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
            JSONObject root = new JSONObject(content);
            JSONObject win = root.optJSONObject("windows")
                    .optJSONObject(currentWindow);
            if (win == null) return;
            double hit = win.optDouble("hit_rate", -1);
            // 分模型命中率
            JSONObject pmh = win.optJSONObject("per_model_hit");
            Double fHit = null, pHit = null;
            if (pmh != null) {
                if (pmh.has("deepseek-v4-flash") && !pmh.isNull("deepseek-v4-flash"))
                    fHit = pmh.optDouble("deepseek-v4-flash");
                if (pmh.has("deepseek-v4-pro") && !pmh.isNull("deepseek-v4-pro"))
                    pHit = pmh.optDouble("deepseek-v4-pro");
            }
            // 今日已用（官方余额差值，元）
            double spend = root.optDouble("today_spend", -1);
            // 紧凑格式：不带“今天/今日”前缀，直接 F/P 命中率 + 金额
            StringBuilder sb = new StringBuilder();
            if (fHit != null) sb.append(String.format(Locale.US, "F%.1f%% ", fHit * 100));
            if (pHit != null) sb.append(String.format(Locale.US, "P%.1f%% ", pHit * 100));
            if (fHit == null && pHit == null && hit >= 0)
                sb.append(String.format(Locale.US, "%.1f%% ", hit * 100));
            if (spend >= 0) sb.append(String.format(Locale.US, "¥%.2f", spend));
            if (sb.length() == 0) sb.append("--");
            final String text = sb.toString().trim();
            if (badge != null) {
                badge.post(() -> badge.setText(text));
            }
        } catch (Exception ignored) {
            // 无授权/文件不存在 → 保持现状
        }
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    /**
     * 可拖拽容器：移动超过阈值才拦截（拖拽），否则放行给子 view（badge 点击、螃蟹点击）
     */
    private class DraggableFrameLayout extends FrameLayout {
        private float touchX = 0, touchY = 0;
        private int startX = 0, startY = 0;
        private boolean dragging = false;

        DraggableFrameLayout(Context context) {
            super(context);
        }

        @Override
        public boolean onInterceptTouchEvent(MotionEvent ev) {
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    touchX = ev.getRawX();
                    touchY = ev.getRawY();
                    startX = params.x;
                    startY = params.y;
                    dragging = false;
                    stopRoam(); // 拖拽开始先停散步
                    return false; // 不拦截，让 badge 有机会收点击
                case MotionEvent.ACTION_MOVE:
                    if (Math.abs(ev.getRawX() - touchX) > 8
                            || Math.abs(ev.getRawY() - touchY) > 8) {
                        dragging = true;
                        return true; // 超阈值 → 拖拽
                    }
                    return false;
                case MotionEvent.ACTION_UP:
                    if (!dragging && !isTouchOnBadge(ev)) {
                        manualCycle(); // 点击螃蟹（非拖拽、非徽章）→ 切换状态
                    }
                    return false;
                default:
                    return false;
            }
        }

        /** 触摸点是否落在命中率徽章上（徽章点击不切换状态） */
        private boolean isTouchOnBadge(MotionEvent ev) {
            if (badge == null) return false;
            float x = ev.getX(), y = ev.getY();
            return x >= badge.getLeft() && x <= badge.getRight()
                    && y >= badge.getTop() && y <= badge.getBottom();
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            if (!dragging) {
                return true;
            }
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_MOVE:
                    params.x = startX + (int) (ev.getRawX() - touchX);
                    params.y = startY + (int) (ev.getRawY() - touchY);
                    try {
                        wm.updateViewLayout(overlayLayout, params);
                    } catch (Exception ignored) {}
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    dragging = false;
                    return true;
            }
            return false;
        }
    }

    private void createChannel() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "Clawd",
                NotificationManager.IMPORTANCE_LOW);
        nm.createNotificationChannel(ch);
    }

    private Notification buildNotification() {
        Intent i = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, i,
                PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("Clawd")
                .setContentText("🦀 像素螃蟹在桌面上")
                .setSmallIcon(android.R.drawable.ic_menu_compass)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
    }

    @Override
    public void onDestroy() {
        running = false;
        if (KeyboardDetectorService.listener == typingListener) {
            KeyboardDetectorService.listener = null;
        }
        if (stateServer != null) stateServer.stop();
        stopIdlePool();
        stopRoam();
        if (backToIdleHandler != null) {
            backToIdleHandler.removeCallbacksAndMessages(null);
        }
        if (statsHandler != null) {
            statsHandler.removeCallbacksAndMessages(null);
            statsHandler = null;
        }
        // 不销毁 WebView：从窗口移除即可，留着下次秒开（销毁会重新冷启动）
        if (overlayLayout != null && wm != null) {
            try { wm.removeView(overlayLayout); } catch (Exception ignored) {}
        }
        overlayLayout = null;
        petView = null;
        badge = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
