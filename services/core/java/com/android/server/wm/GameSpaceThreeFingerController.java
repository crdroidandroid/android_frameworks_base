/*
 * Copyright (C) 2026 crDroid Android Project
 * SPDX-License-Identifier: Apache-2.0
 */
package com.android.server.wm;

import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Message;
import android.os.Messenger;
import android.os.RemoteException;
import android.os.SystemClock;
import android.os.UserHandle;
import android.util.Slog;

import com.android.server.LocalServices;
import com.android.server.policy.WindowManagerPolicy;

import java.util.function.Consumer;

/**
 * Handler-owned, asynchronous reader of GameSpace's runtime state. Broadcasts carry no authority:
 * only responses on a per-query reply channel sent to the explicitly bound component are accepted.
 */
final class GameSpaceThreeFingerController {
    private static final String TAG = "GameSpaceThreeFinger";
    // Protocol constants must match ThreeFingerState in GameSpace.
    private static final String ACTION_CHANGED =
            "io.chaldeaprjkt.gamespace.action.THREE_FINGER_STATE_CHANGED";
    private static final ComponentName COMPONENT = new ComponentName(
            "io.chaldeaprjkt.gamespace",
            "io.chaldeaprjkt.gamespace.gamebar.ThreeFingerStateService");
    private static final int MSG_QUERY = 1;
    private static final int MSG_STATE = 2;
    private static final String KEY_SUPPRESSED = "suppressed";
    private static final String KEY_GAME_PACKAGE = "game_package";
    private static final long REFRESH_INTERVAL_MS = 250;
    private static final long QUERY_TIMEOUT_MS = 2000;
    private static final long RECONNECT_DELAY_MS = 1000;
    private static final int MAX_RETRIES = 3;

    private final Context mContext;
    private final Handler mHandler;
    private final Consumer<Boolean> mEnsureSession;
    private int mUserId;
    private String mGamePackage;
    private Connection mConnection;
    private Messenger mRemote;
    private long mRequestId;
    private long mNextQueryTime;
    private boolean mQueryPending;
    private boolean mRefreshScheduled;
    private boolean mDirty;
    private int mBindAttempts;
    private int mQueryFailures;
    private boolean mSessionNeedsRestart;
    private int mSessionChecksRemaining;
    private Runnable mQueryTimeout;
    private final Runnable mRefresh = this::queryState;
    private final Runnable mReconnect = this::connect;

    GameSpaceThreeFingerController(Context context, Handler handler,
            Consumer<Boolean> ensureSession) {
        mContext = context;
        mHandler = handler;
        mEnsureSession = ensureSession;
    }

    void start() {
        mContext.registerReceiverForAllUsers(new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (ACTION_CHANGED.equals(intent.getAction())) {
                    // Deliberately ignore sender-supplied extras and identity claims.
                    requestRefresh();
                }
            }
        }, new IntentFilter(ACTION_CHANGED), android.Manifest.permission.MANAGE_GAME_MODE,
                mHandler, Context.RECEIVER_EXPORTED);
    }

    void setSession(int userId, String gamePackage) {
        if (mUserId == userId && gamePackage != null && gamePackage.equals(mGamePackage)) {
            if (mConnection == null) {
                mBindAttempts = 0;
                connect();
            } else {
                requestRefresh();
            }
            return;
        }
        // Cancel old queries before publishing a new session/user. Late replies cannot re-enable it.
        disconnect();
        applyState(false);
        mUserId = userId;
        mGamePackage = gamePackage;
        mBindAttempts = 0;
        mQueryFailures = 0;
        mSessionNeedsRestart = false;
        applyState(false);
        if (gamePackage != null) {
            connect();
        }
    }

    private void connect() {
        if (mGamePackage == null || mConnection != null || mBindAttempts >= MAX_RETRIES) {
            return;
        }
        mHandler.removeCallbacks(mReconnect);
        mBindAttempts++;
        final Connection connection = new Connection();
        mConnection = connection;
        try {
            connection.bound = mContext.bindServiceAsUser(new Intent().setComponent(COMPONENT),
                    connection, Context.BIND_AUTO_CREATE, mHandler, UserHandle.of(mUserId));
        } catch (RuntimeException e) {
            Slog.w(TAG, "Unable to bind GameSpace state service", e);
        }
        if (!connection.bound) {
            mConnection = null;
            applyState(false);
            mHandler.postDelayed(mReconnect, RECONNECT_DELAY_MS);
        }
    }

    private void disconnect() {
        mHandler.removeCallbacks(mReconnect);
        invalidateQuery();
        final Connection connection = mConnection;
        mConnection = null;
        mRemote = null;
        if (connection != null && connection.bound) {
            mContext.unbindService(connection);
        }
    }

    private void invalidateQuery() {
        mRequestId++;
        mQueryPending = false;
        mDirty = false;
        mRefreshScheduled = false;
        mSessionChecksRemaining = 0;
        mHandler.removeCallbacks(mRefresh);
        if (mQueryTimeout != null) {
            mHandler.removeCallbacks(mQueryTimeout);
            mQueryTimeout = null;
        }
    }

    private void requestRefresh() {
        if (mGamePackage == null || mRemote == null) {
            return;
        }
        mDirty = true;
        if (mQueryPending || mRefreshScheduled) {
            return;
        }
        mRefreshScheduled = true;
        mHandler.postDelayed(mRefresh, Math.max(0, mNextQueryTime - SystemClock.uptimeMillis()));
    }

    private void queryState() {
        mRefreshScheduled = false;
        if (mRemote == null || mGamePackage == null) {
            return;
        }
        mDirty = false;
        mQueryPending = true;
        mNextQueryTime = SystemClock.uptimeMillis() + REFRESH_INTERVAL_MS;
        final Connection connection = mConnection;
        final long requestId = ++mRequestId;
        final Message request = Message.obtain(null, MSG_QUERY);
        // This private capability is delivered only to the fixed bound service, never in a
        // broadcast. A new endpoint per request also rejects replies from an old connection.
        request.replyTo = new Messenger(new Handler(mHandler.getLooper(), reply -> {
            if (connection != mConnection || requestId != mRequestId || !mQueryPending) {
                return true;
            }
            if (reply.what != MSG_STATE) {
                return true;
            }
            boolean suppressed = false;
            boolean sessionReady = false;
            try {
                final Bundle state = reply.getData();
                sessionReady = mGamePackage != null
                        && mGamePackage.equals(state.getString(KEY_GAME_PACKAGE));
                suppressed = sessionReady && state.getBoolean(KEY_SUPPRESSED, false);
            } catch (RuntimeException e) {
                Slog.w(TAG, "Invalid GameSpace state response", e);
            }
            mQueryFailures = 0;
            if (sessionReady) {
                mSessionChecksRemaining = 0;
            } else if (mSessionChecksRemaining > 0) {
                // A successful IPC returning the process's default state does not confirm
                // that SessionService handled its start intent. Check readiness separately
                // from the suppression bool (the user's preference may legitimately be off).
                if (--mSessionChecksRemaining > 0) {
                    mDirty = true;
                    mNextQueryTime = SystemClock.uptimeMillis() + RECONNECT_DELAY_MS;
                } else {
                    Slog.w(TAG, "GameSpace session was not confirmed for " + mGamePackage);
                }
            }
            applyState(suppressed);
            finishQuery();
            return true;
        }));
        mQueryTimeout = () -> {
            if (connection == mConnection && requestId == mRequestId && mQueryPending) {
                queryFailed();
            }
        };
        mHandler.postDelayed(mQueryTimeout, QUERY_TIMEOUT_MS);
        try {
            // Messenger uses oneway Binder. No blocking read of app state on a system thread.
            mRemote.send(request);
        } catch (RemoteException e) {
            queryFailed();
        }
    }

    private void queryFailed() {
        applyState(false);
        mQueryFailures++;
        if (mQueryFailures < MAX_RETRIES) {
            mDirty = true;
            mNextQueryTime = SystemClock.uptimeMillis() + RECONNECT_DELAY_MS;
        }
        finishQuery();
    }

    private void finishQuery() {
        mRequestId++;
        mQueryPending = false;
        if (mQueryTimeout != null) {
            mHandler.removeCallbacks(mQueryTimeout);
            mQueryTimeout = null;
        }
        if (mDirty) {
            requestRefresh();
        }
    }

    private void applyState(boolean suppressed) {
        final WindowManagerPolicy policy = LocalServices.getService(WindowManagerPolicy.class);
        if (policy != null) {
            policy.setGameSpaceThreeFingerSuppressed(suppressed, mUserId);
        }
    }

    private final class Connection implements ServiceConnection {
        boolean bound;
        boolean connected;

        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            if (mConnection != this || !COMPONENT.equals(name)) {
                return;
            }
            invalidateQuery();
            mRemote = new Messenger(service);
            mBindAttempts = 0;
            mQueryFailures = 0;
            // Only a replacement connection needs stop/start. Initial binding must not
            // tear down the healthy session that startOverlay has just started.
            final boolean restart = mSessionNeedsRestart || connected;
            connected = true;
            mSessionNeedsRestart = false;
            mEnsureSession.accept(restart);
            mSessionChecksRemaining = MAX_RETRIES;
            requestRefresh();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            if (mConnection != this) {
                return;
            }
            mSessionNeedsRestart = true;
            mRemote = null;
            invalidateQuery();
            applyState(false);
            // The active binding will reconnect when the app process becomes available again.
        }

        @Override
        public void onBindingDied(ComponentName name) {
            rebind();
        }

        @Override
        public void onNullBinding(ComponentName name) {
            rebind();
        }

        private void rebind() {
            if (mConnection != this) {
                return;
            }
            // Keep this across replacement Connection objects, but not across game/user exit.
            mSessionNeedsRestart |= connected;
            disconnect();
            applyState(false);
            mHandler.postDelayed(mReconnect, RECONNECT_DELAY_MS);
        }
    }
}
