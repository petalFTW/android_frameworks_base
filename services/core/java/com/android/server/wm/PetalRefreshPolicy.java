/*
 * Copyright (C) 2026 The petalOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.server.wm;

import android.util.ArraySet;

import java.util.Collection;

/**
 * petalOS per-app refresh caps, fed by Surge Core. WM asks it from the denylist check while
 * holding the wm lock, so it's one volatile read + set lookups, nothing else.
 * @hide
 */
public final class PetalRefreshPolicy {
    public static final int MODE_STANDARD = 0;
    public static final int MODE_OPTIMISED_PLUS = 1;

    private static final class Snapshot {
        final int mode;
        final ArraySet<String> capped;
        final ArraySet<String> full;
        Snapshot(int mode, ArraySet<String> capped, ArraySet<String> full) {
            this.mode = mode;
            this.capped = capped;
            this.full = full;
        }
    }

    // swapped whole, never edited in place, so readers never need a lock
    private static volatile Snapshot sSnap;

    private PetalRefreshPolicy() { }

    public static void update(int mode, Collection<String> capped, Collection<String> full) {
        sSnap = new Snapshot(mode, new ArraySet<>(capped), new ArraySet<>(full));
    }

    public static void clear() {
        sSnap = null;
    }

    /** true = cap to the low mode, false = never cap, null = no opinion, let stock decide. */
    static Boolean decide(String pkg) {
        final Snapshot s = sSnap;
        if (s == null || pkg == null) return null;
        if (s.full.contains(pkg)) return Boolean.FALSE;
        if (s.mode == MODE_OPTIMISED_PLUS) return Boolean.TRUE;
        return s.capped.contains(pkg) ? Boolean.TRUE : null;
    }
}
