/*
 * Copyright (C) 2026 The petalOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.server.petal.surge;

import android.os.SystemClock;
import android.view.MotionEvent;

/**
 * Entry points for WM/AM/power/audio. Every call is a null check + a post, wrapped so
 * nothing in here can ever throw into or block the caller.
 * @hide
 */
public final class SurgeHooks {
    static volatile SurgeCoreService sCore;
    private static volatile Runnable sFreezer;
    private static volatile long sInputUntil;

    private SurgeHooks() { }

    private static SurgeCoreService live() {
        SurgeCoreService c = sCore;
        return c != null && c.isLive() ? c : null;
    }

    /** AMS hands us its "freeze the cached stuff now" runnable. */
    public static void setFreezer(Runnable freezer) {
        sFreezer = freezer;
    }

    static Runnable freezer() {
        return sFreezer;
    }

    public static void onActivityLaunched(int uid, int pid, boolean cold) {
        try {
            SurgeCoreService c = live();
            if (c != null) c.postLaunch(uid, pid, cold);
        } catch (Throwable t) {
            // never
        }
    }

    public static void onProcessStarted(int pid, int uid) {
        try {
            SurgeCoreService c = live();
            if (c != null) c.postProcessStarted(pid, uid);
        } catch (Throwable t) {
            // never
        }
    }

    // ui thread, keep it stupid cheap: only posts once per ~400ms of touching
    public static void onPointer(int actionMasked) {
        try {
            if (actionMasked != MotionEvent.ACTION_DOWN && actionMasked != MotionEvent.ACTION_MOVE) {
                return;
            }
            long now = SystemClock.uptimeMillis();
            if (now < sInputUntil - 400) return;
            SurgeCoreService c = live();
            if (c == null) return;
            sInputUntil = now + SurgeCoreService.INPUT_WINDOW_MS;
            c.postScene(SurgeCoreService.SCENE_INPUT);
        } catch (Throwable t) {
            // never
        }
    }

    public static void onFling() {
        scene(SurgeCoreService.SCENE_FLING);
    }

    public static void onRotation() {
        scene(SurgeCoreService.SCENE_ROTATION);
    }

    public static void onKeyguardGoingAway() {
        scene(SurgeCoreService.SCENE_UNLOCK);
    }

    public static void onWakeUp() {
        scene(SurgeCoreService.SCENE_WAKE);
    }

    public static void onVolumeKey() {
        scene(SurgeCoreService.SCENE_VOLUME);
    }

    private static void scene(int scene) {
        try {
            SurgeCoreService c = live();
            if (c != null) c.postScene(scene);
        } catch (Throwable t) {
            // never
        }
    }
}
