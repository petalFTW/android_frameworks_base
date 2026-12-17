/*
 * Copyright (C) 2026 The petalOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.server.petal;

import android.app.AlarmManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.ContentObserver;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.telephony.SubscriptionInfo;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyManager;
import android.util.Slog;

import com.android.internal.os.BackgroundThread;
import com.android.server.SystemService;

import java.util.List;

// smart 5g: screen off a minute = 4g only, screen on = 5g back. NR standby + its anchor flapping
// was most of the modem drain. rides REASON_POWER so the user's own network pick is never touched
public final class Smart5gService extends SystemService {
    private static final String TAG = "PetalSmart5g";
    static final String KEY_ENABLED = "petal_smart_5g";
    private static final long DELAY_MS = 60_000;

    private final Handler mHandler = BackgroundThread.getHandler();
    private Context mContext;
    private AlarmManager mAlarm;
    private PowerManager mPower;
    private boolean mEnabled;
    private boolean mLimited;
    private boolean mPending;

    // non wakeup on purpose, if nothing else wakes the phone the modem's idle anyway
    private final AlarmManager.OnAlarmListener mLimitAlarm = () -> {
        mPending = false;
        limit();
    };

    public Smart5gService(Context context) {
        super(context);
    }

    @Override
    public void onStart() { }

    @Override
    public void onBootPhase(int phase) {
        if (phase != PHASE_BOOT_COMPLETED) return;
        mContext = getContext();
        mAlarm = mContext.getSystemService(AlarmManager.class);
        mPower = mContext.getSystemService(PowerManager.class);
        mEnabled = readEnabled();
        // telephony keeps reason masks across reboots, a crash while limited would stick at 4g forever
        mHandler.post(this::restore);

        IntentFilter f = new IntentFilter(Intent.ACTION_SCREEN_OFF);
        f.addAction(Intent.ACTION_SCREEN_ON);
        mContext.registerReceiver(new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                if (Intent.ACTION_SCREEN_ON.equals(i.getAction())) {
                    cancelPending();
                    restore();
                } else if (mEnabled) {
                    schedule();
                }
            }
        }, f, null, mHandler);

        mContext.getContentResolver().registerContentObserver(
                Settings.Global.getUriFor(KEY_ENABLED), false, new ContentObserver(mHandler) {
                    @Override public void onChange(boolean self) {
                        mEnabled = readEnabled();
                        if (!mEnabled) {
                            cancelPending();
                            restore();
                        } else if (mPower != null && !mPower.isInteractive()) {
                            schedule();
                        }
                    }
                });
        Slog.i(TAG, "smart 5g up, enabled=" + mEnabled);
    }

    private boolean readEnabled() {
        return Settings.Global.getInt(mContext.getContentResolver(), KEY_ENABLED, 1) != 0;
    }

    private void schedule() {
        if (mAlarm == null) return;
        cancelPending();
        mPending = true;
        mAlarm.set(AlarmManager.ELAPSED_REALTIME, SystemClock.elapsedRealtime() + DELAY_MS,
                "PetalSmart5g", mLimitAlarm, mHandler);
    }

    private void cancelPending() {
        if (mPending && mAlarm != null) mAlarm.cancel(mLimitAlarm);
        mPending = false;
    }

    private void limit() {
        if (!mEnabled || mLimited) return;
        if (mPower != null && mPower.isInteractive()) return;
        TelephonyManager tm = mContext.getSystemService(TelephonyManager.class);
        if (tm == null) return;
        // mid call or sharing data = leave the radio alone, try again next screen off
        if (tm.getCallState() != TelephonyManager.CALL_STATE_IDLE) return;
        WifiManager wifi = mContext.getSystemService(WifiManager.class);
        if (wifi != null && wifi.getWifiApState() == WifiManager.WIFI_AP_STATE_ENABLED) return;
        long all = TelephonyManager.getAllNetworkTypesBitmask();
        if (apply(all & ~TelephonyManager.NETWORK_TYPE_BITMASK_NR)) {
            mLimited = true;
            Slog.i(TAG, "screen off, nr parked");
        }
    }

    private void restore() {
        // always push on boot (mLimited false there), cheap and clears a stale mask
        apply(TelephonyManager.getAllNetworkTypesBitmask());
        if (mLimited) Slog.i(TAG, "nr back");
        mLimited = false;
    }

    private boolean apply(long mask) {
        SubscriptionManager sm = mContext.getSystemService(SubscriptionManager.class);
        TelephonyManager tm = mContext.getSystemService(TelephonyManager.class);
        if (sm == null || tm == null) return false;
        boolean any = false;
        try {
            List<SubscriptionInfo> subs = sm.getActiveSubscriptionInfoList();
            if (subs == null) return false;
            for (SubscriptionInfo sub : subs) {
                TelephonyManager one = tm.createForSubscriptionId(sub.getSubscriptionId());
                if (one.getAllowedNetworkTypesForReason(
                        TelephonyManager.ALLOWED_NETWORK_TYPES_REASON_POWER) == mask) {
                    any = true;
                    continue;
                }
                one.setAllowedNetworkTypesForReason(
                        TelephonyManager.ALLOWED_NETWORK_TYPES_REASON_POWER, mask);
                any = true;
            }
        } catch (RuntimeException e) {
            // phone process restarting or a sim mid swap, next screen flip tries again
            Slog.w(TAG, "couldnt set network types", e);
        }
        return any;
    }
}
