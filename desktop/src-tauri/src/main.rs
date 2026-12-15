// Matrix Messenger Desktop: a small native app (Rust + Tauri) that shows Matrix in its own
// window using the system's web engine (Edge WebView2 on Windows, WebKit on Mac).
#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

use tauri::{WebviewUrl, WebviewWindowBuilder};

const APP_URL: &str = "https://moonhpro4.github.io/matrix-messenger/web/?app=desktop";
const APP_PREFIX: &str = "https://moonhpro4.github.io/matrix-messenger/web";

fn main() {
    tauri::Builder::default()
        .setup(|app| {
            let url = APP_URL.parse().expect("valid app address");
            WebviewWindowBuilder::new(app, "main", WebviewUrl::External(url))
                .title("Matrix Messenger Desktop")
                .inner_size(1200.0, 800.0)
                .min_inner_size(380.0, 500.0)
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
