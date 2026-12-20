mod auth;
mod scenes;

use libresoda::model::Song;
use libresoda::soda::signature::HttpSignature;
use libresoda::{AppCredentials, Soda};
use serde_json::{json, Value};
use std::collections::VecDeque;
use std::env;
use std::fs::File;
use std::io::{self, Read, Seek, SeekFrom};
use std::net::SocketAddr;
use std::path::PathBuf;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use tempfile::TempDir;
use tiny_http::{Header, Method, Request, Response, Server, StatusCode};
use url::Url;

const CACHE_ITEMS: usize = 3;
const MAX_TRACK_BYTES: u64 = 64 * 1024 * 1024;
const HTTP_WORKERS: usize = 4;

struct CachedAudio {
    id: String,
    file: PathBuf,
    content_type: &'static str,
    preview: bool,
    _directory: TempDir,
}

struct Bridge {
    soda: Soda,
    token: String,
    can_search: bool,
    cache: Mutex<VecDeque<CachedAudio>>,
    resolving: Mutex<()>,
    session_epoch: AtomicU64,
    auth: Mutex<auth::Auth>,
    sms_provider: Option<auth::SmsProvider>,
    first_use: u64,
}

fn main() -> Result<(), Box<dyn std::error::Error + Send + Sync>> {
    let address: SocketAddr = env::var("QISHUI_BRIDGE_BIND")
        .unwrap_or_else(|_| "127.0.0.1:8787".into())
        .parse()?;
    if !address.ip().is_loopback() {
        return Err("bind the bridge to loopback and use an HTTPS reverse proxy".into());
    }
    let token = env::var("QISHUI_BRIDGE_TOKEN").unwrap_or_default();
    if !(16..=256).contains(&token.len()) || !token.bytes().all(|byte| byte.is_ascii_graphic()) {
        return Err(
            "QISHUI_BRIDGE_TOKEN must contain 16–256 printable ASCII characters without spaces"
                .into(),
        );
    }

    let soda = Soda::new(env::var("SODA_COOKIE").unwrap_or_default());
    soda.set_quality_preference("medium");
    soda.enable_http_login();
    soda.set_app_credentials(AppCredentials {
        device_id: env::var("SODA_DEVICE_ID").unwrap_or_default(),
        iid: env::var("SODA_IID").unwrap_or_default(),
        fp: env::var("SODA_FP").unwrap_or_default(),
        ..Default::default()
    });
    let signer = HttpSignature::from_env();
    let can_search = signer.is_some();
    if let Some(signer) = signer {
        soda.set_signature_provider(Arc::new(signer));
    }
    let bridge = Arc::new(Bridge {
        soda,
        token,
        can_search,
        cache: Mutex::new(VecDeque::new()),
        resolving: Mutex::new(()),
        session_epoch: AtomicU64::new(0),
        auth: Mutex::new(auth::Auth::default()),
        sms_provider: auth::SmsProvider::configured(),
        first_use: scenes::start_time(),
    });
    let server = Arc::new(Server::http(address)?);
    eprintln!("Qishui car bridge listening on {address}");
    let workers = (0..HTTP_WORKERS)
        .map(|_| {
            let bridge = Arc::clone(&bridge);
            let server = Arc::clone(&server);
            std::thread::spawn(move || {
                for request in server.incoming_requests() {
                    bridge.handle(request);
                }
            })
        })
        .collect::<Vec<_>>();
    for worker in workers {
        worker.join().map_err(|_| "HTTP worker failed")?;
    }
    Ok(())
}

impl Bridge {
    fn handle(&self, request: Request) {
        let authorized = request.headers().iter().any(|header| {
            header.field.equiv("Authorization")
                && header
                    .value
                    .as_str()
                    .strip_prefix("Bearer ")
                    .is_some_and(|candidate| token_matches(&self.token, candidate))
        });
        if !authorized {
            return reply(request, 401, json!({"error": "Unauthorized"}));
        }
        let Ok(url) = Url::parse(&format!("http://localhost{}", request.url())) else {
            return reply(request, 400, json!({"error": "Invalid URL"}));
        };
        if url.path().starts_with("/v1/auth/") {
            return self.auth(request, url.path());
        }
        if !matches!(request.method(), Method::Get | Method::Head) {
            return reply(request, 405, json!({"error": "Method not allowed"}));
        }
        match url.path() {
            "/v1/account" if request.method() == &Method::Get => self.account(request),
            "/v1/scenes" if request.method() == &Method::Get => self.scene_catalog(request),
            "/v1/scenes/tracks" if request.method() == &Method::Get => {
                let id = url
                    .query_pairs()
                    .find(|(key, _)| key == "id")
                    .map(|(_, value)| value);
                self.scene_tracks(request, id.as_deref().unwrap_or(""))
            }
            "/v1/search" if request.method() == &Method::Get => {
                let keyword = url
                    .query_pairs()
                    .find(|(key, _)| key == "q")
                    .map(|(_, value)| value);
                let keyword = keyword.as_deref().unwrap_or("").trim();
                if keyword.is_empty() || keyword.chars().count() > 150 {
                    return reply(request, 400, json!({"error": "Invalid search term"}));
                }
                if !self.can_search {
                    return reply(
                        request,
                        503,
                        json!({"error": "Search signer is not configured"}),
                    );
                }
                match self.soda.search(keyword) {
                    Ok(songs) => {
                        let tracks: Vec<_> = songs.into_iter().take(20).filter(|song| {
                            is_track_id(&song.id)
                        }).map(|song| {
                            json!({"id": song.id, "name": song.name, "artist": song.artist})
                        }).collect();
                        reply(request, 200, json!({"tracks": tracks}));
                    }
                    Err(_) => {
                        eprintln!("[search] upstream failed");
                        reply(request, 503, json!({"error": "Upstream search failed"}));
                    }
                }
            }
            "/v1/play" if request.method() == &Method::Get => {
                let id = url
                    .query_pairs()
                    .find(|(key, _)| key == "id")
                    .map(|(_, value)| value);
                let id = id.as_deref().unwrap_or("");
                if !is_track_id(id) {
                    return reply(request, 400, json!({"error": "Invalid track ID"}));
                }
                let (status, body) = self.resolve(id);
                reply(request, status, body);
            }
            path if path.starts_with("/v1/audio/") => self.audio(request, &path[10..]),
            _ => reply(request, 404, json!({"error": "Unknown route"})),
        }
    }

    fn resolve(&self, id: &str) -> (u16, Value) {
        let Ok(_slot) = self.resolving.try_lock() else {
            return (
                503,
                json!({"error": "The bridge is preparing another track"}),
            );
        };
        let epoch = self.session_epoch.load(Ordering::SeqCst);
        let mut cache = self.cache.lock().unwrap();
        if let Some(index) = cache.iter().position(|entry| entry.id == id) {
            let entry = cache.remove(index).unwrap();
            let response = cached_response(&entry);
            cache.push_back(entry);
            return (200, response);
        }
        drop(cache);

        let song = Song {
            id: id.into(),
            ..Default::default()
        };
        let Ok(info) = self.soda.get_download_info(&song) else {
            eprintln!("[play] resolve failed");
            return (503, json!({"error": "Upstream playback resolution failed"}));
        };
        if self.session_epoch.load(Ordering::SeqCst) != epoch {
            return (409, json!({"error": "session_changed"}));
        }
        if info.play_auth.trim().is_empty() {
            if Url::parse(&info.url).is_ok_and(|url| {
                url.scheme() == "https"
                    && url.host().is_some()
                    && url.username().is_empty()
                    && url.password().is_none()
            }) {
                return (200, json!({"url": info.url, "preview": info.is_preview}));
            }
            return (
                502,
                json!({"error": "Upstream returned an unusable playback URL"}),
            );
        }
        if info.size > MAX_TRACK_BYTES as i64 {
            return (413, json!({"error": "Audio is too large for the bridge"}));
        }
        let Ok(directory) = tempfile::Builder::new().prefix("qishui-car-").tempdir() else {
            return (
                500,
                json!({"error": "Cannot allocate temporary audio storage"}),
            );
        };
        let file = directory.path().join("audio");
        let Ok(actual) = self.soda.download_with_info(&song, &file) else {
            return (503, json!({"error": "Upstream audio transfer failed"}));
        };
        if file
            .metadata()
            .map_or(true, |meta| meta.len() == 0 || meta.len() > MAX_TRACK_BYTES)
        {
            return (
                413,
                json!({"error": "Audio did not fit the temporary storage limit"}),
            );
        }
        let content_type = match actual.format.to_ascii_lowercase().as_str() {
            "m4a" | "mp4" | "aac" => "audio/mp4",
            "mp3" => "audio/mpeg",
            "flac" => "audio/flac",
            _ => "application/octet-stream",
        };
        let entry = CachedAudio {
            id: id.into(),
            file,
            content_type,
            preview: actual.is_preview,
            _directory: directory,
        };
        let response = cached_response(&entry);
        let mut cache = self.cache.lock().unwrap();
        if self.session_epoch.load(Ordering::SeqCst) != epoch {
            return (409, json!({"error": "session_changed"}));
        }
        if cache.len() == CACHE_ITEMS {
            cache.pop_front();
        }
        cache.push_back(entry);
        (200, response)
    }

    fn audio(&self, request: Request, id: &str) {
        let (mut file, content_type, size) = {
            let cache = self.cache.lock().unwrap();
            let Some(entry) = cache.iter().find(|entry| entry.id == id) else {
                return reply(
                    request,
                    404,
                    json!({"error": "Audio expired, resolve the track again"}),
                );
            };
            let Ok(file) = File::open(&entry.file) else {
                return reply(request, 404, json!({"error": "Audio unavailable"}));
            };
            let Ok(meta) = file.metadata() else {
                return reply(
                    request,
                    500,
                    json!({"error": "Cannot inspect cached audio"}),
                );
            };
            (file, entry.content_type, meta.len())
        };
        if size == 0 {
            return reply(request, 500, json!({"error": "Cached audio is empty"}));
        }
        let requested = request
            .headers()
            .iter()
            .find(|header| header.field.equiv("Range"));
        let (start, end, status) = match requested {
            None => (0, size - 1, 200),
            Some(header) => match byte_range(header.value.as_str(), size) {
                Some((start, end)) => (start, end, 206),
                None => {
                    let response = Response::empty(416)
                        .with_header(make_header("Content-Range", &format!("bytes */{size}")));
                    let _ = request.respond(response);
                    return;
                }
            },
        };
        if file.seek(SeekFrom::Start(start)).is_err() {
            return reply(request, 500, json!({"error": "Cannot seek audio"}));
        }
        let length = (end - start + 1) as usize;
        let reader: Box<dyn Read + Send> = if request.method() == &Method::Head {
            Box::new(io::empty())
        } else {
            Box::new(file.take(length as u64))
        };
        let mut headers = vec![
            make_header("Content-Type", content_type),
            make_header("Accept-Ranges", "bytes"),
            make_header("Cache-Control", "private, no-store"),
        ];
        if status == 206 {
            headers.push(make_header(
                "Content-Range",
                &format!("bytes {start}-{end}/{size}"),
            ));
        }
        let _ = request.respond(Response::new(
            StatusCode(status),
            headers,
            reader,
            Some(length),
            None,
        ));
    }
}

fn is_track_id(id: &str) -> bool {
    (10..=24).contains(&id.len()) && id.bytes().all(|byte| byte.is_ascii_digit())
}

fn token_matches(expected: &str, candidate: &str) -> bool {
    expected.len() == candidate.len()
        && expected
            .bytes()
            .zip(candidate.bytes())
            .fold(0, |different, (a, b)| different | (a ^ b))
            == 0
}

fn cached_response(entry: &CachedAudio) -> Value {
    json!({"path": format!("/v1/audio/{}", entry.id), "preview": entry.preview})
}

fn reply(request: Request, code: u16, value: Value) {
    let _ = request.respond(
        Response::from_string(value.to_string())
            .with_status_code(code)
            .with_header(make_header(
                "Content-Type",
                "application/json; charset=utf-8",
            ))
            .with_header(make_header("Cache-Control", "no-store")),
    );
}

fn make_header(name: &str, value: &str) -> Header {
    Header::from_bytes(name, value).expect("header generated from ASCII constants and numbers")
}

fn byte_range(header: &str, size: u64) -> Option<(u64, u64)> {
    let (start, end) = header.strip_prefix("bytes=")?.split_once('-')?;
    let last = size.checked_sub(1)?;
    if start.is_empty() {
        let suffix: u64 = end.parse().ok()?;
        return (suffix != 0).then(|| (size.saturating_sub(suffix), last));
    }
    let start: u64 = start.parse().ok()?;
    let end = if end.is_empty() {
        last
    } else {
        last.min(end.parse().ok()?)
    };
    (start <= end).then_some((start, end))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ranges_clip_and_reject_invalid_requests() {
        assert_eq!(byte_range("bytes=5-", 10), Some((5, 9)));
        assert_eq!(byte_range("bytes=-3", 10), Some((7, 9)));
        assert_eq!(byte_range("bytes=2-20", 10), Some((2, 9)));
        assert_eq!(byte_range("bytes=10-20", 10), None);
        assert_eq!(byte_range("bytes=-0", 10), None);
        assert_eq!(byte_range("bytes=0-1,2-3", 10), None);
        assert_eq!(byte_range("bytes=0-", 0), None);
    }

    #[test]
    fn token_and_track_id_validation() {
        assert!(token_matches("abcdef1234567890", "abcdef1234567890"));
        assert!(!token_matches("abcdef1234567890", "abcdef1234567891"));
        assert!(!token_matches("abcdef1234567890", "short"));
        assert!(is_track_id("1234567890"));
        assert!(is_track_id("123456789012345678901234"));
        assert!(!is_track_id("123456789"));
        assert!(!is_track_id("1234567890a"));
    }
}
