use std::fs::File;
use std::path::Path;
use symphonia::core::audio::SampleBuffer;
use symphonia::core::codecs::{Decoder, DecoderOptions, CODEC_TYPE_NULL};
use symphonia::core::errors::Error as SymphoniaError;
use symphonia::core::formats::{FormatOptions, FormatReader, SeekMode, SeekTo};
use symphonia::core::io::{MediaSourceStream, MediaSourceStreamOptions};
use symphonia::core::meta::{MetadataOptions, StandardTagKey};
use symphonia::core::probe::Hint;
use symphonia::core::units::Time;

/// Symphonia MediaSourceStream requires a power-of-2 buffer strictly > 32 KB (64 KB minimum).
const STREAM_BUF_SIZE: usize = 64 * 1024;
const DEFAULT_SAMPLE_RATE: u32 = 44_100;

pub struct TrackProbeMeta {
    pub title: Option<String>,
    pub artist: Option<String>,
    pub duration_ms: u64,
    pub sample_rate: u32,
}

/// Probes an MP3 file's ID3/tag metadata and duration without loading the file into RAM.
pub fn probe_mp3_meta(path: &Path, size_bytes: u64) -> TrackProbeMeta {
    let mut meta = TrackProbeMeta {
        title: None,
        artist: None,
        duration_ms: estimate_duration_ms(size_bytes, 128_000),
        sample_rate: DEFAULT_SAMPLE_RATE,
    };

    let Ok(file) = File::open(path) else {
        return meta;
    };
    let mss = MediaSourceStream::new(
        Box::new(file),
        MediaSourceStreamOptions {
            buffer_len: STREAM_BUF_SIZE,
        },
    );
    let mut hint = Hint::new();
    hint.with_extension("mp3");

    let Ok(mut probed) = symphonia::default::get_probe().format(
        &hint,
        mss,
        &FormatOptions::default(),
        &MetadataOptions::default(),
    ) else {
        return meta;
    };

    // Read container-level metadata (ID3v2 / ID3v1).
    if let Some(m) = probed.metadata.get() {
        if let Some(rev) = m.current() {
            extract_tags(rev.tags(), &mut meta);
        }
    }
    if let Some(rev) = probed.format.metadata().current() {
        extract_tags(rev.tags(), &mut meta);
    }

    if let Some(track) = probed
        .format
        .tracks()
        .iter()
        .find(|t| t.codec_params.codec != CODEC_TYPE_NULL)
    {
        let cp = &track.codec_params;
        if let Some(sr) = cp.sample_rate {
            meta.sample_rate = sr;
        }
        if let (Some(n_frames), Some(tb)) = (cp.n_frames, cp.time_base) {
            let time = tb.calc_time(n_frames);
            let ms = time.seconds.saturating_mul(1000)
                + (time.frac * 1000.0).round() as u64;
            if ms > 0 {
                meta.duration_ms = ms;
            }
        }
    }

    if let Some(ms) = scan_duration_ms(path) {
        meta.duration_ms = ms;
    }

    meta
}

fn extract_tags(tags: &[symphonia::core::meta::Tag], meta: &mut TrackProbeMeta) {
    for tag in tags {
        match tag.std_key {
            Some(StandardTagKey::TrackTitle) if meta.title.is_none() => {
                let s = tag.value.to_string().trim().to_string();
                if !s.is_empty() {
                    meta.title = Some(s);
                }
            }
            Some(StandardTagKey::Artist) if meta.artist.is_none() => {
                let s = tag.value.to_string().trim().to_string();
                if !s.is_empty() {
                    meta.artist = Some(s);
                }
            }
            _ => {}
        }
    }
}

/// Walks every MP3 frame header without decoding audio. A VBR file without a
/// Xing header otherwise gets a length guessed from its first frame.
fn scan_duration_ms(path: &Path) -> Option<u64> {
    let file = File::open(path).ok()?;
    let mss = MediaSourceStream::new(
        Box::new(file),
        MediaSourceStreamOptions {
            buffer_len: STREAM_BUF_SIZE,
        },
    );
    let mut hint = Hint::new();
    hint.with_extension("mp3");
    let mut format = symphonia::default::get_probe()
        .format(&hint, mss, &FormatOptions::default(), &MetadataOptions::default())
        .ok()?
        .format;
    let track = format
        .tracks()
        .iter()
        .find(|t| t.codec_params.codec != CODEC_TYPE_NULL)?;
    let track_id = track.id;
    let time_base = track.codec_params.time_base?;

    let mut frames = 0u64;
    while let Ok(packet) = format.next_packet() {
        if packet.track_id() == track_id {
            frames = frames.saturating_add(packet.dur());
        }
    }
    let time = time_base.calc_time(frames);
    let ms = time.seconds.saturating_mul(1000) + (time.frac * 1000.0).round() as u64;
    (ms > 0).then_some(ms)
}

fn estimate_duration_ms(size_bytes: u64, bitrate_bps: u64) -> u64 {
    if bitrate_bps == 0 {
        return 0;
    }
    (size_bytes.saturating_mul(8).saturating_mul(1000)) / bitrate_bps
}

/// Low-RAM streaming MP3 decoder producing interleaved stereo i16 PCM frames.
pub struct StreamingDecoder {
    format: Box<dyn FormatReader>,
    decoder: Box<dyn Decoder>,
    track_id: u32,
    sample_rate: u32,
    channels: usize,
    duration_ms: u64,
    position_ms: u64,
    /// Small leftover stereo i16 ring slice from the last decoded packet.
    pending: Vec<i16>,
    pending_pos: usize,
    /// Reused per-packet sample buffer.
    sample_buf: Option<SampleBuffer<i16>>,
    time_base_num: u64,
    time_base_den: u64,
    eof: bool,
}

impl StreamingDecoder {
    pub fn open(path: &Path, fallback_duration_ms: u64) -> Result<Self, String> {
        let file = File::open(path).map_err(|e| format!("Không mở được file MP3: {e}"))?;
        let size_bytes = file.metadata().map(|m| m.len()).unwrap_or(0);
        let mss = MediaSourceStream::new(
            Box::new(file),
            MediaSourceStreamOptions {
                buffer_len: STREAM_BUF_SIZE,
            },
        );
        let mut hint = Hint::new();
        hint.with_extension("mp3");

        let probed = symphonia::default::get_probe()
            .format(
                &hint,
                mss,
                &FormatOptions {
                    enable_gapless: true,
                    ..FormatOptions::default()
                },
                &MetadataOptions::default(),
            )
            .map_err(|e| format!("File MP3 không hợp lệ: {e}"))?;

        let format = probed.format;
        let track = format
            .tracks()
            .iter()
            .find(|t| t.codec_params.codec != CODEC_TYPE_NULL)
            .ok_or_else(|| "Không tìm thấy luồng âm thanh trong file".to_string())?;

        let track_id = track.id;
        let cp = track.codec_params.clone();
        let sample_rate = cp.sample_rate.unwrap_or(DEFAULT_SAMPLE_RATE);
        let channels = cp.channels.map(|c| c.count()).unwrap_or(2).max(1);
        let (time_base_num, time_base_den) = cp
            .time_base
            .map(|tb| (tb.numer as u64, tb.denom as u64))
            .unwrap_or((1, sample_rate as u64));

        let mut duration_ms = fallback_duration_ms;
        if let (Some(n_frames), Some(tb)) = (cp.n_frames, cp.time_base) {
            let t = tb.calc_time(n_frames);
            let ms = t.seconds.saturating_mul(1000) + (t.frac * 1000.0).round() as u64;
            if ms > 0 {
                duration_ms = ms;
            }
        }
        if let Some(ms) = scan_duration_ms(path) {
            duration_ms = ms;
        }
        if duration_ms == 0 {
            duration_ms = estimate_duration_ms(size_bytes, 128_000);
        }

        let decoder = symphonia::default::get_codecs()
            .make(&cp, &DecoderOptions::default())
            .map_err(|e| format!("Không khởi tạo được bộ giải mã MP3: {e}"))?;

        Ok(Self {
            format,
            decoder,
            track_id,
            sample_rate,
            channels,
            duration_ms,
            position_ms: 0,
            pending: Vec::with_capacity(4608),
            pending_pos: 0,
            sample_buf: None,
            time_base_num,
            time_base_den: time_base_den.max(1),
            eof: false,
        })
    }

    pub fn sample_rate(&self) -> u32 {
        self.sample_rate
    }

    pub fn duration_ms(&self) -> u64 {
        self.duration_ms
    }

    pub fn position_ms(&self) -> u64 {
        self.position_ms
    }

    pub fn is_eof(&self) -> bool {
        self.eof && self.pending_pos >= self.pending.len()
    }

    /// Rough RAM held by decoder buffers (bytes).
    pub fn buffer_bytes(&self) -> usize {
        STREAM_BUF_SIZE
            + self.pending.capacity() * std::mem::size_of::<i16>()
            + self
                .sample_buf
                .as_ref()
                .map(|b| b.capacity() * std::mem::size_of::<i16>())
                .unwrap_or(0)
    }

    pub fn seek_ms(&mut self, target_ms: u64) -> Result<u64, String> {
        let clamped = if self.duration_ms > 0 {
            target_ms.min(self.duration_ms.saturating_sub(100))
        } else {
            target_ms
        };
        let time = Time::new(clamped / 1000, ((clamped % 1000) as f64) / 1000.0);
        let seeked = self
            .format
            .seek(
                SeekMode::Accurate,
                SeekTo::Time {
                    time,
                    track_id: Some(self.track_id),
                },
            )
            .map_err(|e| format!("Lỗi tua bài: {e}"))?;

        self.decoder.reset();
        self.pending.clear();
        self.pending_pos = 0;
        self.eof = false;

        let actual_ms = ((seeked.actual_ts as u128)
            .saturating_mul(self.time_base_num as u128)
            .saturating_mul(1000))
            / (self.time_base_den as u128);
        self.position_ms = actual_ms as u64;
        Ok(self.position_ms)
    }

    /// Fills `out` with interleaved stereo i16 PCM samples.
    /// Returns number of i16 samples written (always even for stereo frames).
    /// Returns `0` on EOF.
    pub fn read_stereo_i16(&mut self, out: &mut [i16]) -> usize {
        let target = out.len() & !1;
        let mut written = 0;

        while written < target {
            if self.pending_pos < self.pending.len() {
                let avail = (self.pending.len() - self.pending_pos) & !1;
                let take = avail.min(target - written);
                out[written..written + take]
                    .copy_from_slice(&self.pending[self.pending_pos..self.pending_pos + take]);
                self.pending_pos += take;
                written += take;
                if self.pending_pos >= self.pending.len() {
                    self.pending.clear();
                    self.pending_pos = 0;
                }
                continue;
            }

            if self.eof {
                break;
            }

            if !self.decode_next_packet() {
                self.eof = true;
                break;
            }
        }

        written
    }

    fn decode_next_packet(&mut self) -> bool {
        loop {
            let packet = match self.format.next_packet() {
                Ok(p) => p,
                Err(SymphoniaError::IoError(ref e))
                    if e.kind() == std::io::ErrorKind::UnexpectedEof =>
                {
                    return false;
                }
                Err(SymphoniaError::ResetRequired) => {
                    self.decoder.reset();
                    continue;
                }
                Err(_) => return false,
            };

            if packet.track_id() != self.track_id {
                continue;
            }

            let decoded = match self.decoder.decode(&packet) {
                Ok(d) => d,
                Err(SymphoniaError::DecodeError(_)) => continue,
                Err(_) => return false,
            };

            let ts = packet.ts();
            let pos = ((ts as u128)
                .saturating_mul(self.time_base_num as u128)
                .saturating_mul(1000))
                / (self.time_base_den as u128);
            self.position_ms = pos as u64;

            let spec = *decoded.spec();
            let src_channels = spec.channels.count().max(1);
            self.channels = src_channels;
            self.sample_rate = spec.rate;
            let needed = decoded.capacity() as u64;

            let buf = match &mut self.sample_buf {
                Some(b) if b.capacity() >= needed as usize => b,
                slot => {
                    *slot = Some(SampleBuffer::<i16>::new(needed, spec));
                    slot.as_mut().unwrap()
                }
            };

            buf.copy_interleaved_ref(decoded);
            let samples = buf.samples();
            if samples.is_empty() {
                continue;
            }

            self.pending.clear();
            self.pending_pos = 0;

            match src_channels {
                1 => {
                    self.pending.reserve(samples.len() * 2);
                    for &s in samples {
                        self.pending.push(s);
                        self.pending.push(s);
                    }
                }
                2 => {
                    self.pending.extend_from_slice(samples);
                }
                n => {
                    let frames = samples.len() / n;
                    self.pending.reserve(frames * 2);
                    for f in 0..frames {
                        self.pending.push(samples[f * n]);
                        self.pending.push(samples[f * n + 1]);
                    }
                }
            }
            return true;
        }
    }
}
