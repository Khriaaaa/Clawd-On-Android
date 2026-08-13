package com.clawd.android;

import android.accessibilityservice.AccessibilityService;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.accessibility.AccessibilityEvent;

/**
 * 键盘检测：监听全局文本输入事件（typeViewTextChanged）
 * 用户一打字 → 通知 OverlayService 切换 thinking
 * 只监听「有没有输入」，不读窗口内容（canRetrieveWindowContent=false，隐私最小）
 */
public class KeyboardDetectorService extends AccessibilityService {

    private static final long RESET_MS = 5000; // 停止打字 5 秒后恢复待机

    public interface TypingListener {
        void onTyping();
        void onTypingStopped();
    }

    /** OverlayService 注册的监听器 */
    public static volatile TypingListener listener = null;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable resetRunnable = new Runnable() {
        @Override
        public void run() {
            TypingListener l = listener;
            if (l != null) l.onTypingStopped();
        }
    };

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;
        if (event.getEventType() != AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED) return;
        // 有输入 → 通知思考状态，并重置「停止打字」计时器
        TypingListener l = listener;
        if (l != null) l.onTyping();
        handler.removeCallbacks(resetRunnable);
        handler.postDelayed(resetRunnable, RESET_MS);
    }

    @Override
    public void onInterrupt() {
        handler.removeCallbacks(resetRunnable);
    }

    @Override
    public void onServiceConnected() {
        super.onServiceConnected();
        // 服务连接后，把悬浮窗服务也带起来（如果没在跑）
        try {
            Intent i = new Intent(this, OverlayService.class);
            if (Build.VERSION.SDK_INT >= 26) {
                startForegroundService(i);
            } else {
                startService(i);
            }
        } catch (Exception ignored) {}
    }
}
