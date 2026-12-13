/*
 * SPDX-FileCopyrightText: crDroid Android Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.dump;

import android.os.Debug;

import java.io.File;
import java.io.IOException;

public final class HeapDumper {

    private HeapDumper() {}

    public static boolean isValidBitmapFormat(String format) {
        return "png".equals(format) || "jpg".equals(format) || "jpeg".equals(format)
                || "webp".equals(format);
    }

    public static void dump(File out, String bitmapFormat) throws IOException {
        Runtime.getRuntime().gc();
        System.runFinalization();
        Runtime.getRuntime().gc();
        Debug.dumpHprofData(out.getAbsolutePath(), bitmapFormat);
    }
}
