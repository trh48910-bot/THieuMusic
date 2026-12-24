use crate::audio::probe_mp3_meta;
use crate::model::{
    now_ms, LibraryData, Playlist, RepeatMode, StorageStats, Track, ALL_PLAYLIST_ID,
};
use std::collections::HashSet;
use std::fs;
use std::path::{Path, PathBuf};

pub struct LibraryStore {
    base_dir: PathBuf,
    tracks_dir: PathBuf,
    covers_dir: PathBuf,
    db_path: PathBuf,
    pub data: LibraryData,
}

impl LibraryStore {
    pub fn open(base_dir: &Path) -> Result<Self, String> {
        let tracks_dir = base_dir.join("tracks");
        fs::create_dir_all(&tracks_dir)
            .map_err(|e| format!("Không tạo được thư mục lưu nhạc: {e}"))?;

        let covers_dir = base_dir.join("covers");
        fs::create_dir_all(&covers_dir)
            .map_err(|e| format!("Không tạo được thư mục ảnh bìa: {e}"))?;

        let db_path = base_dir.join("library.json");
        let data = if db_path.exists() {
            match fs::read_to_string(&db_path) {
                Ok(raw) => serde_json::from_str::<LibraryData>(&raw).unwrap_or_default(),
                Err(_) => LibraryData::default(),
            }
        } else {
            LibraryData::default()
        };

        let mut store = Self {
            base_dir: base_dir.to_path_buf(),
            tracks_dir,
            covers_dir,
            db_path,
            data,
        };
        store.ensure_valid_playlist();
        Ok(store)
    }

    pub fn track_path(&self, track: &Track) -> PathBuf {
        self.tracks_dir.join(&track.file_name)
    }

    pub fn allocate_track_file(&mut self) -> (String, String, PathBuf) {
        let seq = self.data.next_seq;
        self.data.next_seq += 1;
        let id = format!("t_{seq}");
        let file_name = format!("{id}.mp3");
        let path = self.tracks_dir.join(&file_name);
        (id, file_name, path)
    }

    pub fn save(&self) -> Result<(), String> {
        let json = serde_json::to_string(&self.data)
            .map_err(|e| format!("Lỗi mã hóa dữ liệu: {e}"))?;
        let tmp = self.base_dir.join("library.json.tmp");
        fs::write(&tmp, json.as_bytes()).map_err(|e| format!("Lỗi ghi dữ liệu: {e}"))?;
        fs::rename(&tmp, &self.db_path).map_err(|e| format!("Lỗi lưu dữ liệu: {e}"))?;
        Ok(())
    }

    fn ensure_valid_playlist(&mut self) {
        if self.data.last_playlist_id != ALL_PLAYLIST_ID
            && !self
                .data
                .playlists
                .iter()
                .any(|p| p.id == self.data.last_playlist_id)
        {
            self.data.last_playlist_id = ALL_PLAYLIST_ID.to_string();
        }
    }

    /// Registers an already-copied `.mp3` file under `tracks_dir`.
    pub fn register_track(
        &mut self,
        id: String,
        file_name: String,
        suggested_name: &str,
        target_playlist_id: Option<&str>,
    ) -> Result<Track, String> {
        let path = self.tracks_dir.join(&file_name);
        let size_bytes = fs::metadata(&path)
            .map_err(|e| format!("Không đọc được file đã nhập: {e}"))?
            .len();
        if size_bytes == 0 {
            let _ = fs::remove_file(&path);
            return Err("File MP3 trống".to_string());
        }

        let clean_fallback = clean_file_title(suggested_name);
        let meta = probe_mp3_meta(&path, size_bytes);
        let title = meta
            .title
            .filter(|t| !t.trim().is_empty())
            .unwrap_or(clean_fallback);
        let artist = meta
            .artist
            .filter(|a| !a.trim().is_empty())
            .unwrap_or_else(|| "MP3 nội bộ".to_string());

        let track = Track {
            id: id.clone(),
            title,
            artist,
            file_name,
            duration_ms: meta.duration_ms,
            size_bytes,
            added_at_ms: now_ms(),
            cover_file: String::new(),
        };
        self.data.tracks.push(track.clone());

        if let Some(pid) = target_playlist_id {
            if pid != ALL_PLAYLIST_ID {
                if let Some(pl) = self.data.playlists.iter_mut().find(|p| p.id == pid) {
                    if !pl.track_ids.contains(&id) {
                        pl.track_ids.push(id);
                    }
                }
            }
        }

        self.save()?;
        Ok(track)
    }

    pub fn rename_track(&mut self, track_id: &str, new_title: &str) -> Result<Track, String> {
        let trimmed = new_title.trim();
        if trimmed.is_empty() {
            return Err("Tên bài hát không được để trống".to_string());
        }
        let updated = {
            let t = self
                .data
                .tracks
                .iter_mut()
                .find(|t| t.id == track_id)
                .ok_or_else(|| "Không tìm thấy bài hát".to_string())?;
            t.title = trimmed.chars().take(120).collect();
            t.clone()
        };
        self.save()?;
        Ok(updated)
    }

    pub fn delete_track_permanently(&mut self, track_id: &str) -> Result<(), String> {
        let idx = self
            .data
            .tracks
            .iter()
            .position(|t| t.id == track_id)
            .ok_or_else(|| "Không tìm thấy bài hát".to_string())?;
        let removed = self.data.tracks.remove(idx);

        for pl in &mut self.data.playlists {
            pl.track_ids.retain(|id| id != track_id);
        }

        let path = self.track_path(&removed);
        let _ = fs::remove_file(path);
        self.remove_cover_file(&removed.cover_file);
        self.save()
    }

    fn remove_cover_file(&self, cover_file: &str) {
        if !cover_file.is_empty() {
            let _ = fs::remove_file(self.covers_dir.join(cover_file));
        }
    }

    /// Takes ownership of an already-encoded JPEG at `source`. The old cover is
    /// deleted only after the new one is recorded on disk.
    pub fn set_track_cover(&mut self, track_id: &str, source: &Path) -> Result<(), String> {
        let idx = self
            .data
            .tracks
            .iter()
            .position(|t| t.id == track_id)
            .ok_or_else(|| "Không tìm thấy bài hát".to_string())?;
        if fs::metadata(source).map(|m| m.len()).unwrap_or(0) == 0 {
            return Err("Ảnh bìa trống".to_string());
        }
        // A new name per change keeps image caches from serving the old picture.
        let mut stamp = now_ms();
        let mut name = format!("{track_id}_{stamp}.jpg");
        while self.covers_dir.join(&name).exists() {
            stamp += 1;
            name = format!("{track_id}_{stamp}.jpg");
        }
        let dest = self.covers_dir.join(&name);
        fs::rename(source, &dest).map_err(|e| format!("Lỗi lưu ảnh bìa: {e}"))?;

        let old = std::mem::replace(&mut self.data.tracks[idx].cover_file, name);
        if let Err(e) = self.save() {
            self.data.tracks[idx].cover_file = old;
            let _ = fs::remove_file(dest);
            return Err(e);
        }
        self.remove_cover_file(&old);
        Ok(())
    }

    pub fn remove_track_cover(&mut self, track_id: &str) -> Result<(), String> {
        let idx = self
            .data
            .tracks
            .iter()
            .position(|t| t.id == track_id)
            .ok_or_else(|| "Không tìm thấy bài hát".to_string())?;
        let old = std::mem::take(&mut self.data.tracks[idx].cover_file);
        if let Err(e) = self.save() {
            self.data.tracks[idx].cover_file = old;
            return Err(e);
        }
        self.remove_cover_file(&old);
        Ok(())
    }

    pub fn create_playlist(&mut self, name: &str) -> Result<Playlist, String> {
        let trimmed = name.trim();
        if trimmed.is_empty() {
            return Err("Tên playlist không được để trống".to_string());
        }
        let seq = self.data.next_seq;
        self.data.next_seq += 1;
        let pl = Playlist {
            id: format!("p_{seq}"),
            name: trimmed.chars().take(80).collect(),
            track_ids: Vec::new(),
            created_at_ms: now_ms(),
        };
        self.data.playlists.push(pl.clone());
        self.save()?;
        Ok(pl)
    }

    pub fn rename_playlist(&mut self, playlist_id: &str, new_name: &str) -> Result<(), String> {
        if playlist_id == ALL_PLAYLIST_ID {
            return Err("Không thể đổi tên playlist mặc định".to_string());
        }
        let trimmed = new_name.trim();
        if trimmed.is_empty() {
            return Err("Tên playlist không được để trống".to_string());
        }
        let pl = self
            .data
            .playlists
            .iter_mut()
            .find(|p| p.id == playlist_id)
            .ok_or_else(|| "Không tìm thấy playlist".to_string())?;
        pl.name = trimmed.chars().take(80).collect();
        self.save()
    }

    pub fn delete_playlist(&mut self, playlist_id: &str) -> Result<(), String> {
        if playlist_id == ALL_PLAYLIST_ID {
            return Err("Không thể xóa playlist mặc định".to_string());
        }
        self.data.playlists.retain(|p| p.id != playlist_id);
        self.ensure_valid_playlist();
        self.save()
    }

    pub fn add_track_to_playlist(
        &mut self,
        playlist_id: &str,
        track_id: &str,
    ) -> Result<(), String> {
        if playlist_id == ALL_PLAYLIST_ID {
            return Ok(());
        }
        if !self.data.tracks.iter().any(|t| t.id == track_id) {
            return Err("Không tìm thấy bài hát".to_string());
        }
        let pl = self
            .data
            .playlists
            .iter_mut()
            .find(|p| p.id == playlist_id)
            .ok_or_else(|| "Không tìm thấy playlist".to_string())?;
        if !pl.track_ids.iter().any(|id| id == track_id) {
            pl.track_ids.push(track_id.to_string());
            self.save()?;
        }
        Ok(())
    }

    pub fn remove_track_from_playlist(
        &mut self,
        playlist_id: &str,
        track_id: &str,
    ) -> Result<(), String> {
        if playlist_id == ALL_PLAYLIST_ID {
            return self.delete_track_permanently(track_id);
        }
        let pl = self
            .data
            .playlists
            .iter_mut()
            .find(|p| p.id == playlist_id)
            .ok_or_else(|| "Không tìm thấy playlist".to_string())?;
        pl.track_ids.retain(|id| id != track_id);
        self.save()
    }

    pub fn move_track(&mut self, playlist_id: &str, track_id: &str, to: usize) -> Result<(), String> {
        if playlist_id == ALL_PLAYLIST_ID {
            let from = self.data.tracks.iter().position(|t| t.id == track_id)
                .ok_or_else(|| "Không tìm thấy bài hát".to_string())?;
            let track = self.data.tracks.remove(from);
            let to = to.min(self.data.tracks.len());
            self.data.tracks.insert(to, track);
        } else {
            let pl = self.data.playlists.iter_mut().find(|p| p.id == playlist_id)
                .ok_or_else(|| "Không tìm thấy playlist".to_string())?;
            let from = pl.track_ids.iter().position(|id| id == track_id)
                .ok_or_else(|| "Bài hát không nằm trong playlist này".to_string())?;
            let id = pl.track_ids.remove(from);
            let to = to.min(pl.track_ids.len());
            pl.track_ids.insert(to, id);
        }
        self.save()
    }

    pub fn playlist_name(&self, playlist_id: &str) -> String {
        if playlist_id == ALL_PLAYLIST_ID {
            return "Tất cả bài hát".to_string();
        }
        self.data
            .playlists
            .iter()
            .find(|p| p.id == playlist_id)
            .map(|p| p.name.clone())
            .unwrap_or_else(|| "Tất cả bài hát".to_string())
    }

    pub fn playlist_track_ids(&self, playlist_id: &str) -> Vec<String> {
        if playlist_id == ALL_PLAYLIST_ID {
            return self.data.tracks.iter().map(|t| t.id.clone()).collect();
        }
        let valid: HashSet<&str> = self.data.tracks.iter().map(|t| t.id.as_str()).collect();
        self.data
            .playlists
            .iter()
            .find(|p| p.id == playlist_id)
            .map(|p| {
                p.track_ids
                    .iter()
                    .filter(|id| valid.contains(id.as_str()))
                    .cloned()
                    .collect()
            })
            .unwrap_or_default()
    }

    pub fn find_track(&self, track_id: &str) -> Option<&Track> {
        self.data.tracks.iter().find(|t| t.id == track_id)
    }

    pub fn set_repeat_mode(&mut self, mode: RepeatMode) -> Result<(), String> {
        self.data.repeat_mode = mode;
        self.save()
    }

    pub fn set_last_playlist(&mut self, playlist_id: &str) {
        if playlist_id == ALL_PLAYLIST_ID
            || self.data.playlists.iter().any(|p| p.id == playlist_id)
        {
            self.data.last_playlist_id = playlist_id.to_string();
            let _ = self.save();
        }
    }

    pub fn total_storage_bytes(&self) -> u64 {
        self.data.tracks.iter().map(|t| t.size_bytes).sum()
    }

    pub fn cleanup_orphans_and_stats(&self, pcm_buffer_bytes: usize) -> StorageStats {
        let valid_files: HashSet<&str> =
            self.data.tracks.iter().map(|t| t.file_name.as_str()).collect();
        let mut tracks_bytes = 0u64;
        let mut orphan_files_removed = 0usize;
        let mut orphan_bytes_freed = 0u64;

        if let Ok(entries) = fs::read_dir(&self.tracks_dir) {
            for entry in entries.flatten() {
                let path = entry.path();
                if !path.is_file() {
                    continue;
                }
                let size = entry.metadata().map(|m| m.len()).unwrap_or(0);
                let name = entry.file_name().to_string_lossy().to_string();
                if valid_files.contains(name.as_str()) {
                    tracks_bytes = tracks_bytes.saturating_add(size);
                } else if fs::remove_file(&path).is_ok() {
                    orphan_files_removed += 1;
                    orphan_bytes_freed = orphan_bytes_freed.saturating_add(size);
                }
            }
        }

        let metadata_bytes = fs::metadata(&self.db_path).map(|m| m.len()).unwrap_or(0);
        StorageStats {
            track_count: self.data.tracks.len(),
            playlist_count: self.data.playlists.len(),
            tracks_bytes,
            metadata_bytes,
            orphan_files_removed,
            orphan_bytes_freed,
            pcm_buffer_bytes,
        }
    }
}

fn clean_file_title(raw: &str) -> String {
    let name = raw
        .rsplit(['/', '\\'])
        .next()
        .unwrap_or(raw)
        .trim();
    let without_ext = if name.to_ascii_lowercase().ends_with(".mp3") {
        &name[..name.len() - 4]
    } else {
        name
    };
    let cleaned = without_ext.replace('_', " ").trim().to_string();
    if cleaned.is_empty() {
        "Bài hát mới".to_string()
    } else {
        cleaned.chars().take(120).collect()
    }
}
