package com.raghudinesht.openchat;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.View;

/**
 * Sleek 20-bar rounded audio equalizer that animates smoothly at 60fps in sync with
 * live microphone input or assistant speech cadence.
 */
public class VoiceWaveformView extends View {

    private static final int BAR_COUNT = 20;

    private final Paint barPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF barRect = new RectF();
    private final float[] barHeights = new float[BAR_COUNT];

    private VoiceCallService.State state = VoiceCallService.State.LISTENING;
    private boolean speechActive = false;
    private float targetLevel = 0f;
    private float phase = 0f;
    private boolean animating = false;
    private long lastFrameNs = 0L;

    public VoiceWaveformView(Context context) {
        this(context, null);
    }

    public VoiceWaveformView(Context context, AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public VoiceWaveformView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        barPaint.setStyle(Paint.Style.FILL);
    }

    public void setState(VoiceCallService.State newState) {
        this.state = newState == null ? VoiceCallService.State.IDLE : newState;
        if (this.state != VoiceCallService.State.LISTENING
                && this.state != VoiceCallService.State.CAPTURING) {
            this.speechActive = false;
        }
        invalidate();
    }

    public void setAmplitude(float level01, boolean speechDetected) {
        this.targetLevel = Math.max(0f, Math.min(1f, level01));
        this.speechActive = speechDetected;
    }

    public void setAnimating(boolean shouldAnimate) {
        if (this.animating == shouldAnimate) return;
        this.animating = shouldAnimate;
        lastFrameNs = 0L;
        if (shouldAnimate) postInvalidateOnAnimation();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (getVisibility() == VISIBLE) setAnimating(true);
    }

    @Override
    protected void onDetachedFromWindow() {
        setAnimating(false);
        super.onDetachedFromWindow();
    }

    @Override
    public void setVisibility(int visibility) {
        super.setVisibility(visibility);
        setAnimating(visibility == VISIBLE && isAttachedToWindow());
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        long now = System.nanoTime();
        float dt = (lastFrameNs == 0L) ? 0.016f : Math.min(0.05f, (now - lastFrameNs) / 1_000_000_000f);
        lastFrameNs = now;

        float speed = (state == VoiceCallService.State.SPEAKING) ? 4.4f
                : (state == VoiceCallService.State.TRANSCRIBING || state == VoiceCallService.State.THINKING) ? 3.2f
                : (state == VoiceCallService.State.CAPTURING) ? 3.8f : 1.5f;
        phase += dt * speed;

        int color;
        if (state == VoiceCallService.State.MUTED) {
            color = 0x55737067;
        } else if (state == VoiceCallService.State.ERROR) {
            color = 0xCCE06C65;
        } else if (state == VoiceCallService.State.CAPTURING || (state == VoiceCallService.State.LISTENING && speechActive)) {
            color = 0xEE6BBF8E;
        } else if (state == VoiceCallService.State.SPEAKING) {
            color = 0xFFD97757;
        } else if (state == VoiceCallService.State.THINKING || state == VoiceCallService.State.TRANSCRIBING) {
            color = 0xDDF0A475;
        } else {
            color = 0x99D97757;
        }
        barPaint.setColor(color);

        float gap = w * 0.018f;
        float barW = (w - gap * (BAR_COUNT - 1)) / BAR_COUNT;
        float radius = barW * 0.5f;
        float cy = h * 0.5f;
        float minBarH = Math.max(barW, h * 0.16f);

        for (int i = 0; i < BAR_COUNT; i++) {
            // Natural symmetric bell envelope so center bars dance taller like real voice apps
            float centerDist = Math.abs((i - (BAR_COUNT - 1) * 0.5f) / (BAR_COUNT * 0.5f));
            float env = 1.0f - centerDist * centerDist * 0.65f;

            float wave = 0.5f + 0.5f * (float) Math.sin(phase + i * 0.55f);
            float goal;
            if (state == VoiceCallService.State.MUTED) {
                goal = 0.14f;
            } else if (state == VoiceCallService.State.SPEAKING) {
                goal = (0.28f + 0.70f * wave) * env;
            } else if (state == VoiceCallService.State.THINKING || state == VoiceCallService.State.TRANSCRIBING) {
                float ripple = 0.5f + 0.5f * (float) Math.sin(phase * 1.1f - i * 0.48f);
                goal = (0.18f + 0.52f * ripple) * env;
            } else {
                float live = Math.max(0.14f, targetLevel * (0.65f + 0.45f * wave));
                goal = Math.min(1f, live * env + 0.06f * wave);
            }

            float speedLerp = goal > barHeights[i] ? 16f : 8f;
            barHeights[i] += (goal - barHeights[i]) * Math.min(1f, dt * speedLerp);

            float bh = Math.max(minBarH, barHeights[i] * h);
            float left = i * (barW + gap);
            barRect.set(left, cy - bh * 0.5f, left + barW, cy + bh * 0.5f);
            canvas.drawRoundRect(barRect, radius, radius, barPaint);
        }

        if (animating) {
            postInvalidateOnAnimation();
        }
    }
}
