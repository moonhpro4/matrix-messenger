fn main() {
    // The page (served from GitHub Pages) may call only these app commands.
    tauri_build::try_build(
        tauri_build::Attributes::new()
            .app_manifest(tauri_build::AppManifest::new().commands(&["play_in_vlc", "save_voice", "load_voice", "saved_voices", "delete_voice"])),
    )
    .expect("failed to build the app");
}
