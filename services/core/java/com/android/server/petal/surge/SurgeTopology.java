/*
 * Copyright (C) 2026 The petalOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.server.petal.surge;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.TreeMap;

// works out the clusters from sysfs so nothing is hardcoded per soc.
// ace 6t: policy0 = cpu0-5 @3.32, policy6 = cpu6-7 @3.80
final class SurgeTopology {
    static final class Policy {
        final String dir;
        final long maxFreq;
        Policy(String dir, long maxFreq) {
            this.dir = dir;
            this.maxFreq = maxFreq;
        }
    }

    final List<Policy> policies = new ArrayList<>();
    // cpuset style strings, eg "0-5"
    String littleCpus;
    String boostCpus;
    String allCpus;
    boolean valid;

    static SurgeTopology probe() {
        SurgeTopology t = new SurgeTopology();
        File root = new File("/sys/devices/system/cpu/cpufreq");
        String[] names = root.list();
        if (names != null) {
            Arrays.sort(names);
            for (String n : names) {
                if (!n.startsWith("policy")) continue;
                String dir = root.getPath() + "/" + n;
                long max = SurgeIo.readLong(dir + "/cpuinfo_max_freq", -1);
                if (max > 0) t.policies.add(new Policy(dir, max));
            }
        }
        // group cpus by their max freq
        TreeMap<Long, List<Integer>> groups = new TreeMap<>();
        int maxCpu = -1;
        for (int cpu = 0; cpu < 32; cpu++) {
            long f = SurgeIo.readLong(
                    "/sys/devices/system/cpu/cpu" + cpu + "/cpufreq/cpuinfo_max_freq", -1);
            if (f <= 0) continue;
            groups.computeIfAbsent(f, k -> new ArrayList<>()).add(cpu);
            maxCpu = cpu;
        }
        // one cluster = nothing to split, surge stays off for safety
        if (groups.size() < 2 || maxCpu < 0) return t;
        t.littleCpus = range(groups.firstEntry().getValue());
        List<Integer> boost = new ArrayList<>();
        for (List<Integer> g : groups.tailMap(groups.firstKey(), false).values()) boost.addAll(g);
        java.util.Collections.sort(boost);
        t.boostCpus = range(boost);
        t.allCpus = "0-" + maxCpu;
        t.valid = t.littleCpus != null && t.boostCpus != null && !t.policies.isEmpty();
        return t;
    }

    // [0,1,2,5,6] -> "0-2,5-6"
    private static String range(List<Integer> cpus) {
        if (cpus.isEmpty()) return null;
        StringBuilder sb = new StringBuilder();
        int start = cpus.get(0);
        int prev = start;
        for (int i = 1; i <= cpus.size(); i++) {
            int cur = i < cpus.size() ? cpus.get(i) : -2;
            if (cur == prev + 1) {
                prev = cur;
                continue;
            }
            if (sb.length() > 0) sb.append(',');
            sb.append(start == prev ? String.valueOf(start) : start + "-" + prev);
            start = prev = cur;
        }
        return sb.toString();
    }

    @Override
    public String toString() {
        return "little=" + littleCpus + " boost=" + boostCpus + " all=" + allCpus
                + " policies=" + policies.size();
    }
}
