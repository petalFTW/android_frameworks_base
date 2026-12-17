/*
 * Copyright (C) 2026 The petalOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.server.petal.surge;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.database.ContentObserver;
import android.os.Handler;
import android.os.UserHandle;
import android.provider.Settings;
import android.util.ArraySet;
import android.util.Slog;

import com.android.server.wm.PetalRefreshPolicy;

import java.util.Arrays;

// per-app refresh caps, axion style but riding stock wm's high refresh denylist.
// standard = listed apps at 60. optimised+ = everything at 60 except the full speed bunch
final class SurgeRefresh {
    private static final String TAG = "PetalSurgeCore";

    static final String KEY_MODE = "petal_refresh_mode";
    static final String KEY_CAPPED = "petal_refresh_60_packages";
    private static final String KEY_GM_GAMES = "petal_gm_games";

    // low demand stuff: scrolling feeds, video, chat, shops, banks. games stay out on purpose
    static final String[] DEFAULT_CAPPED = {
        // social + short video
        "com.zhiliaoapp.musically", "com.ss.android.ugc.trill", "com.instagram.android",
        "com.instagram.barcelona", "com.facebook.katana", "com.facebook.lite",
        "com.snapchat.android", "com.pinterest", "com.twitter.android", "com.reddit.frontpage",
        "com.google.android.youtube", "app.revanced.android.youtube", "app.morphe.android.youtube",
        "app.classiccord.android", "com.discord", "com.lemon.lvoverseas",
        // chat + mail
        "com.whatsapp", "com.facebook.orca", "org.telegram.messenger", "uz.unnarsx.cherrygram",
        "org.thoughtcrime.securesms", "com.google.android.apps.messaging", "com.hellotalk",
        "com.google.android.gm", "ch.protonmail.android",
        // shops
        "com.amazon.mShop.android.shopping", "com.ebay.mobile", "com.alibaba.aliexpresshd",
        "com.alibaba.intl.android.apps.poseidon", "com.einnovation.temu", "com.zzkko",
        "com.shopify.arrive", "com.mytesco", "com.tesco.grocery.view", "com.iceland.android",
        "com.lidl.eci.lidlplus", "com.morrisons.matchandmore.app", "com.boots.flagship.android",
        "com.cex.android", "com.ddt.dotdotbuy", "com.collectrinc.collectr", "com.app.tgtg",
        "io.yuka.android", "com.ga.loyalty.android.nectar.activities",
        // food
        "com.ubercab.eats", "com.mcdonalds.app.uk", "com.mobile5.greggs",
        "uk.co.dominos.android", "uk.co.papajohns.ppjqg", "com.deliveroo.orderapp",
        "com.justeat.app.uk", "com.dd.doordash",
        // money
        "com.revolut.revolut", "com.imaginecurve.curve.prd", "co.uk.Nationwide.Mobile",
        "com.grppl.android.shell.CMBlloydsTSB73", "com.myklarnamobile", "com.clearscore.mobile",
        "com.totallymoney.account", "com.withplum.app", "com.dukascopy.bank", "com.levelcard",
        "com.kaching.merchant", "com.paypal.android.p2pmobile", "com.transferwise.android",
        "com.google.android.apps.walletnfcrel",
        // maps, music, reading, ai
        "com.waze", "com.google.android.apps.maps", "com.citymapper.app.release",
        "com.aspiro.tidal", "com.spotify.music", "org.rab1d.petal.music",
        "com.openai.chatgpt", "com.anthropic.claude", "com.deepl.mobiletranslator",
        "com.duolingo", "com.google.android.calendar", "org.breezyweather",
        "com.nhs.online.nhsonline", "com.hevy", "com.puregym",
        // browsers
        "net.waterfox.android.release", "org.mozilla.firefox", "com.android.chrome",
        "com.brave.browser",
    };

    // never capped, not even in optimised+
    private static final String[] FULL_SPEED = {
        "com.android.launcher3", "com.android.systemui", "com.android.settings",
        "org.petalos.settings.prism", "org.petalos.hub",
    };

    private final Context mContext;
    private final Handler mHandler;

    SurgeRefresh(Context context, Handler handler) {
        mContext = context;
        mHandler = handler;
    }

    void start() {
        // seed the default so hub's picker shows what we're actually using
        if (Settings.System.getStringForUser(mContext.getContentResolver(), KEY_CAPPED,
                UserHandle.USER_SYSTEM) == null) {
            Settings.System.putStringForUser(mContext.getContentResolver(), KEY_CAPPED,
                    String.join(",", DEFAULT_CAPPED), UserHandle.USER_SYSTEM);
        }
        ContentObserver obs = new ContentObserver(mHandler) {
            @Override public void onChange(boolean self) {
                apply();
            }
        };
        for (String key : new String[] {KEY_MODE, KEY_CAPPED, KEY_GM_GAMES}) {
            mContext.getContentResolver().registerContentObserver(
                    Settings.System.getUriFor(key), false, obs, UserHandle.USER_SYSTEM);
        }
        apply();
    }

    private void apply() {
        try {
            int mode = Settings.System.getIntForUser(mContext.getContentResolver(), KEY_MODE,
                    PetalRefreshPolicy.MODE_STANDARD, UserHandle.USER_SYSTEM);
            ArraySet<String> capped = split(Settings.System.getStringForUser(
                    mContext.getContentResolver(), KEY_CAPPED, UserHandle.USER_SYSTEM));
            ArraySet<String> full = new ArraySet<>(Arrays.asList(FULL_SPEED));
            // game mode games always get the whole panel
            full.addAll(split(Settings.System.getStringForUser(
                    mContext.getContentResolver(), KEY_GM_GAMES, UserHandle.USER_SYSTEM)));
            String home = homePackage();
            if (home != null) full.add(home);
            PetalRefreshPolicy.update(mode, capped, full);
            Slog.i(TAG, "refresh caps: mode=" + mode + " capped=" + capped.size()
                    + " full=" + full.size());
        } catch (RuntimeException e) {
            // bad state? drop back to stock behaviour instead of guessing
            PetalRefreshPolicy.clear();
            Slog.w(TAG, "refresh caps off, stock denylist only", e);
        }
    }

    private String homePackage() {
        Intent i = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
        ResolveInfo r = mContext.getPackageManager().resolveActivity(i,
                PackageManager.MATCH_DEFAULT_ONLY);
        return r != null && r.activityInfo != null ? r.activityInfo.packageName : null;
    }

    private static ArraySet<String> split(String raw) {
        ArraySet<String> out = new ArraySet<>();
        if (raw == null) return out;
        for (String p : raw.split(",")) {
            String t = p.trim();
            if (!t.isEmpty()) out.add(t);
        }
        return out;
    }
}
