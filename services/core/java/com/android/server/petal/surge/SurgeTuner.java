/*
 * Copyright (C) 2026 The petalOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.server.petal.surge;

import android.util.Slog;

import java.util.ArrayList;
import java.util.List;

// the knobs. every knob remembers its boot baseline and only gets put back if it still
// holds OUR value, so perf hal / thermal / init changes never get stomped on restore
final class SurgeTuner {
    private static final String TAG = "PetalSurgeCore";
    private static final String BASELINE_FILE = "/data/system/petal_surge_baseline";

    static final int LEVEL_NONE = 0;
    static final int LEVEL_LIGHT = 1;
    static final int LEVEL_HEAVY = 2;


    private abstract static class Knob {
        final String path;
        String baseline;
        String written;
        // every value we ever wrote, so a hal that snapshotted our boost can't leave it stuck
        final java.util.HashSet<String> ours = new java.util.HashSet<>();
        Knob(String path) { this.path = path; }
        abstract String target(int level);
    }

    private final SurgeTopology mTopo;
    private final List<Knob> mKnobs = new ArrayList<>();

    SurgeTuner(SurgeTopology topo) {
        mTopo = topo;
        // cpufreq + uclamp belong to the qti perf hal. we wrote floors here once and the hal
        // snapshotted our 85% as "normal" and put it back after its own lock, floor stuck.
        // freq goes through PowerHAL boosts now, sysfs here is only stuff the hal never touches
        mKnobs.add(new Knob("/dev/cpuctl/background/cpu.shares") {
            @Override String target(int level) {
                return level == LEVEL_HEAVY && parse(baseline) > 128 ? "128" : null;
            }
        });
    }


    // read baselines. if system_server died mid boost this boot, put the saved ones back first
    boolean capture() {
        String boot = SurgeIo.bootId();
        String saved = SurgeIo.read(BASELINE_FILE);
        boolean recovered = false;
        if (saved != null) {
            String[] lines = saved.split("\n");
            if (lines.length > 0 && boot.equals(lines[0].trim())) {
                for (int i = 1; i < lines.length; i++) {
                    String[] kv = lines[i].split("\t", 2);
                    if (kv.length != 2) continue;
                    for (Knob k : mKnobs) {
                        if (!k.path.equals(kv[0])) continue;
                        k.baseline = kv[1];
                        String cur = SurgeIo.read(k.path);
                        if (cur != null && !SurgeIo.same(cur, kv[1])) {
                            SurgeIo.write(k.path, kv[1]);
                            recovered = true;
                        }
                    }
                }
            }
        }
        StringBuilder out = new StringBuilder(boot).append('\n');
        for (Knob k : mKnobs) {
            if (k.baseline == null) k.baseline = SurgeIo.read(k.path);
            if (k.baseline != null) out.append(k.path).append('\t').append(k.baseline).append('\n');
        }
        SurgeIo.write(BASELINE_FILE, out.toString());
        if (recovered) Slog.w(TAG, "restored knobs left over from a dead system_server");
        return true;
    }

    void apply(int level) {
        for (Knob k : mKnobs) {
            if (k.baseline == null) continue; // node doesnt exist on this kernel
            String want = level == LEVEL_NONE ? null : k.target(level);
            if (want == null) {
                release(k);
            } else if (!want.equals(k.written)) {
                if (SurgeIo.write(k.path, want)) {
                    // freq gets snapped to a real opp, remember what actually landed
                    String landed = SurgeIo.read(k.path);
                    k.written = landed != null ? landed : want;
                    k.ours.add(k.written);
                    k.ours.add(want);
                }
            }
        }
    }

    void restoreAll() {
        for (Knob k : mKnobs) release(k);
    }

    // nothing boosted? then anything still holding one of our values gets reset
    int sweep() {
        int fixed = 0;
        for (Knob k : mKnobs) {
            if (k.baseline == null || k.written != null || k.ours.isEmpty()) continue;
            String cur = SurgeIo.read(k.path);
            if (cur == null || SurgeIo.same(cur, k.baseline)) continue;
            for (String v : k.ours) {
                if (SurgeIo.same(cur, v)) {
                    SurgeIo.write(k.path, k.baseline);
                    fixed++;
                    break;
                }
            }
        }
        return fixed;
    }

    private static void release(Knob k) {
        if (k.written == null) return;
        String cur = SurgeIo.read(k.path);
        // only undo it if nobody else touched it since
        if (SurgeIo.same(cur, k.written)) SurgeIo.write(k.path, k.baseline);
        k.written = null;
    }

    private static long parse(String v) {
        if (v == null) return 0;
        try { return Long.parseLong(v.trim()); } catch (NumberFormatException e) { return 0; }
    }

    String describe() {
        StringBuilder sb = new StringBuilder();
        for (Knob k : mKnobs) {
            if (k.baseline == null) continue;
            sb.append(k.path).append(" base=").append(k.baseline)
                    .append(k.written != null ? " now=" + k.written : "").append('\n');
        }
        return sb.toString();
    }
}
