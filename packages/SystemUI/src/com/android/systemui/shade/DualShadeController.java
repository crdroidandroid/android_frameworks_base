/*
 * Copyright (C) 2026 crDroid Android Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.systemui.shade;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.provider.Settings;
import android.util.MathUtils;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.ViewConfiguration;

import androidx.annotation.NonNull;

import com.android.app.animation.Interpolators;
import com.android.systemui.Dumpable;
import com.android.systemui.dagger.SysUISingleton;
import com.android.systemui.dump.DumpManager;
import com.android.systemui.res.R;
import com.android.systemui.tuner.TunerService;

import java.io.PrintWriter;

import javax.inject.Inject;

/**
 * Splits the unlocked shade into a notifications panel and a quick settings panel, opened from
 * either side of the status bar and switched with a horizontal swipe.
 */
@SysUISingleton
public class DualShadeController implements TunerService.Tunable, Dumpable {

    private static final String DUAL_SHADE = "system:" + Settings.System.QS_DUAL_SHADE;
    private static final String QS_SWIPE_AREA =
            "system:" + Settings.System.QS_DUAL_SHADE_SWIPE_AREA;

    private static final int MIN_QS_SWIPE_AREA = 10;
    private static final int MAX_QS_SWIPE_AREA = 50;
    private static final long SNAP_DURATION = 350;
    private static final long MIN_SNAP_DURATION = 150;
    private static final float HORIZONTAL_RATIO = 1.5f;

    public interface Callback {
        boolean canStartPanelSwipe(MotionEvent event, boolean qsPanel);

        int getPanelWidth();

        boolean isLayoutRtl();

        void onPanelSwipeStarted(MotionEvent event);

        void onProgressChanged(float progress, boolean driveQs);

        void onActiveChanged(boolean active);
    }

    private final int mDefaultQsSwipeArea;
    private final int mTouchSlop;
    private final float mMinFlingVelocity;

    private Callback mCallback;
    private boolean mEnabled;
    private boolean mAvailable;
    private int mQsSwipeArea;

    private float mProgress;
    private boolean mCanSwipe;
    private boolean mDragging;
    private int mTrackingPointer = -1;
    private float mDownX;
    private float mDownY;
    private float mDragStartX;
    private float mDragStartProgress;
    private VelocityTracker mVelocityTracker;
    private ValueAnimator mAnimator;

    @Inject
    public DualShadeController(@ShadeDisplayAware Context context, TunerService tunerService,
            DumpManager dumpManager) {
        float splitRatio = context.getResources().getFloat(
                R.dimen.config_invocationGestureSplitRatio);
        mDefaultQsSwipeArea = clampSwipeArea(Math.round((1f - splitRatio) * 100f));
        mQsSwipeArea = mDefaultQsSwipeArea;
        ViewConfiguration configuration = ViewConfiguration.get(context);
        mTouchSlop = configuration.getScaledTouchSlop();
        mMinFlingVelocity = configuration.getScaledMinimumFlingVelocity() * 4f;
        tunerService.addTunable(this, DUAL_SHADE, QS_SWIPE_AREA);
        dumpManager.registerDumpable(this);
    }

    void setCallback(Callback callback) {
        mCallback = callback;
    }

    @Override
    public void onTuningChanged(String key, String newValue) {
        if (DUAL_SHADE.equals(key)) {
            boolean wasActive = isActive();
            mEnabled = TunerService.parseIntegerSwitch(newValue, false);
            onActiveMaybeChanged(wasActive);
        } else if (QS_SWIPE_AREA.equals(key)) {
            mQsSwipeArea = clampSwipeArea(TunerService.parseInteger(newValue, mDefaultQsSwipeArea));
        }
    }

    void setAvailable(boolean available) {
        if (mAvailable == available) {
            return;
        }
        boolean wasActive = isActive();
        mAvailable = available;
        onActiveMaybeChanged(wasActive);
    }

    public boolean isActive() {
        return mEnabled && mAvailable;
    }

    public boolean isQsPanel() {
        return mProgress >= 0.5f;
    }

    public float getProgress() {
        return mProgress;
    }

    boolean isTransitioning() {
        return mDragging || mAnimator != null;
    }

    boolean isInQsSwipeArea(float x, float width, boolean rtl) {
        float area = width * mQsSwipeArea / 100f;
        return rtl ? x < area : x > width - area;
    }

    void snapToPanel(boolean qs) {
        cancelAnimator();
        endDrag();
        setProgress(qs ? 1f : 0f, false);
    }

    void animateToPanel(boolean qs) {
        if (!isActive()) {
            return;
        }
        endDrag();
        animateTo(qs ? 1f : 0f, 0f);
    }

    void reset() {
        cancelAnimator();
        endDrag();
        mCanSwipe = false;
        setProgress(0f, false);
    }

    boolean onInterceptTouchEvent(MotionEvent event) {
        if (!isActive()) {
            return false;
        }
        if (mDragging) {
            return true;
        }
        return handleIdleEvent(event);
    }

    boolean onTouchEvent(MotionEvent event) {
        if (!isActive()) {
            if (mDragging) {
                endDrag();
            }
            return false;
        }
        if (!mDragging) {
            return handleIdleEvent(event);
        }
        int action = event.getActionMasked();
        trackMovement(event);
        switch (action) {
            case MotionEvent.ACTION_POINTER_UP: {
                int upPointer = event.getPointerId(event.getActionIndex());
                if (upPointer == mTrackingPointer) {
                    int newIndex = event.getActionIndex() == 0 ? 1 : 0;
                    mTrackingPointer = event.getPointerId(newIndex);
                    mDragStartX = event.getX(newIndex);
                    mDragStartProgress = mProgress;
                }
                break;
            }
            case MotionEvent.ACTION_MOVE: {
                int index = event.findPointerIndex(mTrackingPointer);
                if (index < 0) {
                    index = 0;
                    mTrackingPointer = event.getPointerId(0);
                    mDragStartX = event.getX(0);
                    mDragStartProgress = mProgress;
                }
                setProgress(progressAt(event.getX(index)), true);
                break;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                float velocity = 0f;
                if (mVelocityTracker != null && action == MotionEvent.ACTION_UP) {
                    mVelocityTracker.computeCurrentVelocity(1000);
                    velocity = mVelocityTracker.getXVelocity(mTrackingPointer);
                }
                endDrag();
                float progressVelocity = -qsSign() * velocity;
                float target;
                if (Math.abs(velocity) > mMinFlingVelocity) {
                    target = progressVelocity > 0 ? 1f : 0f;
                } else {
                    target = mProgress >= 0.5f ? 1f : 0f;
                }
                animateTo(target, velocity);
                break;
            }
        }
        return true;
    }

    private boolean handleIdleEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                mTrackingPointer = event.getPointerId(0);
                mDownX = event.getX();
                mDownY = event.getY();
                mCanSwipe = mCallback != null && mCallback.canStartPanelSwipe(event, isQsPanel());
                return false;
            case MotionEvent.ACTION_POINTER_DOWN:
                mCanSwipe = false;
                return false;
            case MotionEvent.ACTION_MOVE:
                return mCanSwipe && maybeStartDrag(event);
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                mCanSwipe = false;
                return false;
        }
        return false;
    }

    private boolean maybeStartDrag(MotionEvent event) {
        int index = event.findPointerIndex(mTrackingPointer);
        if (index < 0) {
            return false;
        }
        float x = event.getX(index);
        float dx = x - mDownX;
        float dy = event.getY(index) - mDownY;
        float absDx = Math.abs(dx);
        float absDy = Math.abs(dy);
        if (absDx < mTouchSlop || absDx < absDy * HORIZONTAL_RATIO) {
            if (absDy > mTouchSlop) {
                mCanSwipe = false;
            }
            return false;
        }
        boolean towardsQs = dx * qsSign() < 0;
        if (mAnimator == null && towardsQs == isQsPanel()) {
            mCanSwipe = false;
            return false;
        }
        cancelAnimator();
        mCanSwipe = false;
        mDragging = true;
        mDragStartX = x;
        mDragStartProgress = mProgress;
        mVelocityTracker = VelocityTracker.obtain();
        trackMovement(event);
        mCallback.onPanelSwipeStarted(event);
        return true;
    }

    private float progressAt(float x) {
        int width = mCallback.getPanelWidth();
        if (width <= 0) {
            return mProgress;
        }
        return MathUtils.constrain(
                mDragStartProgress - qsSign() * (x - mDragStartX) / width, 0f, 1f);
    }

    private void animateTo(float target, float velocity) {
        cancelAnimator();
        float distance = Math.abs(target - mProgress);
        if (distance == 0f) {
            setProgress(target, true);
            return;
        }
        long duration = (long) (SNAP_DURATION * distance);
        int width = mCallback != null ? mCallback.getPanelWidth() : 0;
        if (width > 0 && Math.abs(velocity) > mMinFlingVelocity) {
            duration = Math.min(duration, (long) (distance * width / Math.abs(velocity) * 2000f));
        }
        ValueAnimator animator = ValueAnimator.ofFloat(mProgress, target);
        animator.setDuration(Math.max(MIN_SNAP_DURATION, duration));
        animator.setInterpolator(Interpolators.EMPHASIZED_DECELERATE);
        animator.addUpdateListener(a -> setProgress((float) a.getAnimatedValue(), true));
        animator.addListener(new AnimatorListenerAdapter() {
            private boolean mCancelled;

            @Override
            public void onAnimationCancel(Animator animation) {
                mCancelled = true;
            }

            @Override
            public void onAnimationEnd(Animator animation) {
                if (mAnimator == animation) {
                    mAnimator = null;
                }
                if (!mCancelled) {
                    setProgress(target, true);
                }
            }
        });
        mAnimator = animator;
        animator.start();
    }

    private void setProgress(float progress, boolean driveQs) {
        mProgress = progress;
        if (mCallback != null) {
            mCallback.onProgressChanged(progress, driveQs);
        }
    }

    private void onActiveMaybeChanged(boolean wasActive) {
        boolean active = isActive();
        if (active == wasActive) {
            return;
        }
        cancelAnimator();
        endDrag();
        mCanSwipe = false;
        mProgress = 0f;
        if (mCallback != null) {
            mCallback.onActiveChanged(active);
        }
    }

    private void cancelAnimator() {
        if (mAnimator != null) {
            ValueAnimator animator = mAnimator;
            mAnimator = null;
            animator.cancel();
        }
    }

    private void endDrag() {
        mDragging = false;
        if (mVelocityTracker != null) {
            mVelocityTracker.recycle();
            mVelocityTracker = null;
        }
    }

    private void trackMovement(MotionEvent event) {
        if (mVelocityTracker != null) {
            mVelocityTracker.addMovement(event);
        }
    }

    private float qsSign() {
        return mCallback != null && mCallback.isLayoutRtl() ? -1f : 1f;
    }

    private static int clampSwipeArea(int value) {
        return MathUtils.constrain(value, MIN_QS_SWIPE_AREA, MAX_QS_SWIPE_AREA);
    }

    @Override
    public void dump(@NonNull PrintWriter pw, @NonNull String[] args) {
        pw.println("DualShadeController:");
        pw.println("  enabled=" + mEnabled + " available=" + mAvailable);
        pw.println("  qsSwipeArea=" + mQsSwipeArea + " progress=" + mProgress);
        pw.println("  dragging=" + mDragging + " animating=" + (mAnimator != null));
    }
}
