// SPDX-License-Identifier: AGPL-3.0-or-later
//! The `media:` address the player and the covers use:
//!
//!   media://localhost/file/<book>/<index>   one audio file of a book
//!   media://localhost/cover/<book>          its cover
//!
//! (On Windows the web view spells these http://media.localhost/….) A
//! downloaded file is served from disk; otherwise the request goes to the
//! server with the device's token, which the web view never needs to see.
//! Audio is answered in pieces of at most CHUNK bytes (206 Partial Content),
//! as the web view's player asks for ranges and holds only what it needs.

use crate::store;
use std::fs::File;
use std::io::{Read, Seek, SeekFrom};
use std::path::Path;
use tauri::http::{header, Response, StatusCode};

pub const CHUNK: u64 = 4 * 1024 * 1024;

/// What the media handler needs to reach the server.
#[derive(Default, Clone)]
pub struct Session {
    pub server: Option<String>,
    pub token: Option<String>,
    /// Offline mode: never contact the server, even if it would answer.
    pub offline: bool,
}

/// The bytes to send for a range request on a file of `total` bytes:
/// (first, last), inclusive. None if the range can't be satisfied.
pub fn byte_range(range: Option<&str>, total: u64) -> Option<(u64, u64)> {
    if total == 0 {
        return None;
    }
    let (start, end) = match range.and_then(|r| r.trim().strip_prefix("bytes=")) {
        None => (0, total - 1),
        Some(spec) => {
            // One range only; the player never asks for more.
            let spec = spec.split(',').next()?.trim();
            let (a, b) = spec.split_once('-')?;
            if a.is_empty() {
                // "-500": the last 500 bytes.
                let n: u64 = b.parse().ok()?;
                if n == 0 {
                    return None;
                }
                (total.saturating_sub(n), total - 1)
            } else {
                let a: u64 = a.parse().ok()?;
                let b: u64 = if b.is_empty() {
                    total - 1
                } else {
                    b.parse().ok()?
                };
                (a, b.min(total - 1))
            }
        }
    };
    if start > end || start >= total {
        return None;
    }
    Some((start, end.min(start + CHUNK - 1)))
}

/// A guess at the audio type from the file's first bytes. The player mostly
/// sniffs for itself; this keeps it from having to.
pub fn sniff(head: &[u8]) -> &'static str {
    if head.starts_with(b"ID3") || (head.len() > 1 && head[0] == 0xFF && head[1] & 0xE0 == 0xE0) {
        "audio/mpeg"
    } else if head.len() >= 8 && &head[4..8] == b"ftyp" {
        "audio/mp4"
    } else if head.starts_with(b"OggS") {
        "audio/ogg"
    } else if head.starts_with(b"fLaC") {
        "audio/flac"
    } else if head.starts_with(b"RIFF") {
        "audio/wav"
    } else if head.starts_with(&[0xFF, 0xD8]) {
        "image/jpeg"
    } else if head.starts_with(b"\x89PNG") {
        "image/png"
    } else {
        "application/octet-stream"
    }
}

fn plain(status: StatusCode) -> Response<Vec<u8>> {
    Response::builder().status(status).body(Vec::new()).unwrap()
}

/// Serves part of a file on disk for a range request.
pub fn serve_file(path: &Path, range: Option<&str>) -> std::io::Result<Response<Vec<u8>>> {
    let mut f = File::open(path)?;
    let total = f.metadata()?.len();
    let mut head = [0u8; 12];
    let n = f.read(&mut head)?;
    let kind = sniff(&head[..n]);
    let Some((start, end)) = byte_range(range, total) else {
        return Ok(Response::builder()
            .status(StatusCode::RANGE_NOT_SATISFIABLE)
            .header(header::CONTENT_RANGE, format!("bytes */{total}"))
            .body(Vec::new())
            .unwrap());
    };
    f.seek(SeekFrom::Start(start))?;
    let mut buf = vec![0u8; (end - start + 1) as usize];
    f.read_exact(&mut buf)?;
    let whole = range.is_none() && start == 0 && end + 1 == total;
    let mut b = Response::builder()
        .header(header::CONTENT_TYPE, kind)
        .header(header::ACCEPT_RANGES, "bytes")
        .header(header::CONTENT_LENGTH, buf.len());
    b = if whole {
        b.status(StatusCode::OK)
    } else {
        b.status(StatusCode::PARTIAL_CONTENT).header(
            header::CONTENT_RANGE,
            format!("bytes {start}-{end}/{total}"),
        )
    };
    Ok(b.body(buf).unwrap())
}

enum Target {
    File(String, u32),
    Cover(String),
}

fn parse_path(path: &str) -> Option<Target> {
    let parts: Vec<&str> = path.trim_matches('/').split('/').collect();
    match parts.as_slice() {
        ["file", id, index] if store::valid_id(id) => {
            Some(Target::File(id.to_string(), index.parse().ok()?))
        }
        ["cover", id] if store::valid_id(id) => Some(Target::Cover(id.to_string())),
        _ => None,
    }
}

pub async fn handle(
    data: &Path,
    session: Session,
    client: &reqwest::Client,
    path: &str,
    range: Option<String>,
) -> Response<Vec<u8>> {
    let Some(target) = parse_path(path) else {
        return plain(StatusCode::NOT_FOUND);
    };
    let local = match &target {
        Target::File(id, i) => store::audio_file(data, id, *i),
        Target::Cover(id) => store::cover_file(data, id),
    };
    if local.is_file() {
        return serve_file(&local, range.as_deref())
            .unwrap_or_else(|_| plain(StatusCode::INTERNAL_SERVER_ERROR));
    }
    let (Some(server), Some(token)) = (session.server, session.token) else {
        return plain(StatusCode::SERVICE_UNAVAILABLE);
    };
    if session.offline {
        return plain(StatusCode::SERVICE_UNAVAILABLE);
    }
    match target {
        Target::File(id, i) => {
            proxy_audio(
                client,
                &format!("{server}/api/books/{id}/files/{i}"),
                &token,
                range,
            )
            .await
        }
        Target::Cover(id) => {
            proxy_cover(
                client,
                &format!("{server}/api/books/{id}/cover"),
                &token,
                &local,
            )
            .await
        }
    }
}

/// Streams a piece of a file from the server: asks for at most CHUNK bytes
/// and passes the answer on.
async fn proxy_audio(
    client: &reqwest::Client,
    url: &str,
    token: &str,
    range: Option<String>,
) -> Response<Vec<u8>> {
    // The size isn't known yet; ask for the range clipped to one chunk.
    let (start, end) = match range
        .as_deref()
        .and_then(|r| r.trim().strip_prefix("bytes="))
    {
        Some(spec) => match spec.split(',').next().unwrap_or("").split_once('-') {
            Some((a, b)) if !a.is_empty() => {
                let a: u64 = a.trim().parse().unwrap_or(0);
                let b: Option<u64> = b.trim().parse().ok();
                (a, b.unwrap_or(u64::MAX).min(a + CHUNK - 1))
            }
            _ => (0, CHUNK - 1),
        },
        None => (0, CHUNK - 1),
    };
    let resp = match client
        .get(url)
        .bearer_auth(token)
        .header(header::RANGE, format!("bytes={start}-{end}"))
        .send()
        .await
    {
        Ok(r) => r,
        Err(_) => return plain(StatusCode::BAD_GATEWAY),
    };
    let status = resp.status();
    if !status.is_success() {
        return plain(StatusCode::from_u16(status.as_u16()).unwrap_or(StatusCode::BAD_GATEWAY));
    }
    let content_range = resp.headers().get(header::CONTENT_RANGE).cloned();
    let content_type = resp.headers().get(header::CONTENT_TYPE).cloned();
    let total = resp.content_length();
    // A server that ignores the range sends the whole file: keep the first chunk only.
    let body = match read_up_to(resp, CHUNK as usize).await {
        Ok(b) => b,
        Err(_) => return plain(StatusCode::BAD_GATEWAY),
    };
    let mut b = Response::builder()
        .status(StatusCode::PARTIAL_CONTENT)
        .header(header::ACCEPT_RANGES, "bytes")
        .header(header::CONTENT_LENGTH, body.len());
    if let Some(t) = content_type {
        b = b.header(header::CONTENT_TYPE, t);
    }
    if status == reqwest::StatusCode::PARTIAL_CONTENT {
        if let Some(cr) = content_range {
            b = b.header(header::CONTENT_RANGE, cr);
        }
    } else {
        let total = total.unwrap_or(body.len() as u64);
        if body.is_empty() {
            return plain(StatusCode::RANGE_NOT_SATISFIABLE);
        }
        b = b.header(
            header::CONTENT_RANGE,
            format!("bytes 0-{}/{total}", body.len() - 1),
        );
    }
    b.body(body).unwrap()
}

async fn read_up_to(resp: reqwest::Response, max: usize) -> Result<Vec<u8>, reqwest::Error> {
    use futures_util::StreamExt;
    let mut out = Vec::new();
    let mut stream = resp.bytes_stream();
    while let Some(chunk) = stream.next().await {
        let chunk = chunk?;
        let room = max - out.len();
        out.extend_from_slice(&chunk[..chunk.len().min(room)]);
        if out.len() >= max {
            break;
        }
    }
    Ok(out)
}

/// Fetches a cover and keeps a copy, so it shows offline too.
async fn proxy_cover(
    client: &reqwest::Client,
    url: &str,
    token: &str,
    keep: &Path,
) -> Response<Vec<u8>> {
    let resp = match client.get(url).bearer_auth(token).send().await {
        Ok(r) => r,
        Err(_) => return plain(StatusCode::BAD_GATEWAY),
    };
    if !resp.status().is_success() {
        return plain(
            StatusCode::from_u16(resp.status().as_u16()).unwrap_or(StatusCode::BAD_GATEWAY),
        );
    }
    let Ok(body) = resp.bytes().await else {
        return plain(StatusCode::BAD_GATEWAY);
    };
    let _ = store::write_atomic(keep, &body);
    Response::builder()
        .status(StatusCode::OK)
        .header(header::CONTENT_TYPE, sniff(&body))
        .body(body.to_vec())
        .unwrap()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ranges() {
        assert_eq!(byte_range(None, 10), Some((0, 9)));
        assert_eq!(byte_range(Some("bytes=0-"), 10), Some((0, 9)));
        assert_eq!(byte_range(Some("bytes=2-5"), 10), Some((2, 5)));
        assert_eq!(byte_range(Some("bytes=2-50"), 10), Some((2, 9)));
        assert_eq!(byte_range(Some("bytes=-3"), 10), Some((7, 9)));
        assert_eq!(byte_range(Some("bytes=10-"), 10), None);
        assert_eq!(byte_range(Some("bytes=5-2"), 10), None);
        assert_eq!(byte_range(Some("bytes=x-"), 10), None);
        assert_eq!(byte_range(Some("bytes=0-"), 0), None);
        // Long files go in chunks.
        let big = 100 * CHUNK;
        assert_eq!(byte_range(Some("bytes=0-"), big), Some((0, CHUNK - 1)));
        assert_eq!(
            byte_range(Some(&format!("bytes={CHUNK}-")), big),
            Some((CHUNK, 2 * CHUNK - 1))
        );
    }

    #[test]
    fn serves_file_pieces() {
        let d = tempfile::tempdir().unwrap();
        let p = d.path().join("a.audio");
        std::fs::write(&p, b"ID3abcdefghij").unwrap();
        let r = serve_file(&p, Some("bytes=3-5")).unwrap();
        assert_eq!(r.status(), StatusCode::PARTIAL_CONTENT);
        assert_eq!(r.body(), b"abc");
        assert_eq!(r.headers()[header::CONTENT_RANGE], "bytes 3-5/13");
        assert_eq!(r.headers()[header::CONTENT_TYPE], "audio/mpeg");
        let r = serve_file(&p, None).unwrap();
        assert_eq!(r.status(), StatusCode::OK);
        assert_eq!(r.body().len(), 13);
        let r = serve_file(&p, Some("bytes=20-")).unwrap();
        assert_eq!(r.status(), StatusCode::RANGE_NOT_SATISFIABLE);
    }

    #[test]
    fn paths() {
        assert!(
            matches!(parse_path("/file/abc123/2"), Some(Target::File(id, 2)) if id == "abc123")
        );
        assert!(matches!(
            parse_path("/cover/abc123"),
            Some(Target::Cover(_))
        ));
        assert!(parse_path("/file/../2").is_none());
        assert!(parse_path("/file/abc/x").is_none());
        assert!(parse_path("/other").is_none());
    }

    #[test]
    fn sniffs() {
        assert_eq!(sniff(b"ID3\x04"), "audio/mpeg");
        assert_eq!(sniff(&[0xFF, 0xFB, 0x90]), "audio/mpeg");
        assert_eq!(sniff(b"\0\0\0\x20ftypM4B "), "audio/mp4");
        assert_eq!(sniff(b"OggS"), "audio/ogg");
        assert_eq!(sniff(b"??"), "application/octet-stream");
    }
}
