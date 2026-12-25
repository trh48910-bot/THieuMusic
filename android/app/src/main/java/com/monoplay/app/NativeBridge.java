package com.monoplay.app;

public final class NativeBridge {
    static {
        System.loadLibrary("monoplay_core");
    }

    private NativeBridge() {}

    public static native String nativeInit(String filesDir);

    public static native String nativeGetLibraryJson();

    public static native String nativeGetPlaylistTracksJson(String playlistId);

    public static native String nativeProbeLink(String text, String apiUrl, String apiKey);

    public static native String nativeDownload(String url, String destPath, boolean audio);

    public static native String nativeAllocateImportSlot();

    public static native String nativeFinalizeImport(
            String trackId,
            String fileName,
            String suggestedName,
            String playlistId
    );

    public static native String nativeRenameTrack(String trackId, String newTitle);

    public static native String nativeDeleteTrack(String trackId);

    public static native String nativeSetTrackCover(String trackId, String sourcePath);

    public static native String nativeRemoveTrackCover(String trackId);

    public static native String nativeCreatePlaylist(String name);

    public static native String nativeRenamePlaylist(String playlistId, String newName);

    public static native String nativeDeletePlaylist(String playlistId);

    public static native String nativeAddTrackToPlaylist(String playlistId, String trackId);

    public static native String nativeRemoveTrackFromPlaylist(String playlistId, String trackId);

    public static native String nativePlayTrack(String playlistId, String trackId);

    public static native boolean nativeTogglePlayPause();

    public static native void nativePause();

    public static native void nativeResume();

    public static native void nativeStop();

    public static native boolean nativeNext();

    public static native boolean nativePrev();

    public static native int nativeCycleRepeat();

    public static native int nativeSetRepeatMode(int mode);

    public static native long nativeSeekMs(long positionMs);

    /**
     * Pulls interleaved stereo 16-bit PCM into outArray.
     * >0: sample count, 0: paused/idle, -1: stopped/end of queue, -2: advanced to next track.
     */
    public static native int nativeReadPcm(short[] outArray);

    public static native String nativeGetSnapshotJson();

    public static native String nativeMoveTrack(String playlistId, String trackId, int toIndex);

    public static native int nativeSampleRate();

    public static native String nativeCleanupAndGetStatsJson();
}
