package com.monoplay.app;

import android.content.Context;
import android.content.SharedPreferences;

import java.nio.charset.StandardCharsets;

/** Keeps the signed-in Discord session alive. Call from the main thread only. */
final class DiscordSession {
    private static final String PREFS = "discord_session";
    private static final String KEY = "refresh";

    private DiscordSession() {}

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static boolean isLoggedIn(Context c) {
        return !prefs(c).getString(KEY, "").isEmpty();
    }

    static void tick(Context c) {
        DiscordBridge.nativeRunCallbacks();
        String fresh = DiscordBridge.nativeTakeRefreshToken();
        if (!fresh.isEmpty()) prefs(c).edit().putString(KEY, fresh).apply();
        if (isLoggedIn(c) && DiscordBridge.nativeWantsSession()) {
            DiscordBridge.nativeResumeSession(
                    prefs(c).getString(KEY, "").getBytes(StandardCharsets.UTF_8));
        }
    }

    static void login() {
        DiscordBridge.nativeStart();
        DiscordBridge.nativeLogin();
    }

    static void logout(Context c) {
        prefs(c).edit().clear().apply();
        DiscordBridge.nativeLogout();
        DiscordBridge.nativeStart();
    }
}
