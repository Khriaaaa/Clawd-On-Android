package com.clawd.android;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.View;
import android.view.animation.AccelerateDecelerateInterpolator;

/**
 * 原生占位螃蟹：Canvas 像素风绘制 + 上下浮动动画
 * WebView 冷启动期间立即显示（毫秒级），就绪后由 Service 移除
 */
public class PlaceholderView extends View {

    private static final int CRAB_ORANGE = 0xFFDE886D;
    private static final int CRAB_DARK = 0xFF222222;

    private final Paint bodyPaint = new Paint();
    private final Paint eyePaint = new Paint();
    private float bob = 0f;
    private ValueAnimator anim;

    public PlaceholderView(Context context) {
        super(context);
        setLayerType(LAYER_TYPE_SOFTWARE, null);
        bodyPaint.setColor(CRAB_ORANGE);
        eyePaint.setColor(CRAB_DARK);

        anim = ValueAnimator.ofFloat(0f, 1f);
        anim.setDuration(1500);
        anim.setRepeatCount(ValueAnimator.INFINITE);
        anim.setRepeatMode(ValueAnimator.REVERSE);
        anim.setInterpolator(new AccelerateDecelerateInterpolator());
        anim.addUpdateListener(a -> {
            bob = (float) a.getAnimatedValue();
            invalidate();
        });
        anim.start();
    }

    /** 释放动画：WebView 就绪移除占位时调用，防 ValueAnimator 无惧重绘泄漏 */
    public void release() {
        if (anim != null) {
            anim.cancel();
            anim.removeAllListeners();
            anim = null;
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float s = Math.min(getWidth(), getHeight()) / 22f; // 像素块尺寸（相对窗口自适应）
        float cx = getWidth() / 2f;
        float baseY = getHeight() * 0.58f + (bob - 0.5f) * 10f; // 浮动 ±5px

        // 身体：9 块宽 × 7 块高
        float bw = 9 * s, bh = 7 * s;
        float bx = cx - bw / 2f, by = baseY - bh / 2f;
        canvas.drawRect(bx, by, bx + bw, by + bh, bodyPaint);

        // 眼睛（黑）
        canvas.drawRect(bx + 2 * s, by + 2 * s, bx + 3.5f * s, by + 3.6f * s, eyePaint);
        canvas.drawRect(bx + 5.5f * s, by + 2 * s, bx + 7 * s, by + 3.6f * s, eyePaint);

        // 嘴（细线，用深色块）
        canvas.drawRect(bx + 3.5f * s, by + 5.2f * s, bx + 5.5f * s, by + 5.7f * s, eyePaint);

        // 四条腿
        for (int i = 0; i < 4; i++) {
            float lx = bx + (i * 2 + 1) * s;
            canvas.drawRect(lx, by + bh, lx + 0.9f * s, by + bh + 3 * s, bodyPaint);
        }

        // 两只钳子（左右伸出）
        canvas.drawRect(bx - 2.4f * s, by + 1.6f * s, bx - 0.3f * s, by + 2.6f * s, bodyPaint);
        canvas.drawRect(bx + bw + 0.3f * s, by + 1.6f * s, bx + bw + 2.4f * s, by + 2.6f * s, bodyPaint);
    }
}
