package com.monoplay.app;

/**
 * Small JNI adapter for Discord Social SDK. All methods must be called on the main thread.
 * Strings cross as standard UTF-8 bytes because JNI's modified UTF-8 breaks emoji.
 */
public final class DiscordBridge {
    static {
        System.loadLibrary("hieumusic_discord");
    }

    private DiscordBridge() {}

    public static native void nativeStart();
    public static native void nativeUpdate(
            byte[] title,
            byte[] imageUrl,
            byte[] state,
            long positionMs,
            long durationMs,
            boolean playing
    );
    public static native void nativeRunCallbacks();
    public static native String nativeStatus();
    public static native void nativeStop();
    public static native void nativeLogin();
    public static native void nativeLogout();
    public static native boolean nativeWantsSession();
    public static native void nativeResumeSession(byte[] refreshToken);
    public static native String nativeTakeRefreshToken();
}
