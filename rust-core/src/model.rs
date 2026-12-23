use serde::{Deserialize, Serialize};
use std::time::{SystemTime, UNIX_EPOCH};

pub const ALL_PLAYLIST_ID: &str = "all";

pub fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum RepeatMode {
    Off,
    All,
    One,
}

impl Default for RepeatMode {
    fn default() -> Self {
        RepeatMode::Off
    }
}

impl RepeatMode {
    pub fn cycle(self) -> Self {
        match self {
            RepeatMode::Off => RepeatMode::All,
            RepeatMode::All => RepeatMode::One,
            RepeatMode::One => RepeatMode::Off,
        }
    }

    pub fn from_i32(v: i32) -> Self {
        match v {
            1 => RepeatMode::All,
            2 => RepeatMode::One,
            _ => RepeatMode::Off,
        }
    }

    pub fn as_i32(self) -> i32 {
        match self {
            RepeatMode::Off => 0,
            RepeatMode::All => 1,
            RepeatMode::One => 2,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Track {
    pub id: String,
    pub title: String,
    pub artist: String,
    /// Relative filename inside `<files_dir>/tracks/`
    pub file_name: String,
    pub duration_ms: u64,
    pub size_bytes: u64,
    pub added_at_ms: u64,
    /// Relative filename inside `<files_dir>/covers/`, empty when unset.
    /// Defaulted so libraries written before covers existed still load.
    #[serde(default)]
    pub cover_file: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Playlist {
    pub id: String,
    pub name: String,
    pub track_ids: Vec<String>,
    pub created_at_ms: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct LibraryData {
    pub version: u32,
    pub tracks: Vec<Track>,
    pub playlists: Vec<Playlist>,
    pub repeat_mode: RepeatMode,
    pub last_playlist_id: String,
    pub next_seq: u64,
}

impl Default for LibraryData {
    fn default() -> Self {
        Self {
            version: 1,
            tracks: Vec::new(),
            playlists: Vec::new(),
            repeat_mode: RepeatMode::All,
            last_playlist_id: ALL_PLAYLIST_ID.to_string(),
            next_seq: 1,
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub struct PlayerSnapshot {
    pub is_playing: bool,
    pub is_paused: bool,
    pub active_playlist_id: String,
    pub active_playlist_name: String,
    pub current_track_id: Option<String>,
    pub current_title: String,
    pub current_artist: String,
    pub current_cover_file: String,
    pub current_index: i32,
    pub queue_len: usize,
    pub position_ms: u64,
    pub duration_ms: u64,
    pub sample_rate: u32,
    pub repeat_mode: i32,
    pub total_tracks: usize,
    pub total_storage_bytes: u64,
}

#[derive(Debug, Clone, Serialize)]
pub struct StorageStats {
    pub track_count: usize,
    pub playlist_count: usize,
    pub tracks_bytes: u64,
    pub metadata_bytes: u64,
    pub orphan_files_removed: usize,
    pub orphan_bytes_freed: u64,
    pub pcm_buffer_bytes: usize,
}
