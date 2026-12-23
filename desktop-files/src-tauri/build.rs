fn main() {
    // The page may call only these commands.
    tauri_build::try_build(
        tauri_build::Attributes::new().app_manifest(
            tauri_build::AppManifest::new().commands(&[
                "info", "list_drives", "load_config", "save_config", "delete_config", "open_upload", "open_login", "start_receiving", "stop_receiving",
            ]),
        ),
    )
    .expect("failed to build Matrix Files");
}
