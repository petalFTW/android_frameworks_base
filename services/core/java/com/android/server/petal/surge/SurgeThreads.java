/*
 * Copyright (C) 2026 The petalOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.server.petal.surge;

import android.os.Process;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

// top app ui threads: heavy = SCHED_RR 1 + pinned to the big cores, light = nice -10.
// everything we change gets put back per thread, rt threads we didnt make get left alone
final class SurgeThreads {
    static final String BOOST_CPUSET = "/dev/cpuset/surge-boost";
    private static final String PIN_GROUP = "/surge-boost";
    private static final int LIGHT_NICE = -10; // THREAD_PRIORITY_TOP_APP_BOOST

    private static final class Tid {
        final int tid;
        int nice;
        String cpuset;
        boolean rt, niced, pinned;
        Tid(int tid) { this.tid = tid; }
    }

    private int mPid = -1;
    private int mLevel = SurgeTuner.LEVEL_NONE;
    private final List<Tid> mThreads = new ArrayList<>();
    private final boolean mCanPin;

    SurgeThreads(SurgeTopology topo) {
        // make our cpuset (gone again on reboot). if any of it fails = no pinning, rest still works
        if (topo.boostCpus != null) {
            java.io.File dir = new java.io.File(BOOST_CPUSET);
            if (!dir.exists() && !dir.mkdir()) {
                // cant make it, fine
            } else {
                String mems = SurgeIo.read("/dev/cpuset/mems");
                SurgeIo.write(BOOST_CPUSET + "/cpus", topo.boostCpus);
                SurgeIo.write(BOOST_CPUSET + "/mems", mems != null && !mems.isEmpty() ? mems : "0");
            }
        }
        mCanPin = topo.boostCpus != null && topo.boostCpus.equals(SurgeIo.read(BOOST_CPUSET + "/cpus"));
    }

    boolean canPin() { return mCanPin; }

    void boost(int pid, int level, boolean rescan) {
        if (pid <= 0 || pid == Process.myPid() || level == SurgeTuner.LEVEL_NONE) {
            restore();
            return;
        }
        // new app or level changed = clean slate. same app + level = just grab new threads
        if (pid != mPid || level != mLevel) {
            restore();
            mPid = pid;
            mLevel = level;
            rescan = true;
        }
        // walking /proc every touch is a waste, only look again when asked
        if (!rescan) return;
        // launch moves the whole app bg -> top-app and that knocks our pin off, put it back
        if (mCanPin) {
            for (Tid t : mThreads) {
                if (t.pinned && !PIN_GROUP.equals(cpusetOf(t.tid))) {
                    SurgeIo.write(BOOST_CPUSET + "/tasks", String.valueOf(t.tid));
                }
            }
        }
        for (int tid : uiThreads(pid)) {
            if (tracked(tid)) continue;
            Tid t = new Tid(tid);
            try {
                int policy = Process.getThreadScheduler(tid) & ~Process.SCHED_RESET_ON_FORK;
                // already rt (fifo ui or whatever)? not ours to mess with
                if (policy == Process.SCHED_FIFO || policy == Process.SCHED_RR) continue;
                t.nice = Process.getThreadPriority(tid);
                if (level == SurgeTuner.LEVEL_HEAVY) {
                    Process.setThreadScheduler(tid,
                            Process.SCHED_RR | Process.SCHED_RESET_ON_FORK, 1);
                    t.rt = true;
                    if (mCanPin) {
                        t.cpuset = cpusetOf(tid);
                        // never remember our own group as "home" or it never leaves
                        if (PIN_GROUP.equals(t.cpuset)) t.cpuset = "/top-app";
                        if (t.cpuset != null && SurgeIo.write(BOOST_CPUSET + "/tasks",
                                String.valueOf(tid))) {
                            t.pinned = true;
                        }
                    }
                } else if (t.nice > LIGHT_NICE) {
                    Process.setThreadPriority(tid, LIGHT_NICE);
                    t.niced = true;
                }
            } catch (RuntimeException e) {
                // thread died under us, whatever
            }
            if (t.rt || t.niced || t.pinned) mThreads.add(t);
        }
    }

    private boolean tracked(int tid) {
        for (Tid t : mThreads) if (t.tid == tid) return true;
        return false;
    }

    int pid() { return mPid; }

    void restore() {
        // ams moves the app between groups mid launch (bg -> top-app), so send threads to
        // wherever the rest of the process lives NOW, not where they were when we grabbed them
        String home = mPid > 0 ? currentCpuset(mPid) : null;
        for (Tid t : mThreads) {
            try {
                if (t.rt) {
                    Process.setThreadScheduler(t.tid, Process.SCHED_OTHER, 0);
                    Process.setThreadPriority(t.tid, t.nice);
                } else if (t.niced) {
                    Process.setThreadPriority(t.tid, t.nice);
                }
            } catch (RuntimeException e) {
                // gone
            }
            // ams already moved it? its call wins, we only undo our own pin
            if (t.pinned && PIN_GROUP.equals(cpusetOf(t.tid))) {
                String dest = home != null ? home : t.cpuset;
                if (dest == null || PIN_GROUP.equals(dest)) dest = "/top-app";
                SurgeIo.write("/dev/cpuset" + dest + "/tasks", String.valueOf(t.tid));
            }
        }
        mThreads.clear();
        mPid = -1;
        mLevel = SurgeTuner.LEVEL_NONE;
    }

    // main + RenderThread + hwui workers
    private static List<Integer> uiThreads(int pid) {
        List<Integer> out = new ArrayList<>();
        String[] tids = new File("/proc/" + pid + "/task").list();
        if (tids == null) return out;
        for (String s : tids) {
            int tid;
            try { tid = Integer.parseInt(s); } catch (NumberFormatException e) { continue; }
            if (tid == pid) {
                out.add(tid);
                continue;
            }
            String comm = SurgeIo.read("/proc/" + pid + "/task/" + tid + "/comm");
            if (comm == null) continue;
            if (comm.equals("RenderThread") || comm.startsWith("hwuiTask")
                    || comm.startsWith("HwuiTask")) {
                out.add(tid);
            }
        }
        return out;
    }

    // cpuset of any thread in the process we didnt pin = where ams wants it right now
    private String currentCpuset(int pid) {
        String[] tids = new File("/proc/" + pid + "/task").list();
        if (tids == null) return null;
        for (String s : tids) {
            int tid;
            try { tid = Integer.parseInt(s); } catch (NumberFormatException e) { continue; }
            if (tracked(tid)) continue;
            String v = cpusetOf(tid);
            if (v != null && !PIN_GROUP.equals(v)) return v;
        }
        return null;
    }

    // "/top-app" style, null if we cant tell
    private static String cpusetOf(int tid) {
        String v = SurgeIo.read("/proc/" + tid + "/cpuset");
        if (v == null || !v.startsWith("/") || v.contains("..")) {
            return null;
        }
        return v;
    }
}
