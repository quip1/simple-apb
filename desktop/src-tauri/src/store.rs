// SPDX-License-Identifier: AGPL-3.0-or-later
//! Files on this computer. Everything is written the safe way: to a temporary
//! file, flushed to disk, then renamed over the old one, so a crash or a power
//! cut leaves either the old file or the new one, never half of either.

use std::fs::{self, File};
use std::io::{self, Write};
use std::path::{Path, PathBuf};

/// The app's one state file: account, library, places, bookmarks, settings.
pub const STATE_FILE: &str = "simpleapb-0.7.json";

/// Writes `data` to `path` atomically.
pub fn write_atomic(path: &Path, data: &[u8]) -> io::Result<()> {
    let dir = path
        .parent()
        .ok_or_else(|| io::Error::other("no parent folder"))?;
    fs::create_dir_all(dir)?;
    let name = path.file_name().and_then(|n| n.to_str()).unwrap_or("file");
    let tmp = dir.join(format!(".{name}.tmp"));
    {
        let mut f = File::create(&tmp)?;
        f.write_all(data)?;
        f.sync_all()?;
    }
    fs::rename(&tmp, path)?;
    sync_dir(dir);
    Ok(())
}

/// Makes a rename in `dir` durable. Windows has no portable way to open a
/// folder for this; its renames are journaled by NTFS.
pub fn sync_dir(dir: &Path) {
    #[cfg(unix)]
    if let Ok(d) = File::open(dir) {
        let _ = d.sync_all();
    }
    #[cfg(not(unix))]
    let _ = dir;
}

/// Reads the state file, or None if there isn't one yet.
pub fn read_state(dir: &Path) -> io::Result<Option<String>> {
    match fs::read_to_string(dir.join(STATE_FILE)) {
        Ok(s) => Ok(Some(s)),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(None),
        Err(e) => Err(e),
    }
}

pub fn write_state(dir: &Path, text: &str) -> io::Result<()> {
    write_atomic(&dir.join(STATE_FILE), text.as_bytes())
}

/// Where downloaded books live: books/<id>/<index>.audio, plus done.json
/// once every file of the book is here.
pub fn book_dir(data: &Path, id: &str) -> PathBuf {
    data.join("books").join(id)
}

pub fn audio_file(data: &Path, id: &str, index: u32) -> PathBuf {
    book_dir(data, id).join(format!("{index}.audio"))
}

/// Covers are kept for every book shown (small), so the library looks the
/// same offline.
pub fn cover_file(data: &Path, id: &str) -> PathBuf {
    data.join("covers").join(format!("{id}.img"))
}

/// Book ids are the server's hex ids. Anything else is refused before it
/// becomes part of a path.
pub fn valid_id(id: &str) -> bool {
    !id.is_empty() && id.len() <= 64 && id.chars().all(|c| c.is_ascii_alphanumeric() || c == '-')
}

/// The books downloaded in full.
pub fn downloaded(data: &Path) -> Vec<String> {
    let Ok(entries) = fs::read_dir(data.join("books")) else {
        return Vec::new();
    };
    let mut ids: Vec<String> = entries
        .filter_map(|e| e.ok())
        .filter(|e| e.path().join("done.json").is_file())
        .filter_map(|e| e.file_name().into_string().ok())
        .filter(|id| valid_id(id))
        .collect();
    ids.sort();
    ids
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn atomic_write_replaces_and_leaves_no_temp() {
        let d = tempfile::tempdir().unwrap();
        write_state(d.path(), "one").unwrap();
        write_state(d.path(), "two").unwrap();
        assert_eq!(read_state(d.path()).unwrap().as_deref(), Some("two"));
        let names: Vec<_> = fs::read_dir(d.path())
            .unwrap()
            .map(|e| e.unwrap().file_name())
            .collect();
        assert_eq!(names.len(), 1, "{names:?}");
    }

    #[test]
    fn no_state_yet() {
        let d = tempfile::tempdir().unwrap();
        assert_eq!(read_state(d.path()).unwrap(), None);
    }

    #[test]
    fn ids_are_checked() {
        assert!(valid_id("b7a6b9d01d837ad2"));
        assert!(!valid_id("../etc"));
        assert!(!valid_id(""));
        assert!(!valid_id("a/b"));
    }

    #[test]
    fn downloaded_needs_done_marker() {
        let d = tempfile::tempdir().unwrap();
        fs::create_dir_all(book_dir(d.path(), "aa")).unwrap();
        fs::create_dir_all(book_dir(d.path(), "bb")).unwrap();
        fs::write(book_dir(d.path(), "bb").join("done.json"), "{}").unwrap();
        assert_eq!(downloaded(d.path()), vec!["bb".to_string()]);
    }
}
