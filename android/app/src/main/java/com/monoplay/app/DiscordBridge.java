package com.monoplay.app;

/**
 * Small JNI adapter for Discord Social SDK. The playback engine and metadata remain in Rust;
 * PlaybackService forwards the Rust snapshot to this native SDK adapter.
 */
public final class DiscordBridge {
    static {
        System.loadLibrary("hieumusic_discord");
    }

    private DiscordBridge() {}

    public static native void nativeStart();
    public static native void nativeUpdate(
            String title,
            String artist,
            long positionMs,
            long durationMs,
            boolean playing,
            boolean paused
    );
    public static native void nativeStop();
}
