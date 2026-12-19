/*
 * Copyright (C) 2024-2025 crDroid Android Project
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

import android.content.Context;
import android.content.res.Resources;
import android.database.ContentObserver;
import android.graphics.ColorFilter;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.Looper;
import android.os.UserHandle;
import android.provider.Settings;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.res.ResourcesCompat;

/**
 * Abstract base class for drawable displayed when the finger is not touching the
 * sensor area.
 */
public abstract class UdfpsIconDrawable extends Drawable {

    @NonNull private final Context mContext;
    private Drawable mUdfpsDrawable;

    private final ContentObserver mContentObserver = new ContentObserver(
            new Handler(Looper.getMainLooper())) {
        @Override
        public void onChange(boolean selfChange) {
            loadDrawable();
            invalidateSelf();
        }
    };

    public UdfpsIconDrawable(@NonNull Context context) {
        mContext = context;
        mContext.getContentResolver().registerContentObserver(
                Settings.Secure.getUriFor(UdfpsThemes.SETTING), false, mContentObserver,
                UserHandle.USER_ALL);
        loadDrawable();
    }

    public void destroy() {
        mContext.getContentResolver().unregisterContentObserver(mContentObserver);
    }

    @Override
    public void setAlpha(int alpha) {
        if (mUdfpsDrawable != null) {
            mUdfpsDrawable.setAlpha(alpha);
        }
        invalidateSelf();
    }

    Drawable getUdfpsDrawable() {
        return mUdfpsDrawable;
    }

    private void loadDrawable() {
        if (mUdfpsDrawable != null) {
            mUdfpsDrawable.setCallback(null);
        }
        UdfpsThemes.Resource icon = UdfpsThemes.find(mContext, UdfpsThemes.CATEGORY_ICON,
                UdfpsThemes.ICON);
        try {
            mUdfpsDrawable = icon == null ? null
                    : ResourcesCompat.getDrawable(icon.getResources(), icon.getId(), null);
        } catch (Resources.NotFoundException e) {
            mUdfpsDrawable = null;
        }
        if (mUdfpsDrawable != null) {
            mUdfpsDrawable.setBounds(getBounds());
        }
    }

    @Override
    protected void onBoundsChange(Rect bounds) {
        if (mUdfpsDrawable != null) {
            mUdfpsDrawable.setBounds(bounds);
        }
        invalidateSelf();
    }

    @Override
    public void setColorFilter(@Nullable ColorFilter colorFilter) {
        // Do not set color filter
    }

    @Override
    public int getOpacity() {
        return 0;
    }
}
