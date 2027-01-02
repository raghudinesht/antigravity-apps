package com.raghudinesht.openchat;

import android.content.Context;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;

/**
 * Smooth, Claude-style slide-out drawer with 1:1 finger tracking, velocity-aware snap,
 * full-screen swipe-right-to-open and swipe-left-to-close, tap-outside dismiss, and
 * smart conflict avoidance for horizontally scrollable code cards.
 */
public class SwipeDrawerLayout extends FrameLayout {

    public interface DrawerListener {
        void onDrawerWillOpen();
        void onDrawerOpened();
        void onDrawerClosed();
    }

    private static final float FLING_VELOCITY_DP = 280f;

    private View drawerOverlay;
    private View drawerScrim;
    private View drawerPanel;
    private DrawerListener listener;

    private final int touchSlop;
    private final float flingThresholdPx;
    private final DecelerateInterpolator interpolator = new DecelerateInterpolator(1.6f);

    private boolean isOpen = false;
    private boolean dragging = false;
    private boolean ignoreGesture = false;
    private boolean swipeEnabled = true;
    private float downX = 0f;
    private float downY = 0f;
    private float startProgress = 0f;
    private float currentProgress = 0f; // 0 = closed, 1 = open
    private VelocityTracker velocityTracker;

    public SwipeDrawerLayout(Context context) {
        this(context, null);
    }

    public SwipeDrawerLayout(Context context, AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public SwipeDrawerLayout(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        flingThresholdPx = FLING_VELOCITY_DP * getResources().getDisplayMetrics().density;
    }

    public void bindViews(View overlay, View scrim, View panel, DrawerListener listener) {
        this.drawerOverlay = overlay;
        this.drawerScrim = scrim;
        this.drawerPanel = panel;
        this.listener = listener;
        if (this.drawerScrim != null) {
            this.drawerScrim.setOnClickListener(v -> close());
        }
    }

    public void setSwipeEnabled(boolean enabled) {
        this.swipeEnabled = enabled;
    }

    public boolean isDrawerOpen() {
        return isOpen;
    }

    public void open() {
        if (drawerOverlay == null || drawerPanel == null || drawerScrim == null) return;
        boolean wasClosed = !isOpen && currentProgress <= 0.01f;
        isOpen = true;
        drawerOverlay.setVisibility(View.VISIBLE);
        if (wasClosed && listener != null) {
            listener.onDrawerWillOpen();
        }
        float width = getDrawerWidth();
        if (currentProgress <= 0f) {
            drawerPanel.setTranslationX(-width);
            drawerScrim.setAlpha(0f);
        }
        animateToProgress(1f, () -> {
            if (listener != null) listener.onDrawerOpened();
        });
    }

    public void close() {
        if (drawerOverlay == null || drawerPanel == null || drawerScrim == null) return;
        isOpen = false;
        animateToProgress(0f, () -> {
            if (!isOpen && currentProgress <= 0.001f) {
                drawerOverlay.setVisibility(View.GONE);
                if (listener != null) listener.onDrawerClosed();
            }
        });
    }

    public void toggle() {
        if (isOpen) close();
        else open();
    }

    private float getDrawerWidth() {
        if (drawerPanel != null && drawerPanel.getWidth() > 0) {
            return drawerPanel.getWidth();
        }
        return 304f * getResources().getDisplayMetrics().density;
    }

    private void applyProgress(float progress) {
        float clamped = Math.max(0f, Math.min(1f, progress));
        currentProgress = clamped;
        float width = getDrawerWidth();
        drawerOverlay.setVisibility(View.VISIBLE);
        drawerPanel.setTranslationX(-width * (1f - clamped));
        drawerScrim.setAlpha(clamped);
    }

    private void animateToProgress(float target, final Runnable endAction) {
        drawerPanel.animate().cancel();
        drawerScrim.animate().cancel();

        float width = getDrawerWidth();
        float targetTx = -width * (1f - target);
        float dist = Math.abs(target - currentProgress);
        long duration = Math.max(120L, Math.min(240L, Math.round(dist * 240f)));

        currentProgress = target;
        drawerPanel.animate()
                .translationX(targetTx)
                .setDuration(duration)
                .setInterpolator(interpolator)
                .start();

        drawerScrim.animate()
                .alpha(target)
                .setDuration(duration)
                .setInterpolator(interpolator)
                .withEndAction(endAction)
                .start();
    }

    @Override
    public boolean onInterceptTouchEvent(MotionEvent ev) {
        if (drawerOverlay == null || drawerPanel == null || drawerScrim == null) {
            return super.onInterceptTouchEvent(ev);
        }
        if (!swipeEnabled && !isOpen) {
            return false;
        }

        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = ev.getRawX();
                downY = ev.getRawY();
                dragging = false;
                startProgress = currentProgress;
                // Don't steal touches starting inside a horizontally scrollable code card when drawer is closed.
                ignoreGesture = !isOpen && isTouchInsideHorizontalScroll(this, ev.getX(), ev.getY());
                initVelocityTracker();
                velocityTracker.addMovement(ev);
                break;

            case MotionEvent.ACTION_MOVE:
                if (ignoreGesture) return false;
                if (velocityTracker != null) velocityTracker.addMovement(ev);
                float dx = ev.getRawX() - downX;
                float dy = ev.getRawY() - downY;

                // Clear horizontal intent wins over vertical scrolling.
                if (Math.abs(dx) > touchSlop && Math.abs(dx) > Math.abs(dy) * 1.25f) {
                    boolean wantOpen = !isOpen && dx > 0;
                    boolean wantClose = isOpen && dx < 0;
                    if (wantOpen || wantClose) {
                        dragging = true;
                        drawerPanel.animate().cancel();
                        drawerScrim.animate().cancel();
                        if (wantOpen && listener != null) {
                            listener.onDrawerWillOpen();
                        }
                        if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                        return true;
                    }
                }
                break;

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                dragging = false;
                ignoreGesture = false;
                recycleVelocityTracker();
                break;
        }
        return false;
    }

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        if (!dragging || drawerOverlay == null || drawerPanel == null || drawerScrim == null) {
            return super.onTouchEvent(ev);
        }

        if (velocityTracker == null) initVelocityTracker();
        velocityTracker.addMovement(ev);

        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_MOVE: {
                float dx = ev.getRawX() - downX;
                float width = getDrawerWidth();
                applyProgress(startProgress + (dx / width));
                return true;
            }

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                velocityTracker.computeCurrentVelocity(1000);
                float vx = velocityTracker.getXVelocity();
                boolean shouldOpen;
                if (vx > flingThresholdPx) {
                    shouldOpen = true;
                } else if (vx < -flingThresholdPx) {
                    shouldOpen = false;
                } else {
                    shouldOpen = currentProgress >= (isOpen ? 0.62f : 0.35f);
                }

                dragging = false;
                ignoreGesture = false;
                recycleVelocityTracker();

                if (shouldOpen) {
                    isOpen = true;
                    animateToProgress(1f, () -> {
                        if (listener != null) listener.onDrawerOpened();
                    });
                } else {
                    isOpen = false;
                    animateToProgress(0f, () -> {
                        if (!isOpen && currentProgress <= 0.001f) {
                            drawerOverlay.setVisibility(View.GONE);
                            if (listener != null) listener.onDrawerClosed();
                        }
                    });
                }
                return true;
            }
        }
        return true;
    }

    private boolean isTouchInsideHorizontalScroll(ViewGroup parent, float x, float y) {
        for (int i = parent.getChildCount() - 1; i >= 0; i--) {
            View child = parent.getChildAt(i);
            if (child.getVisibility() != View.VISIBLE || child == drawerOverlay) continue;
            float left = child.getLeft() + child.getTranslationX();
            float top = child.getTop() + child.getTranslationY();
            float right = child.getRight() + child.getTranslationX();
            float bottom = child.getBottom() + child.getTranslationY();
            if (x >= left && x <= right && y >= top && y <= bottom) {
                if (child instanceof HorizontalScrollView) {
                    HorizontalScrollView hsv = (HorizontalScrollView) child;
                    if (hsv.canScrollHorizontally(-1) || hsv.canScrollHorizontally(1)) {
                        return true;
                    }
                }
                if (child instanceof ViewGroup) {
                    if (isTouchInsideHorizontalScroll((ViewGroup) child,
                            x - left + child.getScrollX(),
                            y - top + child.getScrollY())) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private void initVelocityTracker() {
        if (velocityTracker == null) {
            velocityTracker = VelocityTracker.obtain();
        } else {
            velocityTracker.clear();
        }
    }

    private void recycleVelocityTracker() {
        if (velocityTracker != null) {
            velocityTracker.recycle();
            velocityTracker = null;
        }
    }
}
