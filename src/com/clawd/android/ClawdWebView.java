package com.clawd.android;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Color;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/**
 * 透明 WebView 悬浮宠物渲染器
 * 加载 assets/pet.html，通过 JS 桥注入 SVG（内联 SVG 才能播放 CSS 动画）
 */
public class ClawdWebView extends WebView {

    /** 事件状态 → SVG 文件映射（对应原版 themes/clawd/theme.json 的 states） */
    public static String svgForState(String state) {
        switch (state) {
            case "thinking":   return "clawd-working-thinking.svg";
            case "working":    return "clawd-working-typing.svg";
            case "juggling":   return "clawd-headphones-groove.svg";
            case "sweeping":   return "clawd-working-sweeping.svg";
            case "error":      return "clawd-error.svg";
            case "attention":  return "clawd-happy.svg";
            case "notification": return "clawd-notification.svg";
            case "carrying":   return "clawd-working-carrying.svg";
            case "sleeping":   return "clawd-sleeping.svg";
            case "waking":     return "clawd-wake.svg";
            case "dizzy":      return "clawd-dizzy.svg";
            case "yawning":    return "clawd-idle-yawn.svg";
            case "dozing":     return "clawd-idle-doze.svg";
            case "collapsing": return "clawd-collapse-sleep.svg";
            case "roam":       return "clawd-mini-crabwalk.svg";
            // 追加：彩蛋 / 补充状态（SVG 均已在 assets/svg 内）
            case "ultrathink": return "clawd-working-ultrathink.svg";
            case "wizard":     return "clawd-working-wizard.svg";
            case "typeboss":   return "clawd-working-typing-boss.svg";
            case "coffee":     return "clawd-coffee-hand.svg";
            case "coffeeFlip": return "clawd-coffee-head-flip.svg";
            case "shy":        return "clawd-aegyo-shy.svg";
            case "lowbat":     return "clawd-idle-low-battery.svg";
            case "living":     return "clawd-idle-living.svg";
            case "collapse":   return "clawd-idle-collapse.svg";
            case "idle":
            default:           return "clawd-idle-follow.svg";
        }
    }

    private String currentSvg = null;
    private String pendingState = null;
    private boolean pageReady = false;
    private boolean destroyed = false;
    private Runnable readyListener = null;
    /** SVG 内容缓存：避免高频切状态时反复读 asset 文件 */
    private static final java.util.Map<String, String> SVG_CACHE = new java.util.HashMap<>();
    private final android.os.Handler minHandler = new android.os.Handler(
            android.os.Looper.getMainLooper());
    private String scheduledState = null;
    /** 最短展示时长：短状态太快切走会“看不清”，原版语义（ms） */
    private static final java.util.Map<String, Integer> MIN_DISPLAY_MS =
            new java.util.HashMap<>();
    static {
        MIN_DISPLAY_MS.put("thinking", 1200);
        MIN_DISPLAY_MS.put("working", 1000);
        MIN_DISPLAY_MS.put("carrying", 3000);
        MIN_DISPLAY_MS.put("attention", 3000);
        MIN_DISPLAY_MS.put("error", 4000);
        MIN_DISPLAY_MS.put("sweeping", 3000);
        MIN_DISPLAY_MS.put("notification", 2500);
        MIN_DISPLAY_MS.put("waking", 1500);
        MIN_DISPLAY_MS.put("ultrathink", 2000);
        MIN_DISPLAY_MS.put("wizard", 2500);
        MIN_DISPLAY_MS.put("typeboss", 1200);
        MIN_DISPLAY_MS.put("coffee", 2500);
        MIN_DISPLAY_MS.put("coffeeFlip", 1800);
        MIN_DISPLAY_MS.put("shy", 2000);
        MIN_DISPLAY_MS.put("lowbat", 2000);
        MIN_DISPLAY_MS.put("living", 2000);
        MIN_DISPLAY_MS.put("collapse", 1500);
    }

    /** 是否仍可复用（未被 destroy） */
    public boolean isAlive() { return !destroyed; }

    /** 页面就绪回调（可能立即触发，如果已经就绪） */
    public void setReadyListener(Runnable listener) {
        this.readyListener = listener;
        if (pageReady && listener != null) {
            post(listener);
        }
    }

    public ClawdWebView(Context context) {
        super(context);
        setup();
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void setup() {
        setBackgroundColor(Color.TRANSPARENT);
        setBackgroundResource(0);
        WebSettings s = getSettings();
        s.setJavaScriptEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);
        setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(android.webkit.WebView view, String url) {
                pageReady = true;
                // 页面就绪后补发挂起的状态
                if (pendingState != null) {
                    String p = pendingState;
                    pendingState = null;
                    setState(p);
                }
                if (readyListener != null) {
                    post(readyListener);
                }
            }
        });
        addJavascriptInterface(new Bridge(), "AndroidBridge");
        loadUrl("file:///android_asset/pet.html");
    }

    /** 页面是否已就绪（onPageFinished 触发） */
    public boolean isPageReady() { return pageReady; }

    private String pendingSwitch = null;

    /** 切换宠物状态（事件驱动）；短状态保证至少展示 MIN_DISPLAY_MS 才被覆盖。force=true 时立即切换（打断散步/点击等） */
    public void setState(String state) { setState(state, false); }

    public void setState(String state, boolean force) {
        final String file = svgForState(state);
        if (force) {
            // 强制立即切换：清空排队与最短展示计时
            scheduledState = null;
            pendingSwitch = null;
            minHandler.removeCallbacksAndMessages(null);
        }
        // 当前有个状态在最短展示期内，新状态排队，到期后自动切换
        if (scheduledState != null && !scheduledState.equals(state)) {
            pendingSwitch = state;
            return;
        }
        if (file.equals(currentSvg)) return;
        currentSvg = file;
        Integer min = MIN_DISPLAY_MS.get(state);
        if (min != null && min > 0) {
            scheduledState = state;
            minHandler.removeCallbacksAndMessages(null);
            minHandler.postDelayed(() -> {
                scheduledState = null;
                if (pendingSwitch != null) {
                    String p = pendingSwitch;
                    pendingSwitch = null;
                    setState(p);
                }
            }, min);
        }
        if (!pageReady) {
            pendingState = state; // 页面还没好，先挂着
            return;
        }
        final String f = file;
        // 睡觉时暂停所有动画（零重绘省电），其他状态恢复
        setAnimationsPaused("sleeping".equals(state));
        post(() -> loadSvgIntoPage(f));
    }

    private void loadSvgIntoPage(String file) {
        String svg = readAsset("svg/" + file);
        if (svg == null) return;
        String js = "window.renderSvg(" + quote(file) + "," + quote(svg) + ");";
        evaluateJavascript(js, null);
    }

    /** 暂停/恢复页面内所有 SVG 动画（睡觉时调用暂停，零 GPU 重绘省电） */
    public void setAnimationsPaused(boolean paused) {
        post(() -> evaluateJavascript(
                "window.setAnimationsEnabled(" + (paused ? "false" : "true") + ");", null));
    }

    private String readAsset(String path) {
        // 先查缓存（SVG 内容不变，避免高频切状态反复 IO）
        synchronized (SVG_CACHE) {
            String cached = SVG_CACHE.get(path);
            if (cached != null) return cached;
        }
        try {
            InputStream is = getContext().getAssets().open(path);
            BufferedReader r = new BufferedReader(
                    new InputStreamReader(is, StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) sb.append(line).append('\n');
            r.close();
            String svg = sb.toString();
            synchronized (SVG_CACHE) {
                SVG_CACHE.put(path, svg);
            }
            return svg;
        } catch (Exception e) {
            return null;
        }
    }

    private static String quote(String s) {
        // JS 字符串转义（只处理引号/反斜杠/换行/控制字符）
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"':  sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        return sb.append('"').toString();
    }

    private class Bridge {
        @JavascriptInterface
        public void loadSvg(String name) {
            post(() -> loadSvgIntoPage(name));
        }
    }

    @Override
    public void destroy() {
        destroyed = true;
        super.destroy();
    }
}
