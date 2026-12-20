// SPDX-License-Identifier: AGPL-3.0-or-later
//! Downloads a book's files for listening without the server. Each file goes
//! to <index>.audio.part, picks up where it stopped (a range request) after an
//! interruption, must end at exactly the size the server gave, and is then
//! renamed to <index>.audio. done.json marks a book whose files are all here.

use crate::store;
use futures_util::StreamExt;
use serde::{Deserialize, Serialize};
use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};
use tokio::io::AsyncWriteExt;

#[derive(Deserialize, Serialize, Clone, Debug)]
pub struct FileInfo {
    pub index: u32,
    #[serde(default)]
    pub size: u64,
}

/// What the app hears about a download.
#[derive(Serialize, Clone, Debug, PartialEq)]
pub struct Progress {
    pub id: String,
    /// "running", "done", "failed" or "cancelled".
    pub state: &'static str,
    pub done: u64,
    pub total: u64,
    pub error: Option<String>,
}

#[derive(Default)]
pub struct Downloads {
    running: Mutex<HashMap<String, Arc<AtomicBool>>>,
}

impl Downloads {
    /// Registers a download; None if that book is already downloading.
    pub fn start(&self, id: &str) -> Option<Arc<AtomicBool>> {
        let mut m = self.running.lock().unwrap();
        if m.contains_key(id) {
            return None;
        }
        let flag = Arc::new(AtomicBool::new(false));
        m.insert(id.to_string(), flag.clone());
        Some(flag)
    }

    pub fn finish(&self, id: &str) {
        self.running.lock().unwrap().remove(id);
    }

    pub fn cancel(&self, id: &str) {
        if let Some(f) = self.running.lock().unwrap().get(id) {
            f.store(true, Ordering::SeqCst);
        }
    }

    pub fn is_running(&self, id: &str) -> bool {
        self.running.lock().unwrap().contains_key(id)
    }
}

pub struct Job {
    pub data: PathBuf,
    pub server: String,
    pub token: String,
    pub id: String,
    pub files: Vec<FileInfo>,
    pub cancel: Arc<AtomicBool>,
}

/// Runs a download to the end, reporting progress. Returns the last report.
pub async fn run(client: &reqwest::Client, job: Job, report: impl Fn(Progress)) -> Progress {
    let total: u64 = job.files.iter().map(|f| f.size).sum();
    let mut p = Progress {
        id: job.id.clone(),
        state: "running",
        done: 0,
        total,
        error: None,
    };
    match fetch_all(client, &job, &mut p, &report).await {
        Ok(()) => p.state = "done",
        Err(e) if job.cancel.load(Ordering::SeqCst) => {
            let _ = e;
            p.state = "cancelled"
        }
        Err(e) => {
            p.state = "failed";
            p.error = Some(e);
        }
    }
    report(p.clone());
    p
}

async fn fetch_all(
    client: &reqwest::Client,
    job: &Job,
    p: &mut Progress,
    report: &impl Fn(Progress),
) -> Result<(), String> {
    let dir = store::book_dir(&job.data, &job.id);
    tokio::fs::create_dir_all(&dir)
        .await
        .map_err(|e| e.to_string())?;
    // Count what's already here (an earlier, interrupted download).
    for f in &job.files {
        let full = store::audio_file(&job.data, &job.id, f.index);
        p.done += len(&full)
            .await
            .or(len(&part(&full)).await)
            .unwrap_or(0)
            .min(f.size);
    }
    report(p.clone());
    for f in &job.files {
        fetch_file(client, job, f, p, report).await?;
    }
    // The cover too, for the library offline. Not having one isn't an error.
    let cover = store::cover_file(&job.data, &job.id);
    if !cover.is_file() {
        if let Ok(r) = client
            .get(format!("{}/api/books/{}/cover", job.server, job.id))
            .bearer_auth(&job.token)
            .send()
            .await
        {
            if r.status().is_success() {
                if let Ok(b) = r.bytes().await {
                    let _ = store::write_atomic(&cover, &b);
                }
            }
        }
    }
    let marker = serde_json::to_vec(&serde_json::json!({ "files": job.files })).unwrap();
    store::write_atomic(&dir.join("done.json"), &marker).map_err(|e| e.to_string())
}

fn part(full: &Path) -> PathBuf {
    let mut s = full.as_os_str().to_owned();
    s.push(".part");
    PathBuf::from(s)
}

async fn len(p: &Path) -> Option<u64> {
    tokio::fs::metadata(p).await.ok().map(|m| m.len())
}

async fn fetch_file(
    client: &reqwest::Client,
    job: &Job,
    f: &FileInfo,
    p: &mut Progress,
    report: &impl Fn(Progress),
) -> Result<(), String> {
    let full = store::audio_file(&job.data, &job.id, f.index);
    if f.size > 0 && len(&full).await == Some(f.size) {
        return Ok(());
    }
    let tmp = part(&full);
    let mut have = len(&tmp).await.unwrap_or(0);
    if f.size > 0 && have > f.size {
        have = 0;
    }
    let url = format!("{}/api/books/{}/files/{}", job.server, job.id, f.index);
    let mut rb = client.get(&url).bearer_auth(&job.token);
    if have > 0 {
        rb = rb.header(reqwest::header::RANGE, format!("bytes={have}-"));
    }
    let resp = rb.send().await.map_err(|e| e.to_string())?;
    let status = resp.status();
    let append = if status == reqwest::StatusCode::PARTIAL_CONTENT {
        true
    } else if status.is_success() {
        // The whole file again: start over.
        p.done -= have.min(p.done);
        have = 0;
        false
    } else if status == reqwest::StatusCode::RANGE_NOT_SATISFIABLE && f.size > 0 && have == f.size {
        return finish_file(&tmp, &full, f.size).await;
    } else {
        return Err(format!("HTTP {}", status.as_u16()));
    };
    let mut out = tokio::fs::OpenOptions::new()
        .create(true)
        .write(true)
        .append(append)
        .truncate(!append)
        .open(&tmp)
        .await
        .map_err(|e| e.to_string())?;
    let mut stream = resp.bytes_stream();
    let mut last = Instant::now();
    while let Some(chunk) = stream.next().await {
        if job.cancel.load(Ordering::SeqCst) {
            return Err("cancelled".into());
        }
        let chunk = chunk.map_err(|e| e.to_string())?;
        out.write_all(&chunk).await.map_err(|e| e.to_string())?;
        have += chunk.len() as u64;
        p.done += chunk.len() as u64;
        if last.elapsed() > Duration::from_millis(300) {
            last = Instant::now();
            report(p.clone());
        }
    }
    out.flush().await.map_err(|e| e.to_string())?;
    out.sync_all().await.map_err(|e| e.to_string())?;
    drop(out);
    if f.size > 0 && have != f.size {
        // Never keep a file of the wrong size: it would play wrong.
        if have > f.size {
            let _ = tokio::fs::remove_file(&tmp).await;
        }
        return Err(format!(
            "file {} is {have} bytes, expected {}",
            f.index, f.size
        ));
    }
    finish_file(&tmp, &full, have).await
}

async fn finish_file(tmp: &Path, full: &Path, _size: u64) -> Result<(), String> {
    tokio::fs::rename(tmp, full)
        .await
        .map_err(|e| e.to_string())?;
    if let Some(dir) = full.parent() {
        store::sync_dir(dir);
    }
    Ok(())
}

/// Deletes a book's downloaded files (its cover stays, for the library).
pub fn remove(data: &Path, id: &str) -> std::io::Result<()> {
    let dir = store::book_dir(data, id);
    match std::fs::remove_dir_all(dir) {
        Err(e) if e.kind() != std::io::ErrorKind::NotFound => Err(e),
        _ => Ok(()),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn one_download_per_book() {
        let d = Downloads::default();
        let flag = d.start("a").unwrap();
        assert!(d.start("a").is_none());
        assert!(d.is_running("a"));
        d.cancel("a");
        assert!(flag.load(Ordering::SeqCst));
        d.finish("a");
        assert!(d.start("a").is_some());
    }

    #[test]
    fn part_name() {
        assert_eq!(
            part(Path::new("/x/0.audio")),
            PathBuf::from("/x/0.audio.part")
        );
    }
}

/// Against a running server: SIMPLEAPB_TEST_SERVER, _TOKEN and _BOOK (a
/// book id). `cargo test -- --ignored live`.
#[cfg(test)]
mod live {
    use super::*;

    #[tokio::test]
    #[ignore]
    async fn live_download_resumes_and_checks_sizes() {
        let (Ok(server), Ok(token), Ok(id)) = (
            std::env::var("SIMPLEAPB_TEST_SERVER"),
            std::env::var("SIMPLEAPB_TEST_TOKEN"),
            std::env::var("SIMPLEAPB_TEST_BOOK"),
        ) else {
            return;
        };
        let client = crate::net::transfer_client();
        let book: serde_json::Value = client
            .get(format!("{server}/api/books/{id}"))
            .bearer_auth(&token)
            .send()
            .await
            .unwrap()
            .json()
            .await
            .unwrap();
        let files: Vec<FileInfo> = book["book"]["files"]
            .as_array()
            .unwrap()
            .iter()
            .map(|f| FileInfo {
                index: f["index"].as_u64().unwrap() as u32,
                size: f["size_bytes"].as_u64().unwrap(),
            })
            .collect();
        let d = tempfile::tempdir().unwrap();
        // An interrupted download: half of the first file is already here.
        let first = store::audio_file(d.path(), &id, files[0].index);
        std::fs::create_dir_all(first.parent().unwrap()).unwrap();
        let whole = client
            .get(format!("{server}/api/books/{id}/files/{}", files[0].index))
            .bearer_auth(&token)
            .send()
            .await
            .unwrap()
            .bytes()
            .await
            .unwrap();
        std::fs::write(part(&first), &whole[..whole.len() / 2]).unwrap();
        let job = |files: Vec<FileInfo>| Job {
            data: d.path().to_path_buf(),
            server: server.clone(),
            token: token.clone(),
            id: id.clone(),
            files,
            cancel: Arc::new(AtomicBool::new(false)),
        };
        let p = run(&client, job(files.clone()), |_| {}).await;
        assert_eq!(p.state, "done", "{p:?}");
        assert_eq!(p.done, p.total);
        assert_eq!(
            std::fs::read(&first).unwrap(),
            whole.to_vec(),
            "resumed file differs"
        );
        assert_eq!(store::downloaded(d.path()), vec![id.clone()]);

        // A size that doesn't match the server's file is refused, never kept.
        remove(d.path(), &id).unwrap();
        let mut wrong = files.clone();
        wrong[0].size += 1;
        let p = run(&client, job(wrong), |_| {}).await;
        assert_eq!(p.state, "failed");
        assert!(!first.exists());
        assert!(store::downloaded(d.path()).is_empty());

        // The media address: streamed in pieces from the server, then from disk once downloaded.
        let session = crate::media::Session {
            server: Some(server.clone()),
            token: Some(token.clone()),
            offline: false,
        };
        let path = format!("/file/{id}/{}", files[0].index);
        let r = crate::media::handle(
            d.path(),
            session.clone(),
            &client,
            &path,
            Some("bytes=100-".into()),
        )
        .await;
        assert_eq!(r.status(), 206);
        assert_eq!(r.body()[..], whole[100..]);
        let offline = crate::media::Session {
            offline: true,
            ..session.clone()
        };
        let r = crate::media::handle(
            d.path(),
            offline.clone(),
            &client,
            &path,
            Some("bytes=0-".into()),
        )
        .await;
        assert_eq!(r.status(), 503, "offline: never the server");
        run(&client, job(files.clone()), |_| {}).await;
        let r =
            crate::media::handle(d.path(), offline, &client, &path, Some("bytes=0-9".into())).await;
        assert_eq!(r.status(), 206);
        assert_eq!(r.body()[..], whole[..10]);
        let r =
            crate::media::handle(d.path(), session, &client, &format!("/cover/{id}"), None).await;
        assert!(r.status() == 200 || r.status() == 404, "{}", r.status());
    }
}
