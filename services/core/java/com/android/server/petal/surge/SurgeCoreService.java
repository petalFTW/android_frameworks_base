/*
 * Copyright (C) 2026 The petalOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.server.petal.surge;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.ContentObserver;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.os.PowerManager;
import android.os.PowerManagerInternal;
import android.os.Process;
import android.os.SystemClock;
import android.os.UserHandle;
import android.provider.Settings;
import android.util.Slog;

import com.android.server.LocalServices;
import com.android.server.ServiceThread;
import com.android.server.SystemService;

/**
 * petalOS Surge Core. Scene based boosts: a scene grabs a lease with a level + duration,
 * the highest live lease wins, baseline comes back once nothing needs it.
 * Runtime only - nothing here survives a reboot, so worst case is always "reboot fixes it".
 * @hide
 */
public final class SurgeCoreService extends SystemService {
    private static final String TAG = "PetalSurgeCore";

    static final String KEY_ENABLED = "petal_surge_core_enabled";
    static final String KEY_LIGHT_FLOOR = "petal_surge_core_light_floor";
    static final String KEY_STATUS = "petal_surge_core_status";

    // scene ids
    static final int SCENE_LAUNCH_COLD = 0;
    static final int SCENE_LAUNCH_WARM = 1;
    static final int SCENE_UNLOCK = 2;
    static final int SCENE_WAKE = 3;
    static final int SCENE_ROTATION = 4;
    static final int SCENE_FLING = 5;
    static final int SCENE_INPUT = 6;
    static final int SCENE_VOLUME = 7;
    private static final int SCENES = 8;

    static final long INPUT_WINDOW_MS = 800;
    // ms per scene, nothing ever runs past these. same order as the ids
    private static final long[] DURATION = {1200, 800, 800, 600, 800, 600, INPUT_WINDOW_MS, 600};
    private static final int[] LEVEL = {
        SurgeTuner.LEVEL_HEAVY, SurgeTuner.LEVEL_HEAVY, SurgeTuner.LEVEL_HEAVY,
        SurgeTuner.LEVEL_HEAVY, SurgeTuner.LEVEL_HEAVY, SurgeTuner.LEVEL_LIGHT,
        SurgeTuner.LEVEL_LIGHT, SurgeTuner.LEVEL_LIGHT,
    };

    private static final long ACTIVATE_DELAY_MS = 30_000;
    private static final long STABLE_AFTER_MS = 180_000;
    private static final long SWEEP_MS = 60_000;
    private static final long REFRESH_MS = 250;
    private static final long REFRESH_WINDOW_MS = 1500;
    private static final long COLD_MATCH_MS = 3000;
    private static final int MAX_ERRORS = 5;

    private static final int MSG_RECONCILE = 1;
    private static final int MSG_SWEEP = 2;
    private static final int MSG_REFRESH = 3;

    private final long[] mExpiry = new long[SCENES];
    private Handler mHandler;
    private SurgeGuard mGuard;
    private SurgeTopology mTopo;
    private SurgeTuner mTuner;
    private SurgeThreads mThreads;
    private PowerManagerInternal mPower;
    private volatile boolean mLive;
    private boolean mActivated;
    private boolean mObserving;
    private SurgeRefresh mRefresh;
    private boolean mLightFloor;
    private boolean mThermalOk = true;
    private boolean mEnabled = true;
    private int mApplied = SurgeTuner.LEVEL_NONE;
    private int mErrors;
    private int mTopPid = -1;
    private long mTopSince;
    private int mColdUid = -1;
    private long mColdAt;
    private int mStartedUid = -1;
    private int mStartedPid = -1;
    private long mStartedAt;

    public SurgeCoreService(Context context) {
        super(context);
    }

    @Override
    public void onStart() {
        try {
            mGuard = new SurgeGuard();
            mGuard.onStart();
            ServiceThread thread = new ServiceThread(TAG, Process.THREAD_PRIORITY_DISPLAY, false);
            thread.start();
            mHandler = new SafeHandler(thread.getLooper());
            SurgeHooks.sCore = this;
        } catch (Throwable t) {
            Slog.e(TAG, "couldnt even start, staying dead", t);
            mHandler = null;
        }
    }

    @Override
    public void onBootPhase(int phase) {
        // SystemServiceManager rethrows from here = dead system_server, so nothing escapes
        try {
            if (phase != PHASE_BOOT_COMPLETED || mHandler == null || mGuard == null) return;
            // let boot settle before touching a single knob
            mHandler.postDelayed(this::activate, ACTIVATE_DELAY_MS);
            mHandler.postDelayed(() -> mGuard.onStable(), STABLE_AFTER_MS);
        } catch (Throwable t) {
            Slog.e(TAG, "boot phase hookup failed, staying off", t);
        }
    }

    boolean isLive() {
        return mLive;
    }

    // ---- posts from SurgeHooks, any thread ----

    void postScene(int scene) {
        Handler h = mHandler;
        if (h != null) h.post(() -> acquire(scene));
    }

    void postLaunch(int uid, int pid, boolean cold) {
        Handler h = mHandler;
        if (h != null) h.post(() -> onLaunch(uid, pid, cold));
    }

    void postProcessStarted(int pid, int uid) {
        Handler h = mHandler;
        if (h != null) h.post(() -> onProcessStarted(pid, uid));
    }

    // ---- everything below runs on our own thread ----

    private void activate() {
        Context ctx = getContext();
        // refresh caps don't care about the boost engine, run them even if surge is off/tripped
        if (mRefresh == null) {
            try {
                mRefresh = new SurgeRefresh(ctx, mHandler);
                mRefresh.start();
            } catch (Throwable t) {
                Slog.e(TAG, "refresh caps failed to start, stock denylist only", t);
                com.android.server.wm.PetalRefreshPolicy.clear();
            }
        }
        if (mGuard.tripped()) {
            // need the real switch state or "turn it back on" never registers
            mEnabled = Settings.System.getIntForUser(ctx.getContentResolver(), KEY_ENABLED, 1,
                    UserHandle.USER_SYSTEM) != 0;
            status("tripped");
            observeSettings(ctx);
            return;
        }
        mTopo = SurgeTopology.probe();
        if (!mTopo.valid) {
            Slog.w(TAG, "topology looks weird (" + mTopo + "), not touching anything");
            status("unsupported");
            return;
        }
        mTuner = new SurgeTuner(mTopo);
        mTuner.capture();
        mThreads = new SurgeThreads(mTopo);
        mPower = LocalServices.getService(PowerManagerInternal.class);
        observeSettings(ctx);

        IntentFilter f = new IntentFilter(Intent.ACTION_SCREEN_OFF);
        ctx.registerReceiver(new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                dropAll();
                mTuner.sweep();
            }
        }, f, null, mHandler);

        PowerManager pm = ctx.getSystemService(PowerManager.class);
        if (pm != null) {
            // saver on = user wants battery, not snappy. launches still pin, nothing else
            mSaver = pm.isPowerSaveMode();
            ctx.registerReceiver(new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent i) {
                    mSaver = pm.isPowerSaveMode();
                }
            }, new IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED), null, mHandler);
            // warm phone = no freq floors, never fight thermal
            pm.addThermalStatusListener(mHandler::post,
                    status -> mThermalOk = status < PowerManager.THERMAL_STATUS_MODERATE);
        }
        mActivated = true;
        readSettings();
        Slog.i(TAG, "surge core up: " + mTopo + " pin=" + mThreads.canPin());
    }

    private void observeSettings(Context ctx) {
        if (mObserving) return;
        mObserving = true;
        ContentObserver obs = new ContentObserver(mHandler) {
            @Override public void onChange(boolean self) {
                readSettings();
            }
        };
        // same table hub writes everything else to
        ctx.getContentResolver().registerContentObserver(
                Settings.System.getUriFor(KEY_ENABLED), false, obs, UserHandle.USER_SYSTEM);
        ctx.getContentResolver().registerContentObserver(
                Settings.System.getUriFor(KEY_LIGHT_FLOOR), false, obs, UserHandle.USER_SYSTEM);
    }

    private void readSettings() {
        Context ctx = getContext();
        boolean enabled = Settings.System.getIntForUser(ctx.getContentResolver(), KEY_ENABLED, 1,
                UserHandle.USER_SYSTEM) != 0;
        boolean wasEnabled = mEnabled;
        mEnabled = enabled;
        // flipping it back on in hub is how you clear a trip
        if (mGuard.tripped()) {
            if (enabled && !wasEnabled) {
                mGuard.clear();
                mHandler.post(this::activate);
            } else {
                status("tripped");
            }
            return;
        }
        if (!mActivated) return;
        mLightFloor = Settings.System.getIntForUser(ctx.getContentResolver(), KEY_LIGHT_FLOOR, 0,
                UserHandle.USER_SYSTEM) != 0;
        mLive = enabled && mErrors < MAX_ERRORS;
        if (!mLive) dropAll();
        status(mLive ? "active" : (mErrors >= MAX_ERRORS ? "errors" : "off"));
    }

    private void onLaunch(int uid, int pid, boolean cold) {
        if (!mLive) return;
        // process record can exist before it has a pid, that's still a cold start.
        // treating it as warm boosted whatever app was on top before
        if (pid <= 0) cold = true;
        long now = SystemClock.uptimeMillis();
        if (cold) {
            mColdUid = uid;
            mColdAt = now;
            // process can beat the launch callback, check the last start we saw
            if (uid == mStartedUid && now - mStartedAt < COLD_MATCH_MS) setTop(mStartedPid, now);
            Runnable freezer = SurgeHooks.freezer();
            if (freezer != null) freezer.run();
        } else if (pid > 0) {
            setTop(pid, now);
        }
        acquire(cold ? SCENE_LAUNCH_COLD : SCENE_LAUNCH_WARM);
    }

    private void onProcessStarted(int pid, int uid) {
        if (!mLive) return;
        long now = SystemClock.uptimeMillis();
        mStartedUid = uid;
        mStartedPid = pid;
        mStartedAt = now;
        if (uid == mColdUid && now - mColdAt < COLD_MATCH_MS) {
            setTop(pid, now);
            reconcile();
        }
    }

    private void setTop(int pid, long now) {
        if (pid == mTopPid) return;
        mTopPid = pid;
        mTopSince = now;
    }

    private volatile boolean mSaver;

    private void acquire(int scene) {
        if (!mLive || scene < 0 || scene >= SCENES) return;
        // touch/fling boosts on saver just burn juice for nothing
        if (mSaver && LEVEL[scene] != SurgeTuner.LEVEL_HEAVY) return;
        long until = SystemClock.uptimeMillis() + DURATION[scene];
        if (until > mExpiry[scene]) mExpiry[scene] = until;
        // clocks are the hal's job, it takes + drops its own locks cleanly. warm phone = skip
        boolean wantsClocks = LEVEL[scene] == SurgeTuner.LEVEL_HEAVY || mLightFloor;
        if (wantsClocks && mThermalOk && !mSaver && mPower != null) {
            mPower.setPowerBoost(PowerManagerInternal.BOOST_INTERACTION, (int) DURATION[scene]);
        }
        reconcile();
    }

    private void reconcile() {
        reconcile(false);
    }

    private void reconcile(boolean rescan) {
        if (!mActivated) return;
        long now = SystemClock.uptimeMillis();
        int level = SurgeTuner.LEVEL_NONE;
        long next = Long.MAX_VALUE;
        for (int i = 0; i < SCENES; i++) {
            if (mExpiry[i] <= now) {
                mExpiry[i] = 0;
                continue;
            }
            level = Math.max(level, LEVEL[i]);
            next = Math.min(next, mExpiry[i]);
        }
        if (!mLive) level = SurgeTuner.LEVEL_NONE;

        if (level != mApplied) {
            mTuner.apply(level);
            mApplied = level;
        }
        mThreads.boost(mTopPid, level, rescan);

        mHandler.removeMessages(MSG_RECONCILE);
        mHandler.removeMessages(MSG_REFRESH);
        if (level == SurgeTuner.LEVEL_NONE) {
            if (!mHandler.hasMessages(MSG_SWEEP)) {
                mHandler.sendEmptyMessageDelayed(MSG_SWEEP, SWEEP_MS);
            }
            return;
        }
        mHandler.removeMessages(MSG_SWEEP);
        mHandler.sendEmptyMessageAtTime(MSG_RECONCILE, next);
        // fresh process grows its RenderThread/hwui threads after we first look
        if (now - mTopSince < REFRESH_WINDOW_MS) {
            mHandler.sendEmptyMessageDelayed(MSG_REFRESH, REFRESH_MS);
        }
    }

    private void dropAll() {
        for (int i = 0; i < SCENES; i++) mExpiry[i] = 0;
        if (mThreads != null) mThreads.restore();
        if (mTuner != null) mTuner.restoreAll();
        mApplied = SurgeTuner.LEVEL_NONE;
        if (mHandler != null) {
            mHandler.removeMessages(MSG_RECONCILE);
            mHandler.removeMessages(MSG_REFRESH);
        }
    }

    private void status(String s) {
        try {
            Settings.System.putStringForUser(getContext().getContentResolver(), KEY_STATUS, s,
                    UserHandle.USER_SYSTEM);
        } catch (RuntimeException e) {
            // settings not happy, no biggie
        }
    }

    // something threw? undo everything. 5 strikes and it stays off this boot
    private void onError(Throwable t) {
        mErrors++;
        Slog.e(TAG, "surge hiccup " + mErrors + "/" + MAX_ERRORS, t);
        try {
            dropAll();
        } catch (Throwable again) {
            Slog.e(TAG, "restore blew up too", again);
        }
        if (mErrors >= MAX_ERRORS) {
            mLive = false;
            status("errors");
        }
    }

    private final class SafeHandler extends Handler {
        SafeHandler(Looper looper) {
            super(looper);
        }

        @Override
        public void dispatchMessage(Message msg) {
            try {
                super.dispatchMessage(msg);
            } catch (Throwable t) {
                onError(t);
            }
        }

        @Override
        public void handleMessage(Message msg) {
            switch (msg.what) {
                case MSG_RECONCILE:
                    reconcile();
                    break;
                case MSG_REFRESH:
                    reconcile(true);
                    break;
                case MSG_SWEEP:
                    if (mTuner != null && mApplied == SurgeTuner.LEVEL_NONE) {
                        int fixed = mTuner.sweep();
                        if (fixed > 0) Slog.w(TAG, "swept " + fixed + " stuck knobs");
                    }
                    break;
            }
        }
    }
}
