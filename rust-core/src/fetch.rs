//! Link -> MP3. TikTok goes through tikwm.com, YouTube through a cobalt instance.
//! Nothing here takes the engine lock, so playback keeps running while downloading.
use crate::{err_json, jstr_to_string, ok_json, to_jstring};
use jni::objects::{JClass, JString};
use jni::sys::jstring;
use jni::JNIEnv;
use serde_json::{json, Value};
use std::io::{Read, Write};
use std::time::Duration;

const MAX_BYTES: u64 = 60 * 1024 * 1024;

#[derive(Debug, PartialEq)]
enum Source {
    TikTok,
    YouTube,
}

/// Picks the first TikTok/YouTube URL out of pasted share text.
fn find_link(text: &str) -> Option<(Source, &str)> {
    text.split_whitespace().find_map(|word| {
        let url = &word[word.find("https://")?..];
        let host = url[8..].split(['/', '?', '#']).next()?.to_ascii_lowercase();
        let is = |d: &str| host == d || host.ends_with(&format!(".{d}"));
        if is("tiktok.com") {
            Some((Source::TikTok, url))
        } else if is("youtube.com") || is("youtu.be") {
            Some((Source::YouTube, url))
        } else {
            None
        }
    })
}

fn is_mp3(head: &[u8]) -> bool {
    head.starts_with(b"ID3")
        || (head.len() > 1 && head[0] == 0xFF && head[1] & 0xE0 == 0xE0 && head[1] & 0x06 == 0x02)
}

fn agent() -> ureq::Agent {
    ureq::AgentBuilder::new()
        .timeout_connect(Duration::from_secs(15))
        .timeout_read(Duration::from_secs(90))
        .user_agent("HieuMusic/1.5")
        .build()
}

fn read_json(resp: ureq::Response) -> Result<Value, String> {
    let text = resp.into_string().map_err(|e| format!("Lỗi mạng: {e}"))?;
    serde_json::from_str(&text).map_err(|_| "Máy chủ trả về dữ liệu lạ".to_string())
}

fn str_at<'a>(v: &'a Value, ptr: &str) -> &'a str {
    v.pointer(ptr).and_then(Value::as_str).unwrap_or("").trim()
}

fn probe_tiktok(url: &str) -> Result<Value, String> {
    let resp = agent()
        .get("https://www.tikwm.com/api/")
        .query("url", url)
        .call()
        .map_err(|e| format!("Không lấy được TikTok: {e}"))?;
    let v = read_json(resp)?;
    if v["code"].as_i64() != Some(0) {
        return Err(format!("TikTok: {}", str_at(&v, "/msg")));
    }
    let absolute = |s: &str| {
        if s.starts_with('/') {
            format!("https://www.tikwm.com{s}")
        } else {
            s.to_string()
        }
    };
    let audio = str_at(&v, "/data/music");
    if audio.is_empty() {
        return Err("Video này không có âm thanh".into());
    }
    let song = str_at(&v, "/data/music_info/title");
    let lower = song.to_lowercase();
    let generic = song.is_empty()
        || lower.starts_with("original sound")
        || lower.starts_with("nhạc nền");
    let title = if generic { str_at(&v, "/data/title") } else { song };
    Ok(json!({
        "ok": true, "source": "tiktok",
        "title": title.chars().take(120).collect::<String>(),
        "audio_url": absolute(audio),
        "cover_url": absolute(str_at(&v, "/data/cover")),
    }))
}

fn probe_youtube(url: &str, api: &str, key: &str) -> Result<Value, String> {
    if api.is_empty() {
        return Err("Chưa cấu hình COBALT_URL nên chưa tải được YouTube".into());
    }
    let mut req = agent()
        .post(api)
        .set("Accept", "application/json")
        .set("Content-Type", "application/json");
    if !key.is_empty() {
        req = req.set("Authorization", &format!("Api-Key {key}"));
    }
    let body = json!({ "url": url, "downloadMode": "audio", "audioFormat": "mp3" });
    let v = match req.send_string(&body.to_string()) {
        Ok(r) | Err(ureq::Error::Status(_, r)) => read_json(r)?,
        Err(e) => return Err(format!("Không gọi được cobalt: {e}")),
    };
    if !matches!(str_at(&v, "/status"), "tunnel" | "redirect") {
        return Err(format!("cobalt: {} {}", str_at(&v, "/status"), str_at(&v, "/error/code")));
    }
    let oembed = agent()
        .get("https://www.youtube.com/oembed")
        .query("url", url)
        .query("format", "json")
        .call()
        .ok()
        .and_then(|r| read_json(r).ok())
        .unwrap_or(Value::Null);
    let mut title = str_at(&oembed, "/title").to_string();
    if title.is_empty() {
        title = str_at(&v, "/filename").trim_end_matches(".mp3").to_string();
    }
    Ok(json!({
        "ok": true, "source": "youtube", "title": title,
        "audio_url": str_at(&v, "/url"),
        "cover_url": str_at(&oembed, "/thumbnail_url"),
    }))
}

fn download(url: &str, dest: &str, audio: bool) -> Result<(), String> {
    let resp = agent().get(url).call().map_err(|e| format!("Tải lỗi: {e}"))?;
    let expected: Option<u64> = resp.header("Content-Length").and_then(|s| s.parse().ok());
    let mut reader = resp.into_reader().take(MAX_BYTES + 1);
    let mut head = [0u8; 3];
    reader.read_exact(&mut head).map_err(|_| "File tải về trống".to_string())?;
    if audio && !is_mp3(&head) {
        return Err("Nguồn không trả về file MP3".into());
    }
    let io = |e: std::io::Error| format!("Lỗi ghi file: {e}");
    let mut file = std::fs::File::create(dest).map_err(io)?;
    file.write_all(&head).map_err(io)?;
    let total = 3 + std::io::copy(&mut reader, &mut file).map_err(io)?;
    if total > MAX_BYTES {
        return Err("File quá lớn (trên 60 MB)".into());
    }
    if expected.is_some_and(|n| n != total) {
        return Err("Tải bị đứt giữa chừng".into());
    }
    Ok(())
}

#[no_mangle]
pub extern "system" fn Java_com_monoplay_app_NativeBridge_nativeProbeLink(
    mut env: JNIEnv,
    _class: JClass,
    text: JString,
    api: JString,
    key: JString,
) -> jstring {
    let text = jstr_to_string(&mut env, &text);
    let api = jstr_to_string(&mut env, &api);
    let key = jstr_to_string(&mut env, &key);
    let out = match find_link(&text) {
        Some((Source::TikTok, url)) => probe_tiktok(url),
        Some((Source::YouTube, url)) => probe_youtube(url, api.trim(), key.trim()),
        None => Err("Không thấy link TikTok hoặc YouTube".into()),
    };
    to_jstring(&env, out.map_or_else(|e| err_json(&e), |v| v.to_string()))
}

#[no_mangle]
pub extern "system" fn Java_com_monoplay_app_NativeBridge_nativeDownload(
    mut env: JNIEnv,
    _class: JClass,
    url: JString,
    dest: JString,
    audio: jni::sys::jboolean,
) -> jstring {
    let url = jstr_to_string(&mut env, &url);
    let dest = jstr_to_string(&mut env, &dest);
    let out = download(&url, &dest, audio != 0);
    if out.is_err() {
        let _ = std::fs::remove_file(&dest);
    }
    to_jstring(&env, out.map_or_else(|e| err_json(&e), |_| ok_json()))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn links() {
        let (s, u) = find_link("xem nè https://vt.tiktok.com/ZS1/ hay").unwrap();
        assert_eq!((s, u), (Source::TikTok, "https://vt.tiktok.com/ZS1/"));
        assert_eq!(find_link("https://youtu.be/abc").unwrap().0, Source::YouTube);
        assert!(find_link("https://eviltiktok.com/x").is_none());
    }

    #[test]
    fn mp3_sniff() {
        assert!(is_mp3(b"ID3") && is_mp3(&[0xFF, 0xFB, 0x90]));
        assert!(!is_mp3(&[0xFF, 0xF1, 0x50]) && !is_mp3(b"<ht"));
    }
}
