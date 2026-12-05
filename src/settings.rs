//! User-configurable settings, stored as JSON next to the identity files
//! (`$XDG_CONFIG_HOME/voltless/settings.json`): where received files are
//! saved, and an optional manually entered Bluetooth address for the phone
//! (used when automatic Bluetooth discovery can't pick the right device).

use anyhow::Result;
use serde::{Deserialize, Serialize};
use std::path::PathBuf;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Settings {
    /// Folder received files are saved to. `None` = `~/Downloads`.
    #[serde(default)]
    pub save_dir: Option<String>,
    /// Manually configured phone Bluetooth address (`AA:BB:CC:DD:EE:FF`).
    #[serde(default)]
    pub bt_mac: Option<String>,
    /// Automatic clipboard sync with the phone (over Bluetooth). The
    /// "Send clipboard now" button works regardless of this.
    #[serde(default = "default_true")]
    pub clipboard_sync: bool,
}

fn default_true() -> bool {
    true
}

impl Default for Settings {
    fn default() -> Self {
        Self {
            save_dir: None,
            bt_mac: None,
            clipboard_sync: true,
        }
    }
}

fn path() -> PathBuf {
    crate::identity::config_dir().join("settings.json")
}

pub fn load() -> Settings {
    std::fs::read(path())
        .ok()
        .and_then(|b| serde_json::from_slice(&b).ok())
        .unwrap_or_default()
}

pub fn save(s: &Settings) -> Result<()> {
    std::fs::create_dir_all(crate::identity::config_dir())?;
    std::fs::write(path(), serde_json::to_vec_pretty(s)?)?;
    Ok(())
}

pub fn default_save_dir() -> PathBuf {
    std::env::var_os("HOME")
        .map(|h| PathBuf::from(h).join("Downloads"))
        .unwrap_or_else(|| PathBuf::from("."))
}

/// The folder incoming files go to right now.
pub fn save_dir() -> PathBuf {
    load()
        .save_dir
        .filter(|s| !s.trim().is_empty())
        .map(PathBuf::from)
        .unwrap_or_else(default_save_dir)
}
