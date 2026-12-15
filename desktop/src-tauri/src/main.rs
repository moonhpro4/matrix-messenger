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
        .invoke_handler(tauri::generate_handler![play_in_vlc])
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
