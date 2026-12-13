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
import android.content.pm.PackageManager;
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
import android.provider.Settings;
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
    private final Bitmap[] mBuffers = new Bitmap[2];
    private Resources mFrameResources;
    private int[] mFrameIds;
    private int[] mFrameDurations;
    private boolean mOneShot;
    private long mGeneration;

    private final WindowManager.LayoutParams mAnimParams = new WindowManager.LayoutParams();
    private WindowManager mWindowManager;

    private boolean mIsKeyguard;

    private final int mMaxBurnInOffsetX;
    private final int mMaxBurnInOffsetY;

    private static final String UDFPS_ANIMATIONS_PACKAGE = "com.crdroid.udfps.animations";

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
        int value = Settings.System.getIntForUser(mContext.getContentResolver(),
                Settings.System.UDFPS_ANIM_STYLE, 0, UserHandle.USER_CURRENT);
        mContext.getMainExecutor().execute(() -> {
            updateAnimationStyle(value);
        });
    }

    private void updateAnimationStyle(int styleIdx) {
        stopFrames();
        releaseFrames();
        setBackground(null);
        if (styleIdx != 0 && loadFrames(styleIdx)) {
            setBackground(mFrameDrawable);
        }
    }

    private boolean loadFrames(int styleIdx) {
        Resources mApkResources = null;
        try {
            mApkResources = mContext.getPackageManager().getResourcesForApplication(UDFPS_ANIMATIONS_PACKAGE);
        } catch (PackageManager.NameNotFoundException e) {
            Log.e(LOG_TAG, "Failed to load package resources", e);
            return false;
        }
        String[] mStyleNames = null;
        if (mApkResources != null) {
            int res = mApkResources.getIdentifier("udfps_animation_styles",
                    "array", UDFPS_ANIMATIONS_PACKAGE);
            if (res == 0) return false;
            mStyleNames = mApkResources.getStringArray(res);
        }
        if (mStyleNames == null || styleIdx >= mStyleNames.length) {
            return false;
        }
        String drawableName = mStyleNames[styleIdx];
        if (DEBUG) Log.i(LOG_TAG, "Updating animation style to:" + drawableName);
        int resId = mApkResources.getIdentifier(drawableName, "drawable", UDFPS_ANIMATIONS_PACKAGE);
        if (DEBUG) Log.i(LOG_TAG, "Got resource id: "+ resId +" from package");
        if (resId == 0) return false;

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
        long generation = mGeneration;
        decodeFrame(0, 0, generation, SystemClock.uptimeMillis());
    }

    private void stopFrames() {
        mGeneration++;
        mMainHandler.removeCallbacksAndMessages(null);
        mFrameDrawable.setBitmap(null);
    }

    private void releaseFrames() {
        mFrameIds = null;
        mFrameDurations = null;
        mFrameResources = null;
        mBuffers[0] = null;
        mBuffers[1] = null;
    }

    private void decodeFrame(int index, int slot, long generation, long dueAt) {
        final Resources res = mFrameResources;
        final int[] ids = mFrameIds;
        if (res == null || ids == null) return;
        final Bitmap reuse = mBuffers[slot];
        sDecoder.execute(() -> {
            Bitmap frame = decode(res, ids[index], reuse);
            if (frame == null) return;
            mMainHandler.postAtTime(() -> showFrame(index, slot, frame, generation), dueAt);
        });
    }

    private void showFrame(int index, int slot, Bitmap frame, long generation) {
        if (generation != mGeneration || mFrameIds == null) return;
        mBuffers[slot] = frame;
        mFrameDrawable.setBitmap(frame);
        int next = index + 1;
        if (next >= mFrameIds.length) {
            if (mOneShot) return;
            next = 0;
        }
        decodeFrame(next, 1 - slot, generation,
                SystemClock.uptimeMillis() + mFrameDurations[index]);
    }

    private static Bitmap decode(Resources res, int resId, Bitmap reuse) {
        BitmapFactory.Options options = new BitmapFactory.Options();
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
        mBuffers[0] = null;
        mBuffers[1] = null;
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
