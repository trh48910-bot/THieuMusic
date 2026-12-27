mod audio;
mod mix;
mod model;
mod store;

use audio::StreamingDecoder;
use jni::objects::{JClass, JShortArray, JString};
use jni::sys::{jboolean, jint, jlong, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use model::{PlayerSnapshot, RepeatMode, ALL_PLAYLIST_ID};
use serde_json::json;
use std::path::PathBuf;
use std::sync::{Mutex, OnceLock};
use store::LibraryStore;

struct PlaybackRuntime {
    active_playlist_id: String,
    queue: Vec<String>,
    current_index: Option<usize>,
    decoder: Option<StreamingDecoder>,
    is_playing: bool,
    is_paused: bool,
    last_sample_rate: u32,
}

struct AppEngine {
    store: LibraryStore,
    playback: PlaybackRuntime,
}

impl AppEngine {
    fn open(base_dir: PathBuf) -> Result<Self, String> {
        let store = LibraryStore::open(&base_dir)?;
        let active_playlist_id = store.data.last_playlist_id.clone();
        let queue = store.playlist_track_ids(&active_playlist_id);
        Ok(Self {
            store,
            playback: PlaybackRuntime {
                active_playlist_id,
                queue,
                current_index: None,
                decoder: None,
                is_playing: false,
                is_paused: false,
                last_sample_rate: 44_100,
            },
        })
    }

    fn load_track_at(&mut self, index: usize, auto_play: bool) -> Result<(), String> {
        let track_id = self
            .playback
            .queue
            .get(index)
            .cloned()
            .ok_or_else(|| "Không tìm thấy vị trí bài hát trong playlist".to_string())?;
        let track = self
            .store
            .find_track(&track_id)
            .cloned()
            .ok_or_else(|| "Bài hát không còn tồn tại".to_string())?;
        let path = self.store.track_path(&track);
        let dec = StreamingDecoder::open(&path, track.duration_ms)?;
        self.playback.last_sample_rate = dec.sample_rate();
        self.playback.decoder = Some(dec);
        self.playback.current_index = Some(index);
        self.playback.is_playing = auto_play;
        self.playback.is_paused = !auto_play;
        Ok(())
    }

    fn play_from_playlist(&mut self, playlist_id: &str, track_id: &str) -> Result<(), String> {
        let queue = self.store.playlist_track_ids(playlist_id);
        let idx = queue
            .iter()
            .position(|id| id == track_id)
            .ok_or_else(|| "Bài hát không nằm trong playlist này".to_string())?;
        self.playback.active_playlist_id = playlist_id.to_string();
        self.store.set_last_playlist(playlist_id);
        self.playback.queue = queue;
        self.load_track_at(idx, true)
    }

    fn refresh_active_queue_keep_current(&mut self) {
        let current_id = self
            .playback
            .current_index
            .and_then(|i| self.playback.queue.get(i))
            .cloned();
        self.playback.queue = self
            .store
            .playlist_track_ids(&self.playback.active_playlist_id);
        self.playback.current_index =
            current_id.and_then(|cid| self.playback.queue.iter().position(|id| id == &cid));
        if self.playback.current_index.is_none() && self.playback.is_playing {
            self.playback.decoder = None;
            self.playback.is_playing = false;
            self.playback.is_paused = false;
        }
    }

    fn toggle_play_pause(&mut self) -> Result<bool, String> {
        if self.playback.decoder.is_some() {
            if self.playback.is_paused {
                self.playback.is_paused = false;
                self.playback.is_playing = true;
            } else if self.playback.is_playing {
                self.playback.is_paused = true;
            } else {
                self.playback.is_playing = true;
                self.playback.is_paused = false;
            }
            return Ok(self.playback.is_playing && !self.playback.is_paused);
        }

        if self.playback.queue.is_empty() {
            self.playback.queue = self
                .store
                .playlist_track_ids(&self.playback.active_playlist_id);
        }
        if self.playback.queue.is_empty() {
            return Ok(false);
        }
        self.load_track_at(0, true)?;
        Ok(true)
    }

    fn pause(&mut self) {
        if self.playback.is_playing {
            self.playback.is_paused = true;
        }
    }

    fn resume(&mut self) {
        if self.playback.decoder.is_some() {
            self.playback.is_playing = true;
            self.playback.is_paused = false;
        } else if !self.playback.queue.is_empty() {
            let _ = self.load_track_at(0, true);
        }
    }

    fn stop(&mut self) {
        self.playback.decoder = None;
        self.playback.is_playing = false;
        self.playback.is_paused = false;
    }

    fn next_track(&mut self, from_eof: bool) -> Result<bool, String> {
        if self.playback.queue.is_empty() {
            self.stop();
            return Ok(false);
        }

        let repeat = self.store.data.repeat_mode;
        let current = self.playback.current_index.unwrap_or(0);

        if from_eof && repeat == RepeatMode::One {
            if let Some(dec) = self.playback.decoder.as_mut() {
                let _ = dec.seek_ms(0);
                self.playback.is_playing = true;
                self.playback.is_paused = false;
                return Ok(true);
            }
            self.load_track_at(current, true)?;
            return Ok(true);
        }

        if current + 1 < self.playback.queue.len() {
            self.load_track_at(current + 1, true)?;
            return Ok(true);
        }

        if repeat == RepeatMode::All || (!from_eof && repeat == RepeatMode::One) {
            self.load_track_at(0, true)?;
            return Ok(true);
        }

        // Reached end of playlist with Repeat Off.
        self.playback.decoder = None;
        self.playback.is_playing = false;
        self.playback.is_paused = false;
        Ok(false)
    }

    fn prev_track(&mut self) -> Result<bool, String> {
        if self.playback.queue.is_empty() {
            return Ok(false);
        }
        let pos_ms = self
            .playback
            .decoder
            .as_ref()
            .map(|d| d.position_ms())
            .unwrap_or(0);
        if pos_ms > 3_500 {
            if let Some(dec) = self.playback.decoder.as_mut() {
                let _ = dec.seek_ms(0);
                return Ok(true);
            }
        }

        let current = self.playback.current_index.unwrap_or(0);
        if current > 0 {
            self.load_track_at(current - 1, true)?;
            return Ok(true);
        }

        if self.store.data.repeat_mode == RepeatMode::All {
            let last = self.playback.queue.len() - 1;
            self.load_track_at(last, true)?;
            return Ok(true);
        }

        self.load_track_at(0, true)?;
        Ok(true)
    }

    fn seek_ms(&mut self, target_ms: u64) -> Result<u64, String> {
        let dec = self
            .playback
            .decoder
            .as_mut()
            .ok_or_else(|| "Chưa có bài hát đang phát".to_string())?;
        dec.seek_ms(target_ms)
    }

    fn snapshot(&self) -> PlayerSnapshot {
        let current_track = self
            .playback
            .current_index
            .and_then(|i| self.playback.queue.get(i))
            .and_then(|id| self.store.find_track(id));
        let (position_ms, duration_ms) = match (&self.playback.decoder, current_track) {
            (Some(dec), _) => (dec.position_ms(), dec.duration_ms()),
            (None, Some(t)) => (0, t.duration_ms),
            (None, None) => (0, 0),
        };

        PlayerSnapshot {
            is_playing: self.playback.is_playing && !self.playback.is_paused,
            is_paused: self.playback.is_paused,
            active_playlist_id: self.playback.active_playlist_id.clone(),
            active_playlist_name: self.store.playlist_name(&self.playback.active_playlist_id),
            current_track_id: current_track.map(|t| t.id.clone()),
            current_title: current_track
                .map(|t| t.title.clone())
                .unwrap_or_default(),
            current_artist: current_track
                .map(|t| t.artist.clone())
                .unwrap_or_default(),
            current_cover_file: current_track
                .map(|t| t.cover_file.clone())
                .unwrap_or_default(),
            current_index: self.playback.current_index.map(|i| i as i32).unwrap_or(-1),
            queue_len: self.playback.queue.len(),
            position_ms,
            duration_ms,
            sample_rate: self.playback.last_sample_rate,
            repeat_mode: self.store.data.repeat_mode.as_i32(),
            total_tracks: self.store.data.tracks.len(),
            total_storage_bytes: self.store.total_storage_bytes(),
        }
    }

    fn library_json(&self) -> String {
        let playlists: Vec<_> = std::iter::once(json!({
            "id": ALL_PLAYLIST_ID,
            "name": "Tất cả bài hát",
            "count": self.store.data.tracks.len(),
            "builtin": true,
        }))
        .chain(self.store.data.playlists.iter().map(|p| {
            let count = self.store.playlist_track_ids(&p.id).len();
            json!({
                "id": p.id,
                "name": p.name,
                "count": count,
                "builtin": false,
            })
        }))
        .collect();

        json!({
            "playlists": playlists,
            "tracks": self.store.data.tracks,
            "repeat_mode": self.store.data.repeat_mode.as_i32(),
            "last_playlist_id": self.store.data.last_playlist_id,
            "total_storage_bytes": self.store.total_storage_bytes(),
        })
        .to_string()
    }

    fn playlist_tracks_json(&self, playlist_id: &str) -> String {
        let ids = self.store.playlist_track_ids(playlist_id);
        let tracks: Vec<_> = ids
            .iter()
            .filter_map(|id| self.store.find_track(id))
            .collect();
        serde_json::to_string(&tracks).unwrap_or_else(|_| "[]".to_string())
    }
}

static ENGINE: OnceLock<Mutex<AppEngine>> = OnceLock::new();

fn with_engine<F, R>(f: F) -> Result<R, String>
where
    F: FnOnce(&mut AppEngine) -> Result<R, String>,
{
    let cell = ENGINE
        .get()
        .ok_or_else(|| "Engine chưa được khởi tạo".to_string())?;
    let mut guard = cell
        .lock()
        .map_err(|_| "Lỗi khóa đồng bộ engine".to_string())?;
    f(&mut guard)
}

fn jstr_to_string(env: &mut JNIEnv, s: &JString) -> String {
    env.get_string(s)
        .map(|js| js.into())
        .unwrap_or_default()
}

fn to_jstring(env: &JNIEnv, val: String) -> jstring {
    env.new_string(val)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

fn err_json(msg: &str) -> String {
    json!({ "ok": false, "error": msg }).to_string()
}

fn ok_json() -> String {
    json!({ "ok": true }).to_string()
}

#[no_mangle]
pub extern "system" fn Java_com_monoplay_app_NativeBridge_nativeInit(
    mut env: JNIEnv,
    _class: JClass,
    files_dir: JString,
) -> jstring {
    let dir = jstr_to_string(&mut env, &files_dir);
    if ENGINE.get().is_some() {
        return to_jstring(&env, ok_json());
    }
    match AppEngine::open(PathBuf::from(dir)) {
        Ok(engine) => {
            let _ = ENGINE.set(Mutex::new(engine));
            to_jstring(&env, ok_json())
        }
        Err(e) => to_jstring(&env, err_json(&e)),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_monoplay_app_NativeBridge_nativeGetLibraryJson(
    env: JNIEnv,
    _class: JClass,
) -> jstring {
    let out = with_engine(|e| Ok(e.library_json())).unwrap_or_else(|_| "{}".to_string());
    to_jstring(&env, out)
}

#[no_mangle]
pub extern "system" fn Java_com_monoplay_app_NativeBridge_nativeGetPlaylistTracksJson(
    mut env: JNIEnv,
    _class: JClass,
    playlist_id: JString,
) -> jstring {
    let pid = jstr_to_string(&mut env, &playlist_id);
    let out = with_engine(|e| Ok(e.playlist_tracks_json(&pid)))
        .unwrap_or_else(|_| "[]".to_string());
    to_jstring(&env, out)
}

/// Allocates a destination internal `.mp3` path for Java SAF stream copy.
#[no_mangle]
pub extern "system" fn Java_com_monoplay_app_NativeBridge_nativeAllocateImportSlot(
    env: JNIEnv,
    _class: JClass,
) -> jstring {
    let out = with_engine(|e| {
        let (id, file_name, path) = e.store.allocate_track_file();
        Ok(json!({
            "ok": true,
            "id": id,
            "file_name": file_name,
            "path": path.to_string_lossy(),
        })
        .to_string())
    })
    .unwrap_or_else(|e| err_json(&e));
    to_jstring(&env, out)
}

#[no_mangle]
pub extern "system" fn Java_com_monoplay_app_NativeBridge_nativeFinalizeImport(
    mut env: JNIEnv,
    _class: JClass,
    track_id: JString,
    file_name: JString,
    suggested_name: JString,
    playlist_id: JString,
) -> jstring {
    let id = jstr_to_string(&mut env, &track_id);
    let fname = jstr_to_string(&mut env, &file_name);
    let sname = jstr_to_string(&mut env, &suggested_name);
    let pid = jstr_to_string(&mut env, &playlist_id);

    let out = with_engine(|e| {
        let target = if pid.is_empty() {
            None
        } else {
            Some(pid.as_str())
        };
        let track = e.store.register_track(id, fname, &sname, target)?;
        e.refresh_active_queue_keep_current();
        Ok(json!({ "ok": true, "track": track }).to_string())
    })
    .unwrap_or_else(|e| err_json(&e));
    to_jstring(&env, out)
}

#[no_mangle]
pub extern "system" fn Java_com_monoplay_app_NativeBridge_nativeRenameTrack(
    mut env: JNIEnv,
    _class: JClass,
    track_id: JString,
    new_title: JString,
) -> jstring {
    let tid = jstr_to_string(&mut env, &track_id);
    let title = jstr_to_string(&mut env, &new_title);
    let out = with_engine(|e| {
        let track = e.store.rename_track(&tid, &title)?;
        Ok(json!({ "ok": true, "track": track }).to_string())
    })
    .unwrap_or_else(|e| err_json(&e));
    to_jstring(&env, out)
}

#[no_mangle]
pub extern "system" fn Java_com_monoplay_app_NativeBridge_nativeDeleteTrack(
    mut env: JNIEnv,
    _class: JClass,
    track_id: JString,
) -> jstring {
    let tid = jstr_to_string(&mut env, &track_id);
    let out = with_engine(|e| {
        let is_current = e
            .playback
            .current_index
            .and_then(|i| e.playback.queue.get(i))
            .map(|id| id == &tid)
            .unwrap_or(false);
        e.store.delete_track_permanently(&tid)?;
        if is_current {
            e.stop();
        }
        e.refresh_active_queue_keep_current();
        Ok(ok_json())
    })
    .unwrap_or_else(|e| err_json(&e));
    to_jstring(&env, out)
}

#[no_mangle]
pub extern "system" fn Java_com_monoplay_app_NativeBridge_nativeSetTrackCover(
    mut env: JNIEnv,
    _class: JClass,
    track_id: JString,
    source_path: JString,
) -> jstring {
    let tid = jstr_to_string(&mut env, &track_id);
    let source = PathBuf::from(jstr_to_string(&mut env, &source_path));
    let out = with_engine(|e| {
        e.store.set_track_cover(&tid, &source)?;
        Ok(ok_json())
    })
    .unwrap_or_else(|e| err_json(&e));
    to_jstring(&env, out)
}

#[no_mangle]
pub extern "system" fn Java_com_monoplay_app_NativeBridge_nativeRemoveTrackCover(
    mut env: JNIEnv,
    _class: JClass,
    track_id: JString,
) -> jstring {
    let tid = jstr_to_string(&mut env, &track_id);
    let out = with_engine(|e| {
        e.store.remove_track_cover(&tid)?;
        Ok(ok_json())
    })
    .unwrap_or_else(|e| err_json(&e));
    to_jstring(&env, out)
}

#[no_mangle]
pub extern "system" fn Java_com_monoplay_app_NativeBridge_nativeCreatePlaylist(
    mut env: JNIEnv,
    _class: JClass,
    name: JString,
) -> jstring {
    let pname = jstr_to_string(&mut env, &name);
    let out = with_engine(|e| {
        let pl = e.store.create_playlist(&pname)?;
        Ok(json!({ "ok": true, "playlist": pl }).to_string())
    })
    .unwrap_or_else(|e| err_json(&e));
    to_jstring(&env, out)
}

#[no_mangle]
pub extern "system" fn Java_com_monoplay_app_NativeBridge_nativeRenamePlaylist(
    mut env: JNIEnv,
    _class: JClass,
    playlist_id: JString,
    new_name: JString,
) -> jstring {
    let pid = jstr_to_string(&mut env, &playlist_id);
    let pname = jstr_to_string(&mut env, &new_name);
    let out = with_engine(|e| {
        e.store.rename_playlist(&pid, &pname)?;
        Ok(ok_json())
    })
    .unwrap_or_else(|e| err_json(&e));
    to_jstring(&env, out)
}

#[no_mangle]
pub extern "system" fn Java_com_monoplay_app_NativeBridge_nativeDeletePlaylist(
    mut env: JNIEnv,
    _class: JClass,
    playlist_id: JString,
) -> jstring {
    let pid = jstr_to_string(&mut env, &playlist_id);
    let out = with_engine(|e| {
        e.store.delete_playlist(&pid)?;
        if e.playback.active_playlist_id == pid {
            e.playback.active_playlist_id = ALL_PLAYLIST_ID.to_string();
            e.refresh_active_queue_keep_current();
        }
        Ok(ok_json())
    })
    .unwrap_or_else(|e| err_json(&e));
    to_jstring(&env, out)
}

#[no_mangle]
pub extern "system" fn Java_com_monoplay_app_NativeBridge_nativeAddTrackToPlaylist(
    mut env: JNIEnv,
    _class: JClass,
    playlist_id: JString,
    track_id: JString,
) -> jstring {
    let pid = jstr_to_string(&mut env, &playlist_id);
    let tid = jstr_to_string(&mut env, &track_id);
    let out = with_engine(|e| {
        e.store.add_track_to_playlist(&pid, &tid)?;
        if e.playback.active_playlist_id == pid {
            e.refresh_active_queue_keep_current();
        }
        Ok(ok_json())
    })
    .unwrap_or_else(|e| err_json(&e));
    to_jstring(&env, out)
}

#[no_mangle]
pub extern "system" fn Java_com_monoplay_app_NativeBridge_nativeRemoveTrackFromPlaylist(
    mut env: JNIEnv,
    _class: JClass,
    playlist_id: JString,
    track_id: JString,
) -> jstring {
    let pid = jstr_to_string(&mut env, &playlist_id);
    let tid = jstr_to_string(&mut env, &track_id);
    let out = with_engine(|e| {
        e.store.remove_track_from_playlist(&pid, &tid)?;
        if e.playback.active_playlist_id == pid || pid == ALL_PLAYLIST_ID {
            e.refresh_active_queue_keep_current();
        }
        Ok(ok_json())
    })
    .unwrap_or_else(|e| err_json(&e));
    to_jstring(&env, out)
}

#[no_mangle]
pub extern "system" fn Java_com_monoplay_app_NativeBridge_nativePlayTrack(
    mut env: JNIEnv,
    _class: JClass,
    playlist_id: JString,
    track_id: JString,
) -> jstring {
    let pid = jstr_to_string(&mut env, &playlist_id);
    let tid = jstr_to_string(&mut env, &track_id);
    let out = with_engine(|e| {
        e.play_from_playlist(&pid, &tid)?;
        Ok(ok_json())
    })
    .unwrap_or_else(|e| err_json(&e));
    to_jstring(&env, out)
}

#[no_mangle]
pub extern "system" fn Java_com_monoplay_app_NativeBridge_nativeTogglePlayPause(
    _env: JNIEnv,
    _class: JClass,
) -> jboolean {
    let playing = with_engine(|e| e.toggle_play_pause()).unwrap_or(false);
    if playing { JNI_TRUE } else { JNI_FALSE }
}

#[no_mangle]
pub extern "system" fn Java_com_monoplay_app_NativeBridge_nativePause(
    _env: JNIEnv,
    _class: JClass,
) {
    let _ = with_engine(|e| {
        e.pause();
        Ok(())
    });
}

#[no_mangle]
pub extern "system" fn Java_com_monoplay_app_NativeBridge_nativeResume(
    _env: JNIEnv,
    _class: JClass,
) {
    let _ = with_engine(|e| {
        e.resume();
        Ok(())
    });
}

#[no_mangle]
pub extern "system" fn Java_com_monoplay_app_NativeBridge_nativeStop(
    _env: JNIEnv,
    _class: JClass,
) {
    let _ = with_engine(|e| {
        e.stop();
        Ok(())
    });
}

#[no_mangle]
pub extern "system" fn Java_com_monoplay_app_NativeBridge_nativeNext(
    _env: JNIEnv,
    _class: JClass,
) -> jboolean {
    let playing = with_engine(|e| e.next_track(false)).unwrap_or(false);
    if playing { JNI_TRUE } else { JNI_FALSE }
}

#[no_mangle]
pub extern "system" fn Java_com_monoplay_app_NativeBridge_nativePrev(
    _env: JNIEnv,
    _class: JClass,
) -> jboolean {
    let playing = with_engine(|e| e.prev_track()).unwrap_or(false);
    if playing { JNI_TRUE } else { JNI_FALSE }
}

#[no_mangle]
pub extern "system" fn Java_com_monoplay_app_NativeBridge_nativeCycleRepeat(
    _env: JNIEnv,
    _class: JClass,
) -> jint {
    with_engine(|e| {
        let next = e.store.data.repeat_mode.cycle();
        e.store.set_repeat_mode(next)?;
        Ok(next.as_i32())
    })
    .unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_com_monoplay_app_NativeBridge_nativeSetRepeatMode(
    _env: JNIEnv,
    _class: JClass,
    mode: jint,
) -> jint {
    with_engine(|e| {
        let m = RepeatMode::from_i32(mode);
        e.store.set_repeat_mode(m)?;
        Ok(m.as_i32())
    })
    .unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_com_monoplay_app_NativeBridge_nativeSeekMs(
    _env: JNIEnv,
    _class: JClass,
    position_ms: jlong,
) -> jlong {
    let target = position_ms.max(0) as u64;
    with_engine(|e| e.seek_ms(target)).unwrap_or(0) as jlong
}

/// Pulls interleaved stereo i16 PCM frames into a caller-reused Java `short[]` buffer.
/// Return codes:
///   > 0 : number of i16 samples written
///     0 : paused or idle (caller should sleep briefly)
///    -1 : track ended and playlist finished (stop playback)
///    -2 : track automatically advanced to next track (refresh notification/metadata)
#[no_mangle]
pub extern "system" fn Java_com_monoplay_app_NativeBridge_nativeMoveTrack(
    mut env: JNIEnv,
    _class: JClass,
    playlist_id: JString,
    track_id: JString,
    to: jint,
) -> jstring {
    let pid = jstr_to_string(&mut env, &playlist_id);
    let tid = jstr_to_string(&mut env, &track_id);
    let out = with_engine(|e| {
        e.store.move_track(&pid, &tid, to.max(0) as usize)?;
        e.refresh_active_queue_keep_current();
        Ok(ok_json())
    })
    .unwrap_or_else(|e| err_json(&e));
    to_jstring(&env, out)
}

#[no_mangle]
pub extern "system" fn Java_com_monoplay_app_NativeBridge_nativeSampleRate(
    _env: JNIEnv,
    _class: JClass,
) -> jint {
    with_engine(|e| Ok(e.playback.last_sample_rate as jint)).unwrap_or(44_100)
}

/// Skips like a natural end of track, so the repeat mode is respected.
#[no_mangle]
pub extern "system" fn Java_com_monoplay_app_NativeBridge_nativeAutoNext(
    _env: JNIEnv,
    _class: JClass,
) -> jni::sys::jboolean {
    with_engine(|e| e.next_track(true)).unwrap_or(false) as jni::sys::jboolean
}

#[no_mangle]
pub extern "system" fn Java_com_monoplay_app_NativeBridge_nativeReadPcm(
    env: JNIEnv,
    _class: JClass,
    out_array: JShortArray,
) -> jint {
    let len = env.get_array_length(&out_array).unwrap_or(0) as usize;
    if len < 2 {
        return 0;
    }

    let clamped = len.min(8192) & !1;
    let mut temp = vec![0i16; clamped];

    let result = with_engine(|e| {
        if !e.playback.is_playing || e.playback.is_paused {
            return Ok(0);
        }
        let written = match e.playback.decoder.as_mut() {
            Some(dec) => dec.read_stereo_i16(&mut temp),
            None => return Ok(-1),
        };
        if written > 0 {
            return Ok(written as i32);
        }
        let is_eof = e
            .playback
            .decoder
            .as_ref()
            .map(|d| d.is_eof())
            .unwrap_or(true);
        if is_eof {
            if e.next_track(true)? {
                return Ok(-2);
            } else {
                return Ok(-1);
            }
        }
        Ok(0)
    })
    .unwrap_or(-1);

    if result > 0 {
        let count = result as usize;
        if env.set_short_array_region(&out_array, 0, &temp[..count]).is_err() {
            return 0;
        }
    }
    result
}

#[no_mangle]
pub extern "system" fn Java_com_monoplay_app_NativeBridge_nativeGetSnapshotJson(
    env: JNIEnv,
    _class: JClass,
) -> jstring {
    let out = with_engine(|e| {
        let snap: PlayerSnapshot = e.snapshot();
        serde_json::to_string(&snap).map_err(|err| err.to_string())
    })
    .unwrap_or_else(|_| "{}".to_string());
    to_jstring(&env, out)
}

#[no_mangle]
pub extern "system" fn Java_com_monoplay_app_NativeBridge_nativeCleanupAndGetStatsJson(
    env: JNIEnv,
    _class: JClass,
) -> jstring {
    let out = with_engine(|e| {
        let buf_bytes = e
            .playback
            .decoder
            .as_ref()
            .map(|d| d.buffer_bytes())
            .unwrap_or(0);
        let stats = e.store.cleanup_orphans_and_stats(buf_bytes);
        serde_json::to_string(&stats).map_err(|err| err.to_string())
    })
    .unwrap_or_else(|_| "{}".to_string());
    to_jstring(&env, out)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;
    use std::time::{SystemTime, UNIX_EPOCH};

    #[test]
    fn test_probe_mp3_and_store_import_do_not_panic() {
        let stamp = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_nanos();
        let dir = std::env::temp_dir().join(format!("monoplay_test_{stamp}"));
        let mut engine = AppEngine::open(dir.clone()).expect("open engine");

        // Write a tiny valid-looking dummy file (tests that MediaSourceStream 64KB never panics!)
        let (id, fname, path) = engine.store.allocate_track_file();
        fs::write(&path, vec![0xFFu8, 0xFB, 0x90, 0x64].repeat(128)).unwrap();
        let track = engine
            .store
            .register_track(id, fname, "bai_hat_test_tieng_viet.mp3", None)
            .expect("register track");
        assert_eq!(track.title, "bai hat test tieng viet");

        // Verify backwards compatibility when old library.json contains removed `discord` field.
        let legacy = json!({
            "version": 1,
            "tracks": [],
            "playlists": [],
            "repeat_mode": "all",
            "last_playlist_id": "all",
            "discord": { "mode": "disabled" },
            "next_seq": 2
        });
        fs::write(dir.join("library.json"), legacy.to_string()).unwrap();
        let reloaded = AppEngine::open(dir.clone()).expect("reopen legacy library.json");
        assert_eq!(reloaded.store.data.repeat_mode, RepeatMode::All);

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn test_streaming_decoder_open_handles_invalid_without_panic() {
        let stamp = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_nanos();
        let path = std::env::temp_dir().join(format!("monoplay_bad_{stamp}.mp3"));
        fs::write(&path, b"not a real mp3 file").unwrap();
        let res = StreamingDecoder::open(&path, 0);
        assert!(res.is_err());
        let _ = fs::remove_file(&path);
    }
}
