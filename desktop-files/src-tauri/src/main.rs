// Matrix Files: runs from a USB drive and saves files the owner sends to it.
// Everything (the app, its login and the files) stays on the drive.
#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

use serde::Serialize;
use std::collections::HashMap;
use std::fs::{self, File};
use std::io::Write;
use std::path::{Path, PathBuf};
use std::sync::Mutex;
use sysinfo::Disks;
use tauri::ipc::{InvokeBody, Request};
use tauri::State;

const CONFIG_DIR: &str = ".matrix-files";

#[derive(Serialize)]
struct Drive {
    path: String,
    label: String,
    free: u64,
    total: u64,
    usable: u64,
    max_file: u64,
}

struct Incoming {
    file: File,
    part: PathBuf,
    target: PathBuf,
    size: u64,
    got: u64,
}

#[derive(Default)]
struct Transfers(Mutex<(u32, HashMap<u32, Incoming>)>);

fn is_system(mount: &Path) -> bool {
    if cfg!(target_os = "windows") {
        let system = std::env::var("SystemDrive").unwrap_or_else(|_| "C:".into()).to_uppercase();
        let m = mount.to_string_lossy().to_uppercase();
        m.starts_with(&system) || m.starts_with("C:")
    } else {
        mount == Path::new("/") || mount.starts_with("/System") || mount.starts_with("/boot")
    }
}

/// USB drives only, plus the drive this app is running from (some USB disks call themselves
/// fixed). The computer's own system drive is never offered.
fn usable_drives() -> Vec<Drive> {
    let exe = std::env::current_exe().unwrap_or_default();
    Disks::new_with_refreshed_list()
        .iter()
        .filter(|d| !is_system(d.mount_point()))
        .filter(|d| d.is_removable() || exe.starts_with(d.mount_point()))
        .map(|d| Drive {
            path: d.mount_point().to_string_lossy().into(),
            label: d.name().to_string_lossy().into(),
            free: d.available_space(),
            total: d.total_space(),
            usable: d.available_space().saturating_sub(reserve(d.total_space())),
            max_file: max_file(&d.file_system().to_string_lossy()),
        })
        .collect()
}

/// Every command checks the drive again, so nothing can be written anywhere else.
fn check_drive(path: &str) -> Result<Drive, String> {
    usable_drives().into_iter().find(|d| d.path == path).ok_or_else(|| "That USB drive isn't plugged in.".into())
}

/// FAT32 can't hold a single file of 4 GB or more. 0 means there's no such limit.
fn max_file(fs: &str) -> u64 {
    if ["fat32", "fat", "vfat", "msdos"].contains(&fs.to_lowercase().as_str()) { u32::MAX as u64 } else { 0 }
}

/// Space always left empty: 2% of the drive, at least 20 MB.
fn reserve(total: u64) -> u64 {
    (total / 50).max(20 * 1024 * 1024)
}

/// Makes one path part safe on Windows, Mac and FAT/exFAT drives.
fn clean_part(s: &str) -> Option<String> {
    let mut t: String = s
        .chars()
        .map(|c| if c.is_control() || "<>:\"/\\|?*".contains(c) { '_' } else { c })
        .take(120)
        .collect();
    t = t.trim().trim_end_matches(['.', ' ']).to_string();
    if t.is_empty() || t == "." || t == ".." || t.eq_ignore_ascii_case(CONFIG_DIR) {
        return None;
    }
    let stem = t.split('.').next().unwrap_or("").to_uppercase();
    let numbered = stem.len() == 4 && (stem.starts_with("COM") || stem.starts_with("LPT"));
    if numbered || ["CON", "PRN", "AUX", "NUL"].contains(&stem.as_str()) {
        t.insert(0, '_');
    }
    Some(t)
}

fn target_folder(root: &Path, dest: &str) -> PathBuf {
    dest.split(['/', '\\']).filter_map(clean_part).fold(root.to_path_buf(), |p, part| p.join(part))
}

/// "photo.jpg", then "photo (2).jpg": never replaces a file that's already there.
fn free_name(folder: &Path, name: &str) -> PathBuf {
    let first = folder.join(name);
    if !first.exists() {
        return first;
    }
    let (stem, ext) = match name.rfind('.') {
        Some(i) if i > 0 => name.split_at(i),
        _ => (name, ""),
    };
    (2..).map(|n| folder.join(format!("{stem} ({n}){ext}"))).find(|p| !p.exists()).unwrap()
}

#[tauri::command]
fn list_drives() -> Vec<Drive> {
    usable_drives()
}

fn config_path(drive: &str) -> Result<PathBuf, String> {
    Ok(PathBuf::from(check_drive(drive)?.path).join(CONFIG_DIR).join("config.json"))
}

#[tauri::command]
fn load_config(drive: String) -> Result<Option<String>, String> {
    let p = config_path(&drive)?;
    if !p.exists() {
        return Ok(None);
    }
    fs::read_to_string(p).map(Some).map_err(|e| e.to_string())
}

#[tauri::command]
fn save_config(drive: String, json: String) -> Result<(), String> {
    let p = config_path(&drive)?;
    fs::create_dir_all(p.parent().unwrap()).map_err(|e| e.to_string())?;
    fs::write(p, json).map_err(|e| e.to_string())
}

#[tauri::command]
fn delete_config(drive: String) -> Result<(), String> {
    let p = config_path(&drive)?;
    if p.exists() { fs::remove_file(p).map_err(|e| e.to_string()) } else { Ok(()) }
}

#[tauri::command]
fn start_file(state: State<Transfers>, drive: String, dest: String, name: String, size: u64) -> Result<u32, String> {
    let d = check_drive(&drive)?;
    if d.usable < size {
        return Err("Not enough space on the drive".into());
    }
    if d.max_file > 0 && size > d.max_file {
        return Err("This drive is FAT32, which can't hold files over 4 GB. Format it as exFAT for bigger files.".into());
    }
    let folder = target_folder(Path::new(&d.path), &dest);
    fs::create_dir_all(&folder).map_err(|e| e.to_string())?;
    let target = free_name(&folder, &clean_part(&name).unwrap_or_else(|| "file".into()));
    let mut s = state.0.lock().unwrap();
    s.0 += 1;
    let id = s.0;
    let part = folder.join(format!(".matrix-{}-{id}.part", std::process::id()));
    let file = File::create(&part).map_err(|e| e.to_string())?;
    s.1.insert(id, Incoming { file, part, target, size, got: 0 });
    Ok(id)
}

/// The piece's bytes are the request body; the transfer number is in the "transfer" header.
#[tauri::command]
fn append_chunk(state: State<Transfers>, request: Request) -> Result<(), String> {
    let id: u32 = request.headers().get("transfer").and_then(|v| v.to_str().ok()).and_then(|v| v.parse().ok()).ok_or("bad transfer")?;
    let InvokeBody::Raw(bytes) = request.body() else { return Err("expected bytes".into()) };
    let mut s = state.0.lock().unwrap();
    let t = s.1.get_mut(&id).ok_or("unknown transfer")?;
    t.got += bytes.len() as u64;
    if t.got > t.size {
        return Err("The file is bigger than expected".into());
    }
    t.file.write_all(bytes).map_err(|e| e.to_string())
}

/// Flushed to the stick before it counts as saved, so pulling it out afterwards is safe.
#[tauri::command]
fn finish_file(state: State<Transfers>, id: u32) -> Result<String, String> {
    let t = state.0.lock().unwrap().1.remove(&id).ok_or("unknown transfer")?;
    let saved = if t.got != t.size {
        Err("The download was cut off".to_string())
    } else {
        t.file.sync_all().map_err(|e| e.to_string())
    };
    drop(t.file);
    let saved = saved.and_then(|_| fs::rename(&t.part, &t.target).map_err(|e| e.to_string()));
    if let Err(e) = saved {
        let _ = fs::remove_file(&t.part);
        return Err(e);
    }
    Ok(t.target.to_string_lossy().into())
}

#[tauri::command]
fn cancel_file(state: State<Transfers>, id: u32) {
    if let Some(t) = state.0.lock().unwrap().1.remove(&id) {
        drop(t.file);
        let _ = fs::remove_file(t.part);
    }
}

fn main() {
    tauri::Builder::default()
        .manage(Transfers::default())
        .invoke_handler(tauri::generate_handler![
            list_drives, load_config, save_config, delete_config, start_file, append_chunk, finish_file, cancel_file
        ])
        .run(tauri::generate_context!())
        .expect("Matrix Files couldn't start");
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn files_stay_on_the_drive() {
        let root = Path::new("/usb");
        assert_eq!(target_folder(root, ""), root);
        assert_eq!(target_folder(root, "Photos/2026"), root.join("Photos").join("2026"));
        for bad in ["../../etc", "/etc", "..\\..\\Windows", "C:\\Windows", "a/../../b", ".matrix-files"] {
            let p = target_folder(root, bad);
            assert!(p.starts_with(root) && !p.components().any(|c| c.as_os_str() == ".."), "{bad} -> {p:?}");
        }
        assert_eq!(target_folder(root, ".matrix-files"), root);
    }

    #[test]
    fn names_are_safe() {
        assert_eq!(clean_part("a/b:c.txt").unwrap(), "a_b_c.txt");
        assert_eq!(clean_part("nul.txt").unwrap(), "_nul.txt");
        assert_eq!(clean_part("صورة.jpg").unwrap(), "صورة.jpg");
        assert!(clean_part("..").is_none() && clean_part("  ").is_none());
    }

    #[test]
    fn never_replaces_a_file() {
        let d = std::env::temp_dir().join(format!("mf-{}", std::process::id()));
        fs::create_dir_all(&d).unwrap();
        fs::write(d.join("a.jpg"), "x").unwrap();
        assert_eq!(free_name(&d, "a.jpg"), d.join("a (2).jpg"));
        assert_eq!(free_name(&d, "b.jpg"), d.join("b.jpg"));
        fs::remove_dir_all(&d).unwrap();
    }

    #[test]
    fn fat32_has_a_file_limit() {
        assert_eq!(max_file("FAT32"), 4_294_967_295);
        assert_eq!(max_file("exFAT"), 0);
        assert_eq!(max_file("NTFS"), 0);
    }

    #[test]
    fn small_drives_keep_room() {
        assert_eq!(reserve(1_000_000_000), 20 * 1024 * 1024);
        assert_eq!(reserve(100_000_000_000), 2_000_000_000);
    }
}
