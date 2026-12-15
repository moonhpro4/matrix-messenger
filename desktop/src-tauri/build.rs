fn main() {
    // The page (served from GitHub Pages) may call only these app commands.
    tauri_build::try_build(
        tauri_build::Attributes::new()
            .app_manifest(tauri_build::AppManifest::new().commands(&["play_in_vlc"])),
    )
    .expect("failed to build the app");
}
