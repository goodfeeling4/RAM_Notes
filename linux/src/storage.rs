use crate::models::{now_ms, HotState};
use std::fs::{self, File};
use std::io::Write;
use std::path::{Path, PathBuf};

pub fn default_data_dir() -> PathBuf {
    if let Ok(xdg) = std::env::var("XDG_DATA_HOME") {
        if !xdg.trim().is_empty() {
            return PathBuf::from(xdg).join("ram-notes");
        }
    }
    if let Ok(home) = std::env::var("HOME") {
        if !home.trim().is_empty() {
            return PathBuf::from(home).join(".local/share/ram-notes");
        }
    }
    PathBuf::from(".ram-notes")
}

pub fn state_file_path(dir: &Path) -> PathBuf {
    dir.join("hot_state.json")
}

pub fn load_state(dir: &Path) -> HotState {
    let path = state_file_path(dir);
    let mut state = match fs::read_to_string(&path) {
        Ok(raw) => serde_json::from_str::<HotState>(&raw).unwrap_or_default(),
        Err(_) => HotState::default(),
    };
    state.ensure_default_bucket();
    if state.purge_expired_history(now_ms()) {
        let _ = save_state(dir, &state);
    }
    state
}

/// Atomic write: write to temp file -> sync_all -> rename.
pub fn save_state(dir: &Path, state: &HotState) -> std::io::Result<()> {
    fs::create_dir_all(dir)?;
    let path = state_file_path(dir);
    let tmp_path = dir.join("hot_state.json.tmp");
    let json = serde_json::to_string_pretty(state)
        .map_err(|e| std::io::Error::new(std::io::ErrorKind::InvalidData, e))?;

    {
        let mut file = File::create(&tmp_path)?;
        file.write_all(json.as_bytes())?;
        file.sync_all()?;
    }
    fs::rename(&tmp_path, &path)?;
    Ok(())
}
