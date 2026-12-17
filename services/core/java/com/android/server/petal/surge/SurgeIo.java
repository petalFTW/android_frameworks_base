/*
 * Copyright (C) 2026 The petalOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.server.petal.surge;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

// tiny sysfs/cgroup io. never throws, a failed write just means "skip it"
final class SurgeIo {
    private SurgeIo() { }

    static String read(String path) {
        try {
            return new String(Files.readAllBytes(new File(path).toPath()),
                    StandardCharsets.UTF_8).trim();
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    static boolean write(String path, String value) {
        try (FileOutputStream out = new FileOutputStream(path)) {
            out.write(value.getBytes(StandardCharsets.UTF_8));
            return true;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    static boolean exists(String path) {
        return new File(path).exists();
    }

    static long readLong(String path, long fallback) {
        String v = read(path);
        if (v == null) return fallback;
        try { return Long.parseLong(v.split("\\s+")[0]); } catch (NumberFormatException e) {
            return fallback;
        }
    }

    // uclamp reads back with rounding ("58.58" vs "58.59"), so numbers get some slack
    static boolean same(String a, String b) {
        if (a == null || b == null) return false;
        if (a.equals(b)) return true;
        try {
            return Math.abs(Double.parseDouble(a) - Double.parseDouble(b)) < 0.06;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    static String bootId() {
        String id = read("/proc/sys/kernel/random/boot_id");
        return id != null ? id : "?";
    }
}
