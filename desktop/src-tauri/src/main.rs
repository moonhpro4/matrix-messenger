// Matrix Messenger Desktop: a small native app (Rust + Tauri) that shows Matrix in its own
// window using the system's web engine (Edge WebView2 on Windows, WebKit on Mac).
#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

use tauri::utils::config::BackgroundThrottlingPolicy;
use std::path::PathBuf;
use std::process::Command;
use tauri::{Manager, WebviewUrl, WebviewWindowBuilder};

const APP_URL: &str = "https://moonhpro4.github.io/matrix-messenger/web/?app=desktop";
const APP_PREFIX: &str = "https://moonhpro4.github.io/matrix-messenger/web";

// Where VLC is usually installed.
fn find_vlc() -> Option<PathBuf> {
    let mut places: Vec<PathBuf> = Vec::new();
    if cfg!(target_os = "windows") {
        for var in ["ProgramFiles", "ProgramW6432", "ProgramFiles(x86)", "LOCALAPPDATA"] {
            if let Ok(dir) = std::env::var(var) {
                places.push(PathBuf::from(&dir).join("VideoLAN").join("VLC").join("vlc.exe"));
                places.push(PathBuf::from(&dir).join("Programs").join("VideoLAN").join("VLC").join("vlc.exe"));
            }
        }
    } else if cfg!(target_os = "macos") {
        places.push(PathBuf::from("/Applications/VLC.app/Contents/MacOS/VLC"));
        if let Ok(home) = std::env::var("HOME") {
            places.push(PathBuf::from(home).join("Applications/VLC.app/Contents/MacOS/VLC"));
        }
    } else {
        places.push(PathBuf::from("/usr/bin/vlc"));
        places.push(PathBuf::from("/snap/bin/vlc"));
        places.push(PathBuf::from("/usr/local/bin/vlc"));
    }
    places.into_iter().find(|p| p.is_file())
}

/// Plays a video or song in VLC, which handles every format. VLC streams it straight from
/// the Matrix file server (with seeking), so nothing is saved first.
/// Answers "ok", "missing" (VLC isn't installed) or "bad" (not a web address).
#[tauri::command]
fn play_in_vlc(url: String) -> String {
    let safe = url.starts_with("https://")
        && url.len() < 2048
        && !url.chars().any(|c| c.is_whitespace() || c.is_control() || c == '"');
    if !safe {
        return "bad".into();
    }
    let started = match find_vlc() {
        Some(vlc) => Command::new(vlc).arg(&url).spawn().is_ok(),
        // Not in the usual places: maybe it's on the PATH.
        None => Command::new("vlc").arg(&url).spawn().is_ok(),
    };
    if started { "ok".into() } else { "missing".into() }
}

// ---------- voice messages, kept in Documents\Matrix Messenger\Voice Messages ----------

fn voice_dir(app: &tauri::AppHandle) -> Result<PathBuf, String> {
    let docs = app.path().document_dir().map_err(|e| e.to_string())?;
    let dir = docs.join("Matrix Messenger").join("Voice Messages");
    std::fs::create_dir_all(&dir).map_err(|e| e.to_string())?;
    Ok(dir)
}

// Voice message ids are 32 hex characters; anything else is refused.
fn valid_id(id: &str) -> bool {
    id.len() == 32 && id.chars().all(|c| c.is_ascii_hexdigit())
}

// The saved file for a voice message: its name ends in "<id>.<ext>".
fn find_voice(dir: &std::path::Path, id: &str) -> Option<PathBuf> {
    let tail = format!("{}.", id);
    std::fs::read_dir(dir).ok()?.flatten().map(|e| e.path()).find(|p| {
        p.is_file() && p.file_name().and_then(|n| n.to_str()).map_or(false, |n| n.contains(&tail))
    })
}

/// Saves a voice message. `name` is a readable start for the file name, e.g.
/// "2026-12-15 14.30 from matrix"; `ext` is m4a, mp3, ogg, webm, wav or aac.
#[tauri::command]
fn save_voice(app: tauri::AppHandle, id: String, name: String, ext: String, data: Vec<u8>) -> Result<String, String> {
    if !valid_id(&id) { return Err("bad id".into()); }
    let ext = match ext.as_str() { "m4a" | "mp3" | "ogg" | "webm" | "wav" | "aac" => ext, _ => "m4a".into() };
    let dir = voice_dir(&app)?;
    if let Some(existing) = find_voice(&dir, &id) { return Ok(existing.to_string_lossy().into()); }
    let clean: String = name.chars()
        .map(|c| if c.is_alphanumeric() || " .-_@()".contains(c) { c } else { '_' })
        .take(80).collect();
    let path = dir.join(format!("{} - {}.{}", clean.trim(), id, ext));
    std::fs::write(&path, data).map_err(|e| e.to_string())?;
    Ok(path.to_string_lossy().into())
}

/// The saved voice message's bytes, to play it without the internet.
#[tauri::command]
fn load_voice(app: tauri::AppHandle, id: String) -> Result<tauri::ipc::Response, String> {
    if !valid_id(&id) { return Err("bad id".into()); }
    let path = find_voice(&voice_dir(&app)?, &id).ok_or("not saved")?;
    Ok(tauri::ipc::Response::new(std::fs::read(path).map_err(|e| e.to_string())?))
}

/// Which of these voice messages are already saved.
#[tauri::command]
fn saved_voices(app: tauri::AppHandle, ids: Vec<String>) -> Result<Vec<String>, String> {
    let dir = voice_dir(&app)?;
    Ok(ids.into_iter().filter(|id| valid_id(id) && find_voice(&dir, id).is_some()).collect())
}

/// Removes a saved voice message (a deleted chat or message).
#[tauri::command]
fn delete_voice(app: tauri::AppHandle, id: String) -> Result<(), String> {
    if !valid_id(&id) { return Err("bad id".into()); }
    if let Some(path) = find_voice(&voice_dir(&app)?, &id) { std::fs::remove_file(path).map_err(|e| e.to_string())?; }
    Ok(())
}

fn main() {
    tauri::Builder::default()
        // Opening the app again (or clicking one of its notifications) brings back the open window.
        .plugin(tauri_plugin_single_instance::init(|app, _args, _cwd| {
            if let Some(w) = app.get_webview_window("main") {
                let _ = w.unminimize();
                let _ = w.show();
                let _ = w.set_focus();
            }
        }))
        // Real system notifications for new messages and calls.
        .plugin(tauri_plugin_notification::init())
        .invoke_handler(tauri::generate_handler![play_in_vlc, save_voice, load_voice, saved_voices, delete_voice])
        .setup(|app| {
            let url = APP_URL.parse().expect("valid app address");
            WebviewWindowBuilder::new(app, "main", WebviewUrl::External(url))
                .title("Matrix Messenger Desktop")
                .inner_size(1200.0, 800.0)
                .min_inner_size(380.0, 500.0)
                // Keep checking for messages and calls while minimized or in the background.
                .background_throttling(BackgroundThrottlingPolicy::Disabled)
                // Matrix stays in the window; other links (and file downloads) open in the browser.
                .on_navigation(|url| {
                    let address = url.as_str();
                    if address.starts_with(APP_PREFIX) || address.starts_with("about:") {
                        return true;
                    }
                    let _ = open::that(address);
                    false
                })
                .build()?;
            Ok(())
        })
        .run(tauri::generate_context!())
        .expect("Matrix Messenger couldn't start");
}
