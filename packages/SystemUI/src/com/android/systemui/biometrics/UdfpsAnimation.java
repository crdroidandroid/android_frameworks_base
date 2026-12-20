/**
 * Copyright (C) 2019 The Android Open Source Project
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

package com.android.systemui.biometrics;

import static android.content.Intent.ACTION_USER_SWITCHED;

import static com.android.systemui.doze.util.BurnInHelperKt.getBurnInOffset;
import static com.android.systemui.doze.util.BurnInHelperKt.getBurnInProgressOffset;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.Resources;
import android.content.res.XmlResourceParser;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.graphics.drawable.Drawable;
import android.hardware.fingerprint.FingerprintSensorPropertiesInternal;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.UserHandle;
import android.util.AttributeSet;
import android.util.DisplayUtils;
import android.util.Log;
import android.util.MathUtils;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.ImageView;
import android.graphics.Rect;

import com.android.systemui.Dependency;
import com.android.systemui.res.R;
import com.android.systemui.biometrics.AuthController;
import com.android.systemui.plugins.statusbar.StatusBarStateController;
import com.android.systemui.statusbar.policy.KeyguardStateController;

import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserException;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class UdfpsAnimation extends ImageView {

    private static final boolean DEBUG = false;
    private static final String LOG_TAG = "UdfpsAnimations";

    private boolean mShowing = false;
    private Context mContext;
    private int mAnimationSize;
    private static final String ANDROID_NS = "http://schemas.android.com/apk/res/android";
    private static final int DEFAULT_FRAME_DURATION_MS = 16;

    private static final ExecutorService sDecoder = Executors.newSingleThreadExecutor(
            r -> new Thread(r, "UdfpsAnimDecoder"));

    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private final FrameDrawable mFrameDrawable = new FrameDrawable();
    // One frame on screen, one waiting for its time and one being decoded.
    private final Bitmap[] mBuffers = new Bitmap[3];
    private Resources mFrameResources;
    private int[] mFrameIds;
    private int[] mFrameDurations;
    private boolean mOneShot;
    private long mGeneration;

    private float[] mFrameOffsets;
    private float mCycleMs;
    private long mStartTime;
    private int mQueued;
    private boolean mDecoding;
    private int mShownSlot = -1;
    private int mPendingSeq = -1;
    private int mPendingSlot = -1;
    private int mNextSeq = -1;
    private int mNextSlot = -1;

    private final WindowManager.LayoutParams mAnimParams = new WindowManager.LayoutParams();
    private WindowManager mWindowManager;

    private boolean mIsKeyguard;

    private final int mMaxBurnInOffsetX;
    private final int mMaxBurnInOffsetY;

    private final KeyguardStateController mKeyguardStateController;
    private final AuthController mAuthController;
    private final FingerprintSensorPropertiesInternal mProps;

    private boolean mAnimationAdded = false;

    private final KeyguardStateController.Callback keyguardStateCallback = new KeyguardStateController.Callback() {
        @Override
        public void onKeyguardFadingAwayChanged() {
            removeAnimation();
        }
        @Override
        public void onKeyguardGoingAwayChanged() {
            removeAnimation();
        }
    };

    private BroadcastReceiver mIntentReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            final String action = intent.getAction();
            if (Intent.ACTION_USER_SWITCHED.equals(action)) {
                updateAnimationStyle();
            }
        }
    };

    public UdfpsAnimation(Context context, WindowManager windowManager,
           FingerprintSensorPropertiesInternal props, AuthController authController) {
        super(context);
        mContext = context;
        mAuthController = authController;
        mProps = props;

        mWindowManager = windowManager;

        mKeyguardStateController = Dependency.get(KeyguardStateController.class);

        float scaleFactor = getDisplayFactor();

        mMaxBurnInOffsetX = (int) (context.getResources()
            .getDimensionPixelSize(R.dimen.udfps_burn_in_offset_x) * scaleFactor);
        mMaxBurnInOffsetY = (int) (context.getResources()
            .getDimensionPixelSize(R.dimen.udfps_burn_in_offset_y) * scaleFactor);

        mAnimationSize = mContext.getResources().getDimensionPixelSize(R.dimen.udfps_animation_size);

        mAnimParams.height = mAnimationSize;
        mAnimParams.width = mAnimationSize;

        mAnimParams.format = PixelFormat.TRANSLUCENT;
        mAnimParams.type = WindowManager.LayoutParams.TYPE_VOLUME_OVERLAY; // it must be behind Udfps icon
        mAnimParams.flags =  WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS;
        mAnimParams.gravity = Gravity.TOP | Gravity.CENTER;

        updatePosition();

        setScaleType(ImageView.ScaleType.CENTER_INSIDE);
    }

    private void addAnimation() {
        if (!mAnimationAdded) {
            IntentFilter filter = new IntentFilter(ACTION_USER_SWITCHED);
            mContext.registerReceiverAsUser(mIntentReceiver, UserHandle.ALL, filter, null, null);

            updateAnimationStyle();

            mKeyguardStateController.addCallback(keyguardStateCallback);
            mAnimationAdded = true;
        }
    }

    private void updateAnimationStyle() {
        mContext.getMainExecutor().execute(() -> {
            stopFrames();
            releaseFrames();
            setBackground(null);
            if (loadFrames()) {
                setBackground(mFrameDrawable);
            }
        });
    }

    private boolean loadFrames() {
        UdfpsThemes.Resource animation = UdfpsThemes.find(mContext,
                UdfpsThemes.CATEGORY_ANIMATION, UdfpsThemes.ANIMATION);
        if (animation == null) return false;
        Resources mApkResources = animation.getResources();
        int resId = animation.getId();
        String drawableName = mApkResources.getResourceName(resId);
        if (DEBUG) Log.i(LOG_TAG, "Updating animation style to:" + drawableName);

        ArrayList<int[]> frames = new ArrayList<>();
        boolean oneShot = false;
        try (XmlResourceParser parser = mApkResources.getXml(resId)) {
            int type;
            while ((type = parser.next()) != XmlPullParser.START_TAG
                    && type != XmlPullParser.END_DOCUMENT) {
            }
            if (type != XmlPullParser.START_TAG || !"animation-list".equals(parser.getName())) {
                Log.w(LOG_TAG, "Not an animation-list: " + drawableName);
                return false;
            }
            oneShot = parser.getAttributeBooleanValue(ANDROID_NS, "oneshot", false);
            int depth = parser.getDepth();
            while ((type = parser.next()) != XmlPullParser.END_DOCUMENT
                    && (type != XmlPullParser.END_TAG || parser.getDepth() > depth)) {
                if (type == XmlPullParser.START_TAG && "item".equals(parser.getName())) {
                    int frameId = parser.getAttributeResourceValue(ANDROID_NS, "drawable", 0);
                    int duration = parser.getAttributeIntValue(ANDROID_NS, "duration",
                            DEFAULT_FRAME_DURATION_MS);
                    if (frameId != 0) {
                        frames.add(new int[] {frameId, Math.max(duration, 1)});
                    }
                }
            }
        } catch (XmlPullParserException | IOException | Resources.NotFoundException e) {
            Log.w(LOG_TAG, "Failed to read animation: " + drawableName, e);
            return false;
        }
        if (frames.isEmpty()) return false;

        mFrameResources = mApkResources;
        mFrameIds = new int[frames.size()];
        mFrameDurations = new int[frames.size()];
        for (int i = 0; i < frames.size(); i++) {
            mFrameIds[i] = frames.get(i)[0];
            mFrameDurations[i] = frames.get(i)[1];
        }
        mOneShot = oneShot;
        return true;
    }

    public boolean isAnimationEnabled() {
        return mFrameIds != null;
    }

    private void startFrames() {
        stopFrames();
        if (mFrameIds == null) return;
        // Like AnimationDrawable, a frame stays up for at least one display frame.
        float interval = 1000f / Math.max(
                mWindowManager.getDefaultDisplay().getRefreshRate(), 1f);
        mFrameOffsets = new float[mFrameIds.length];
        float t = 0f;
        for (int i = 0; i < mFrameIds.length; i++) {
            mFrameOffsets[i] = t;
            t += Math.max(1, (float) Math.ceil(mFrameDurations[i] / interval)) * interval;
        }
        mCycleMs = t;
        mStartTime = SystemClock.uptimeMillis();
        mQueued = -1;
        decodeNext(mGeneration);
    }

    private void stopFrames() {
        mGeneration++;
        mMainHandler.removeCallbacksAndMessages(null);
        mDecoding = false;
        mShownSlot = -1;
        mPendingSeq = -1;
        mPendingSlot = -1;
        mNextSeq = -1;
        mNextSlot = -1;
        mFrameDrawable.setBitmap(null);
    }

    private void releaseFrames() {
        mFrameIds = null;
        mFrameDurations = null;
        mFrameResources = null;
        Arrays.fill(mBuffers, null);
    }

    private int freeSlot() {
        for (int i = 0; i < mBuffers.length; i++) {
            if (i != mShownSlot && i != mPendingSlot && i != mNextSlot) return i;
        }
        return -1;
    }

    // Frames are numbered across loops; a decoder that falls behind skips to the current one.
    private int seqAt(long now) {
        long elapsed = Math.max(0, now - mStartTime);
        int cycles = (int) (elapsed / mCycleMs);
        float offset = elapsed - cycles * mCycleMs;
        int index = 0;
        while (index + 1 < mFrameOffsets.length && mFrameOffsets[index + 1] <= offset) index++;
        return cycles * mFrameIds.length + index;
    }

    private long dueAt(int seq) {
        int count = mFrameIds.length;
        return mStartTime + (long) ((seq / count) * mCycleMs + mFrameOffsets[seq % count]);
    }

    private void decodeNext(long generation) {
        if (mDecoding || mFrameIds == null) return;
        int slot = freeSlot();
        if (slot < 0) return;
        int count = mFrameIds.length;
        int seq = Math.max(mQueued + 1, seqAt(SystemClock.uptimeMillis()));
        if (mOneShot && seq >= count) {
            if (mQueued >= count - 1) return;
            seq = count - 1;
        }
        mQueued = seq;
        mDecoding = true;
        final Resources res = mFrameResources;
        final int id = mFrameIds[seq % count];
        final Bitmap reuse = mBuffers[slot];
        final int frameSeq = seq;
        sDecoder.execute(() -> {
            Bitmap frame = decode(res, id, reuse);
            mMainHandler.post(() -> onDecoded(frameSeq, slot, frame, generation));
        });
    }

    private void onDecoded(int seq, int slot, Bitmap frame, long generation) {
        if (generation != mGeneration) return;
        mDecoding = false;
        if (frame == null) {
            Log.w(LOG_TAG, "Failed to decode frame " + seq % mFrameIds.length);
            return;
        }
        mBuffers[slot] = frame;
        if (mPendingSeq < 0) {
            mPendingSeq = seq;
            mPendingSlot = slot;
            scheduleShow(seq, generation);
        } else {
            mNextSeq = seq;
            mNextSlot = slot;
        }
        decodeNext(generation);
    }

    private void scheduleShow(int seq, long generation) {
        long delay = Math.max(0, dueAt(seq) - SystemClock.uptimeMillis());
        postOnAnimationDelayed(() -> showPending(seq, generation), delay);
    }

    private void showPending(int seq, long generation) {
        if (generation != mGeneration || seq != mPendingSeq) return;
        mShownSlot = mPendingSlot;
        mFrameDrawable.setBitmap(mBuffers[mShownSlot]);
        mPendingSeq = mNextSeq;
        mPendingSlot = mNextSlot;
        mNextSeq = -1;
        mNextSlot = -1;
        if (mPendingSeq >= 0) scheduleShow(mPendingSeq, generation);
        decodeNext(generation);
    }

    // Frames ship without a density qualifier; decode them at their own size, as
    // AnimationDrawable did, instead of scaling them up to the display density.
    private static Bitmap decode(Resources res, int resId, Bitmap reuse) {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inScaled = false;
        options.inMutable = true;
        options.inBitmap = reuse;
        try {
            return BitmapFactory.decodeResource(res, resId, options);
        } catch (IllegalArgumentException e) {
            options.inBitmap = null;
            return BitmapFactory.decodeResource(res, resId, options);
        }
    }

    private static final class FrameDrawable extends Drawable {
        private final Paint mPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
        private Bitmap mBitmap;

        void setBitmap(Bitmap bitmap) {
            mBitmap = bitmap;
            invalidateSelf();
        }

        @Override
        public void draw(Canvas canvas) {
            if (mBitmap != null) {
                canvas.drawBitmap(mBitmap, null, getBounds(), mPaint);
            }
        }

        @Override
        public void setAlpha(int alpha) {
            mPaint.setAlpha(alpha);
            invalidateSelf();
        }

        @Override
        public void setColorFilter(ColorFilter colorFilter) {
            mPaint.setColorFilter(colorFilter);
            invalidateSelf();
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }

    private float getDisplayFactor() {
        return DisplayUtils.getScaleFactor(mContext);
    }

    public void updatePosition() {
        Point displaySize = new Point();
        mWindowManager.getDefaultDisplay().getRealSize(displaySize);
        boolean isFullResolution = displaySize.y > 3000; 
        Point udfpsLocation = mAuthController.getUdfpsLocation();
        float scaleFactor = getDisplayFactor();
        float udfpsRadius = isFullResolution ? mAuthController.getUdfpsRadius() : mProps.getLocation().sensorRadius;
        float udfpsLocationY = isFullResolution && udfpsLocation != null ? udfpsLocation.y : mProps.getLocation().sensorLocationY;
        int animationOffset = (int) (mContext.getResources().getDimensionPixelSize(R.dimen.udfps_animation_offset) * scaleFactor);
        mAnimParams.y = (int) (udfpsLocationY * scaleFactor) - (int) (udfpsRadius * scaleFactor)
                        - (mAnimationSize / 2) + animationOffset;
        if (DEBUG) {
            Log.d(LOG_TAG, "updatePosition: displaySize=" + displaySize + 
                           ", isFullResolution=" + isFullResolution + 
                           ", udfpsLocation=" + udfpsLocation + 
                           ", udfpsRadius=" + udfpsRadius + 
                           ", scaleFactor=" + scaleFactor + 
                           ", udfpsLocationY=" + udfpsLocationY + 
                           ", animationOffset=" + animationOffset + 
                           ", mAnimParams.y=" + mAnimParams.y);
        }
    }

    public void show() {
        if (!mIsKeyguard || mFrameIds == null) {
            return;
        }

        if (mShowing && !isAttachedToWindow()) {
            mShowing = false;
        }

        if (mShowing && isAttachedToWindow()) {
            return;
        }

        try {
            if (!isAttachedToWindow()) {
                mWindowManager.addView(this, mAnimParams);
            } else {
                mWindowManager.updateViewLayout(this, mAnimParams);
            }

            mShowing = true;
            startFrames();
        } catch (RuntimeException e) {
            mShowing = false;
            Log.e(LOG_TAG, "Error adding animation window", e);
        }
    }

    public void hide() {
        try {
            stopFrames();

            if (isAttachedToWindow()) {
                mWindowManager.removeViewImmediate(this);
            }
        } catch (RuntimeException e) {
            Log.e(LOG_TAG, "Error removing animation window", e);
        }

        mShowing = false;
    }

    public void removeAnimation() {
        hide();
        Arrays.fill(mBuffers, null);
        if (mAnimationAdded) {
            mContext.unregisterReceiver(mIntentReceiver);
            mKeyguardStateController.removeCallback(keyguardStateCallback);
            mAnimationAdded = false;
        }
    }

    public void setIsKeyguard(boolean isKeyguard) {
        mIsKeyguard = isKeyguard;
        if (mIsKeyguard) {
            addAnimation();
        } else {
            removeAnimation();
        }
    }
}
