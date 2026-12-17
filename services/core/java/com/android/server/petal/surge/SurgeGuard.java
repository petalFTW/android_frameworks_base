/*
 * Copyright (C) 2026 The petalOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.server.petal.surge;

import android.util.Slog;

// crash loop tripwire. every system_server start bumps the count, 3 min stable wipes it.
// 3 unstable starts in a row = surge turns itself off till the user flips it back on in hub
final class SurgeGuard {
    private static final String TAG = "PetalSurgeCore";
    private static final String FILE = "/data/system/petal_surge_guard";
    static final int TRIP_AT = 3;

    private int mCount;
    private boolean mTripped;

    SurgeGuard() {
        String raw = SurgeIo.read(FILE);
        if (raw != null) {
            String[] parts = raw.split("\\s+");
            try {
                mCount = Integer.parseInt(parts[0]);
                mTripped = parts.length > 1 && "1".equals(parts[1]);
            } catch (NumberFormatException e) {
                mCount = 0;
                mTripped = false;
            }
        }
    }

    // called once per system_server start, before anything else surge does
    void onStart() {
        if (mTripped) {
            Slog.w(TAG, "tripped earlier, staying off");
            return;
        }
        mCount++;
        if (mCount >= TRIP_AT) {
            mTripped = true;
            Slog.e(TAG, "system_server restarted " + mCount + "x without settling, surge off");
        }
        save();
    }

    void onStable() {
        if (mCount == 0) return;
        mCount = 0;
        save();
    }

    void clear() {
        mCount = 0;
        mTripped = false;
        save();
    }

    boolean tripped() { return mTripped; }

    private void save() {
        SurgeIo.write(FILE, mCount + " " + (mTripped ? 1 : 0));
    }
}
