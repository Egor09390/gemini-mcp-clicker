package com.local.geminimcpclicker;

import android.content.Context;
import android.content.SharedPreferences;
import android.provider.Settings;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

public final class AppState {

    private static final String PREFS = "gmc_prefs";
    private static final String KEY_ENABLED = "script_enabled";
    private static final String KEY_TAPS = "taps_per_burst";
    private static final String KEY_CLICKS = "total_clicks";
    private static final int MAX_LOGS = 40;

    private static final ArrayDeque<String> LOGS = new ArrayDeque<>();
    public static volatile boolean serviceRunning = false;
    public static volatile boolean lastGeminiAlive = false;

    private AppState() {}

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static boolean isEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_ENABLED, true);
    }

    public static void setEnabled(Context ctx, boolean enabled) {
        prefs(ctx).edit().putBoolean(KEY_ENABLED, enabled).apply();
        log(enabled ? "Скрипт включён" : "Скрипт поставлен на паузу");
    }

    public static int getTapsPerBurst(Context ctx) {
        int val = prefs(ctx).getInt(KEY_TAPS, 3);
        return Math.max(1, Math.min(6, val));
    }

    public static void setTapsPerBurst(Context ctx, int count) {
        int clamped = Math.max(1, Math.min(6, count));
        prefs(ctx).edit().putInt(KEY_TAPS, clamped).apply();
        log("Залп кликов: " + clamped);
    }

    public static int getClickCount(Context ctx) {
        return prefs(ctx).getInt(KEY_CLICKS, 0);
    }

    public static void incrementClicks(Context ctx) {
        SharedPreferences p = prefs(ctx);
        p.edit().putInt(KEY_CLICKS, p.getInt(KEY_CLICKS, 0) + 1).apply();
    }

    public static void resetClicks(Context ctx) {
        prefs(ctx).edit().putInt(KEY_CLICKS, 0).apply();
    }

    public static boolean isAccessibilityEnabled(Context ctx) {
        if (serviceRunning) return true;
        try {
            int enabled = Settings.Secure.getInt(
                ctx.getContentResolver(),
                Settings.Secure.ACCESSIBILITY_ENABLED,
                0
            );
            if (enabled != 1) return false;
            String list = Settings.Secure.getString(
                ctx.getContentResolver(),
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            );
            if (list == null) return false;
            String pkg = ctx.getPackageName();
            return list.contains(pkg + "/.GeminiMcpClickerService")
                || list.contains(pkg + "/" + GeminiMcpClickerService.class.getName());
        } catch (Exception e) {
            return false;
        }
    }

    public static synchronized void log(String msg) {
        String time = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
        LOGS.addFirst("[" + time + "] " + msg);
        while (LOGS.size() > MAX_LOGS) {
            LOGS.removeLast();
        }
    }

    public static synchronized List<String> getLogs() {
        return new ArrayList<>(LOGS);
    }

    public static synchronized void clearLogs() {
        LOGS.clear();
    }
}
