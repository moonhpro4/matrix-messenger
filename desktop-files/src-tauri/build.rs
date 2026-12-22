fn main() {
    // The page may call only these commands.
    tauri_build::try_build(
        tauri_build::Attributes::new().app_manifest(
            tauri_build::AppManifest::new().commands(&[
                "list_drives", "load_config", "save_config", "delete_config", "start_file", "append_chunk", "finish_file", "cancel_file",
            ]),
        ),
    )
    .expect("failed to build Matrix Files");
}
