package com.monoplay.app;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public final class Models {
    private Models() {}

    public static final String ALL_PLAYLIST_ID = "all";
    public static final int REPEAT_OFF = 0;
    public static final int REPEAT_ALL = 1;
    public static final int REPEAT_ONE = 2;

    public static final class TrackItem {
        public final String id;
        public final String title;
        public final String artist;
        public final long durationMs;
        public final long sizeBytes;
        public final String coverFile;

        public TrackItem(String id, String title, String artist, long durationMs, long sizeBytes,
                         String coverFile) {
            this.id = id;
            this.title = title;
            this.artist = artist;
            this.durationMs = durationMs;
            this.sizeBytes = sizeBytes;
            this.coverFile = coverFile;
        }

        public static List<TrackItem> parseList(String json) {
            List<TrackItem> list = new ArrayList<>();
            if (json == null || json.isEmpty()) return list;
            try {
                JSONArray arr = new JSONArray(json);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    list.add(new TrackItem(
                            o.optString("id", ""),
                            o.optString("title", "Không rõ tên"),
                            o.optString("artist", "MP3 nội bộ"),
                            o.optLong("duration_ms", 0L),
                            o.optLong("size_bytes", 0L),
                            o.optString("cover_file", "")
                    ));
                }
            } catch (Exception ignored) {
            }
            return list;
        }
    }

    public static final class PlaylistItem {
        public final String id;
        public final String name;
        public final int count;
        public final boolean builtin;

        public PlaylistItem(String id, String name, int count, boolean builtin) {
            this.id = id;
            this.name = name;
            this.count = count;
            this.builtin = builtin;
        }
    }

    public static final class Snapshot {
        public boolean isPlaying;
        public boolean isPaused;
        public String activePlaylistId = ALL_PLAYLIST_ID;
        public String activePlaylistName = "Tất cả bài hát";
        public String currentTrackId = "";
        public String currentTitle = "";
        public String currentArtist = "";
        public String currentCoverFile = "";
        public int currentIndex = -1;
        public int queueLen = 0;
        public long positionMs = 0;
        public long durationMs = 0;
        public int sampleRate = 44100;
        public int repeatMode = REPEAT_ALL;
        public int totalTracks = 0;
        public long totalStorageBytes = 0;

        public static Snapshot parse(String json) {
            Snapshot s = new Snapshot();
            if (json == null || json.isEmpty()) return s;
            try {
                JSONObject o = new JSONObject(json);
                s.isPlaying = o.optBoolean("is_playing", false);
                s.isPaused = o.optBoolean("is_paused", false);
                s.activePlaylistId = o.optString("active_playlist_id", ALL_PLAYLIST_ID);
                s.activePlaylistName = o.optString("active_playlist_name", "Tất cả bài hát");
                s.currentTrackId = o.isNull("current_track_id") ? "" : o.optString("current_track_id", "");
                s.currentTitle = o.optString("current_title", "");
                s.currentArtist = o.optString("current_artist", "");
                s.currentCoverFile = o.optString("current_cover_file", "");
                s.currentIndex = o.optInt("current_index", -1);
                s.queueLen = o.optInt("queue_len", 0);
                s.positionMs = o.optLong("position_ms", 0L);
                s.durationMs = o.optLong("duration_ms", 0L);
                s.sampleRate = o.optInt("sample_rate", 44100);
                s.repeatMode = o.optInt("repeat_mode", REPEAT_ALL);
                s.totalTracks = o.optInt("total_tracks", 0);
                s.totalStorageBytes = o.optLong("total_storage_bytes", 0L);
            } catch (Exception ignored) {
            }
            return s;
        }
    }

    public static String formatTime(long ms) {
        if (ms < 0) ms = 0;
        long totalSec = ms / 1000L;
        long min = totalSec / 60L;
        long sec = totalSec % 60L;
        return String.format(Locale.US, "%d:%02d", min, sec);
    }

    public static String formatBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(Locale.US, "%.1f KB", bytes / 1024.0);
        return String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0));
    }

    public static String repeatLabel(int mode) {
        switch (mode) {
            case REPEAT_ALL:
                return "Lặp playlist";
            case REPEAT_ONE:
                return "Lặp 1 bài";
            default:
                return "Không lặp";
        }
    }
}
