/*
 * SPDX-FileCopyrightText: crDroid Android Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.dump;

import android.Manifest;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.util.Log;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;

public class HeapDumpProvider extends ContentProvider {

    private static final String TAG = "HeapDumpProvider";
    private static final Object sLock = new Object();

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) {
            throw new FileNotFoundException("Heap dumps are read-only");
        }
        getContext().enforceCallingOrSelfPermission(Manifest.permission.DUMP, TAG);
        String bitmapFormat = uri.getQueryParameter("bitmaps");
        if (bitmapFormat != null && !HeapDumper.isValidBitmapFormat(bitmapFormat)) {
            throw new FileNotFoundException("Unsupported bitmap format: " + bitmapFormat);
        }
        synchronized (sLock) {
            File out = new File(getContext().getCacheDir(), "heapdump.hprof");
            try {
                HeapDumper.dump(out, bitmapFormat);
                return ParcelFileDescriptor.open(out, ParcelFileDescriptor.MODE_READ_ONLY);
            } catch (IOException | RuntimeException e) {
                Log.w(TAG, "Heap dump failed", e);
                throw new FileNotFoundException(e.toString());
            } finally {
                out.delete();
            }
        }
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs,
            String sortOrder) {
        return null;
    }

    @Override
    public String getType(Uri uri) {
        return "application/octet-stream";
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
