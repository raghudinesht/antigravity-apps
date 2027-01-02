package com.raghudinesht.openchat;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.SweepGradient;
import android.util.AttributeSet;
import android.view.View;

/**
 * Fluid, GPU-accelerated ambient voice orb inspired by top-tier conversational AI apps.
 * Renders layered warm terracotta/coral/amber harmonic halos, orbiting shimmer arcs while
 * thinking/transcribing, and expressive organic pulsing during speech — zero external libraries.
 */
public class VoiceOrbView extends View {

    private final Paint corePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint haloPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint arcPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint innerHighlightPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF arcBounds = new RectF();

    private VoiceCallService.State state = VoiceCallService.State.LISTENING;
    private boolean speechActive = false;
    private float targetLevel = 0f;
    private float smoothLevel = 0f;
    private float phase = 0f;
    private boolean animating = false;
    private long lastFrameNs = 0L;

    public VoiceOrbView(Context context) {
        this(context, null);
    }

    public VoiceOrbView(Context context, AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public VoiceOrbView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        ringPaint.setStyle(Paint.Style.STROKE);
        arcPaint.setStyle(Paint.Style.STROKE);
        arcPaint.setStrokeCap(Paint.Cap.ROUND);
    }

    public void setState(VoiceCallService.State newState) {
        if (this.state != newState) {
            this.state = newState == null ? VoiceCallService.State.IDLE : newState;
            if (this.state != VoiceCallService.State.LISTENING
                    && this.state != VoiceCallService.State.CAPTURING) {
                this.speechActive = false;
            }
            invalidate();
        }
    }

    public void setAmplitude(float level01, boolean speechDetected) {
        this.targetLevel = Math.max(0f, Math.min(1f, level01));
        this.speechActive = speechDetected;
    }

    public void setAnimating(boolean shouldAnimate) {
        if (this.animating == shouldAnimate) return;
        this.animating = shouldAnimate;
        lastFrameNs = 0L;
        if (shouldAnimate) {
            postInvalidateOnAnimation();
        }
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

        // Smooth liquid attack/release interpolation
        float attack = targetLevel > smoothLevel ? 14f : 6f;
        smoothLevel += (targetLevel - smoothLevel) * Math.min(1f, dt * attack);

        float speed;
        switch (state) {
            case SPEAKING: speed = 2.8f; break;
            case CAPTURING: speed = 2.4f; break;
            case TRANSCRIBING: speed = 3.2f; break;
            case THINKING: speed = 1.9f; break;
            case MUTED:
            case ERROR: speed = 0.5f; break;
            default: speed = 1.15f; break;
        }
        phase += dt * speed;

        float cx = w * 0.5f;
        float cy = h * 0.5f;
        float maxR = Math.min(w, h) * 0.48f;

        // Color palette per voice state
        int cCoreStart, cCoreMid, cCoreEnd, cHalo, cRing;
        if (state == VoiceCallService.State.MUTED) {
            cCoreStart = 0xFF474540;
            cCoreMid = 0xFF32312D;
            cCoreEnd = 0xFF21201D;
            cHalo = 0x22737067;
            cRing = 0x44737067;
        } else if (state == VoiceCallService.State.ERROR) {
            cCoreStart = 0xFFF08A82;
            cCoreMid = 0xFFC95A52;
            cCoreEnd = 0xFF4A201E;
            cHalo = 0x38E06C65;
            cRing = 0x80E06C65;
        } else if (state == VoiceCallService.State.CAPTURING || (state == VoiceCallService.State.LISTENING && speechActive)) {
            cCoreStart = 0xFFFFBA99;
            cCoreMid = 0xFFE27B58;
            cCoreEnd = 0xFF6B3221;
            cHalo = 0x506BBF8E;
            cRing = 0xAA6BBF8E;
        } else if (state == VoiceCallService.State.SPEAKING) {
            cCoreStart = 0xFFFFC9A6;
            cCoreMid = 0xFFDF7A56;
            cCoreEnd = 0xFF7D3422;
            cHalo = 0x58D97757;
            cRing = 0xBBD97757;
        } else if (state == VoiceCallService.State.THINKING || state == VoiceCallService.State.TRANSCRIBING) {
            cCoreStart = 0xFFF3B58E;
            cCoreMid = 0xFFD97757;
            cCoreEnd = 0xFF4A271C;
            cHalo = 0x40F0A475;
            cRing = 0xAAF0A475;
        } else {
            // Calm warm listening orb
            cCoreStart = 0xFFF2AA8A;
            cCoreMid = 0xFFD97757;
            cCoreEnd = 0xFF56291D;
            cHalo = 0x3AD97757;
            cRing = 0x66D97757;
        }

        // Compute organic breathing + voice energy
        float energy = smoothLevel;
        if (state == VoiceCallService.State.SPEAKING) {
            float synthWave = 0.28f + 0.20f * (float) Math.sin(phase * 2.1f)
                    + 0.14f * (float) Math.sin(phase * 3.7f + 1.1f);
            energy = Math.max(energy, synthWave);
        } else if (state == VoiceCallService.State.THINKING || state == VoiceCallService.State.TRANSCRIBING) {
            energy = 0.16f + 0.12f * (float) Math.sin(phase * 1.6f);
        } else if (state == VoiceCallService.State.LISTENING) {
            energy = Math.max(energy, 0.06f + 0.045f * (float) Math.sin(phase));
        }

        // Outer soft ambient glow
        float haloR = maxR * (0.86f + energy * 0.20f);
        haloPaint.setShader(new RadialGradient(cx, cy, haloR,
                new int[]{cHalo, Color.TRANSPARENT}, new float[]{0.2f, 1.0f}, Shader.TileMode.CLAMP));
        canvas.drawCircle(cx, cy, haloR, haloPaint);

        // Two delicate harmonic expanding rings
        float strokeBase = Math.max(1.8f, maxR * 0.025f);
        ringPaint.setStrokeWidth(strokeBase);
        for (int i = 0; i < 2; i++) {
            float rMod = (float) Math.sin(phase * 0.9f + i * 1.9f) * 0.045f;
            float rr = maxR * (0.64f + i * 0.14f + energy * (0.14f + i * 0.06f) + rMod);
            int alpha = (int) ((i == 0 ? 150 : 82) * Math.min(1f, 0.45f + energy * 1.2f));
            ringPaint.setColor((cRing & 0x00FFFFFF) | (alpha << 24));
            canvas.drawCircle(cx, cy, Math.min(maxR * 0.98f, rr), ringPaint);
        }

        // Orbiting comet arcs during THINKING / TRANSCRIBING
        if (state == VoiceCallService.State.THINKING || state == VoiceCallService.State.TRANSCRIBING) {
            float arcR = maxR * 0.72f;
            arcBounds.set(cx - arcR, cy - arcR, cx + arcR, cy + arcR);
            arcPaint.setStrokeWidth(strokeBase * 1.9f);
            float startDeg = (float) Math.toDegrees(phase * 1.35f) % 360f;
            arcPaint.setShader(new SweepGradient(cx, cy,
                    new int[]{Color.TRANSPARENT, cRing, 0xFFFFD3B8, Color.TRANSPARENT},
                    new float[]{0f, 0.25f, 0.4f, 0.55f}));
            canvas.save();
            canvas.rotate(startDeg, cx, cy);
            canvas.drawArc(arcBounds, 0f, 130f, false, arcPaint);
            canvas.rotate(180f, cx, cy);
            canvas.drawArc(arcBounds, 0f, 90f, false, arcPaint);
            canvas.restore();
            arcPaint.setShader(null);
        }

        // Core luminous sphere (slightly off-center specular highlight for tactile 3D depth)
        float coreR = maxR * (0.48f + energy * 0.13f);
        float driftX = (float) Math.sin(phase * 0.7f) * coreR * 0.08f;
        float driftY = (float) Math.cos(phase * 0.55f) * coreR * 0.08f;
        corePaint.setShader(new RadialGradient(
                cx - coreR * 0.24f + driftX,
                cy - coreR * 0.28f + driftY,
                coreR * 1.25f,
                new int[]{cCoreStart, cCoreMid, cCoreEnd},
                new float[]{0f, 0.56f, 1f},
                Shader.TileMode.CLAMP));
        canvas.drawCircle(cx, cy, coreR, corePaint);

        // Soft glossy inner highlight
        innerHighlightPaint.setShader(new RadialGradient(
                cx - coreR * 0.30f,
                cy - coreR * 0.32f,
                coreR * 0.55f,
                new int[]{0x55FFF5EE, Color.TRANSPARENT},
                new float[]{0f, 1f},
                Shader.TileMode.CLAMP));
        canvas.drawCircle(cx - coreR * 0.16f, cy - coreR * 0.18f, coreR * 0.55f, innerHighlightPaint);

        if (animating) {
            postInvalidateOnAnimation();
        }
    }
}
