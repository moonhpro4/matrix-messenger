// Matrix Files: runs from a USB drive and saves files the owner sends to it.
// Everything (the app, its login and the files) stays on the drive.
//
// One program, two names. As login.exe it logs the drive in and opens upload.exe, which removes
// login.exe and waits for files. Logging out makes login.exe again. Under any other name (the
// Mac app) it does both.
#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

mod receive;

use receive::{Event, Place, Receiver};
use serde::Serialize;
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};
use std::time::Duration;
use sysinfo::Disks;
use tauri::{AppHandle, Emitter, State, WebviewUrl, WebviewWindowBuilder};

const API: &str = "https://matrix-server-69u5.onrender.com";
const APP_DIR: &str = "Matrix Files"; // where setup puts the programs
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

/// The receiver that's running, and the lock that keeps a second window from receiving too.
#[derive(Default)]
struct Running(Mutex<Option<(Arc<Receiver>, Option<fs::File>)>>);

fn exe() -> PathBuf { std::env::current_exe().unwrap_or_default() }
fn mode() -> &'static str {
    let name = exe().file_stem().map(|s| s.to_string_lossy().to_lowercase()).unwrap_or_default();
    if name.starts_with("login") { "login" } else if name.starts_with("upload") { "upload" } else { "auto" }
}
fn sibling(name: &str) -> PathBuf { exe().with_file_name(if cfg!(windows) { format!("{name}.exe") } else { name.into() }) }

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
    let exe = exe();
    Disks::new_with_refreshed_list()
        .iter()
        .filter(|d| !is_system(d.mount_point()))
        .filter(|d| d.is_removable() || on_usb(d.mount_point()) || exe.starts_with(d.mount_point()))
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

/// Big USB disks and SSDs call themselves "fixed": ask how they're connected instead.
#[cfg(windows)]
fn on_usb(mount: &Path) -> bool {
    use std::os::windows::io::AsRawHandle;
    use windows_sys::Win32::System::Ioctl::{PropertyStandardQuery, StorageDeviceProperty, IOCTL_STORAGE_QUERY_PROPERTY, STORAGE_DEVICE_DESCRIPTOR, STORAGE_PROPERTY_QUERY};
    use windows_sys::Win32::Storage::FileSystem::BusTypeUsb;
    use windows_sys::Win32::System::IO::DeviceIoControl;
    let m = mount.to_string_lossy();
    let Some(letter) = m.chars().next().filter(|c| c.is_ascii_alphabetic()) else { return false };
    use std::os::windows::fs::OpenOptionsExt;
    // No read or write access is asked for, so this needs no admin rights.
    let Ok(volume) = fs::OpenOptions::new().access_mode(0).share_mode(7).open(format!(r"\\.\{letter}:")) else { return false };
    let query = STORAGE_PROPERTY_QUERY { PropertyId: StorageDeviceProperty, QueryType: PropertyStandardQuery, AdditionalParameters: [0] };
    let mut out = [0u64; 128];
    let mut n = 0u32;
    unsafe {
        let ok = DeviceIoControl(volume.as_raw_handle() as _, IOCTL_STORAGE_QUERY_PROPERTY, &query as *const _ as _, std::mem::size_of_val(&query) as u32,
            out.as_mut_ptr() as _, std::mem::size_of_val(&out) as u32, &mut n, std::ptr::null_mut());
        ok != 0 && (*(out.as_ptr() as *const STORAGE_DEVICE_DESCRIPTOR)).BusType == BusTypeUsb
    }
}
#[cfg(not(windows))]
fn on_usb(_: &Path) -> bool { false }

/// The drive this program is on, if it's one that may be used.
fn home() -> Option<Drive> {
    let exe = exe();
    usable_drives().into_iter().filter(|d| exe.starts_with(&d.path)).max_by_key(|d| d.path.len())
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
    // The programs' own folder is theirs: a file called login.exe must not land there.
    let mut parts = dest.split(['/', '\\']).filter_map(clean_part).peekable();
    while parts.next_if(|p| p.eq_ignore_ascii_case(APP_DIR)).is_some() {}
    parts.fold(root.to_path_buf(), |p, part| p.join(part))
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

struct OnDrive(String);
impl Place for OnDrive {
    fn room(&self) -> Result<(u64, u64), String> { check_drive(&self.0).map(|d| (d.usable, d.max_file)) }
    fn paths(&self, dest: &str, name: &str, id: &str) -> Result<(PathBuf, PathBuf), String> {
        let folder = target_folder(Path::new(&check_drive(&self.0)?.path), dest);
        fs::create_dir_all(&folder).map_err(|e| e.to_string())?;
        Ok((folder.join(format!(".matrix-{id}.part")), free_name(&folder, &clean_part(name).unwrap_or_else(|| "file".into()))))
    }
}

#[derive(Serialize)]
struct Info { mode: &'static str, drive: Option<String> }
#[tauri::command]
fn info() -> Info { Info { mode: mode(), drive: home().map(|d| d.path) } }

/// login.exe is done: upload.exe takes over (and removes login.exe).
#[tauri::command]
fn open_upload(app: AppHandle) -> Result<(), String> {
    std::process::Command::new(sibling("upload")).spawn().map_err(|e| format!("Couldn't open upload.exe: {e}"))?;
    app.exit(0);
    Ok(())
}
/// Logged out: put login.exe back and open it.
#[tauri::command]
fn open_login(app: AppHandle, running: State<Running>) -> Result<(), String> {
    stop(&running);
    let login = sibling("login");
    if !login.exists() { fs::copy(exe(), &login).map_err(|e| format!("Couldn't make login.exe: {e}"))?; }
    std::process::Command::new(&login).spawn().map_err(|e| format!("Couldn't open login.exe: {e}"))?;
    app.exit(0);
    Ok(())
}
/// login.exe is still closing when upload.exe starts, so this tries for a while.
fn remove_login() {
    let logged_in = home().is_some_and(|d| Path::new(&d.path).join(CONFIG_DIR).join("config.json").exists());
    if mode() != "upload" || !logged_in { return; }
    std::thread::spawn(|| for _ in 0..60 {
        let login = sibling("login");
        if !login.exists() || fs::remove_file(&login).is_ok() { return; }
        std::thread::sleep(Duration::from_millis(500));
    });
}

fn stop(running: &State<Running>) {
    if let Some((r, _lock)) = running.0.lock().unwrap().take() { r.stop(); }
}
#[tauri::command]
fn stop_receiving(running: State<Running>) { stop(&running) }

#[tauri::command]
fn start_receiving(app: AppHandle, running: State<Running>, drive: String, token: String) -> Result<(), String> {
    stop(&running);
    let folder = PathBuf::from(check_drive(&drive)?.path).join(CONFIG_DIR);
    let lock = fs::create_dir_all(&folder).and_then(|_| fs::File::create(folder.join("lock"))).ok();
    if let Some(l) = &lock {
        if matches!(l.try_lock(), Err(fs::TryLockError::WouldBlock)) { return Err("Matrix Files is already open in another window.".into()); }
    }
    let r = Receiver::new(API, &token, Box::new(OnDrive(drive)), Box::new(move |e: Event| { let _ = app.emit("receive", e); }));
    *running.0.lock().unwrap() = Some((r.clone(), lock));
    std::thread::spawn(move || r.run());
    Ok(())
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

fn main() {
    // Setup asks which drives can be used: "E:\|NAME|free|total", one a line.
    let args: Vec<String> = std::env::args().collect();
    if args.get(1).is_some_and(|a| a == "--drives") {
        let list: String = usable_drives().iter().map(|d| format!("{}|{}|{:.1} GB|{:.1} GB\r\n", d.path, d.label.replace('|', " "), d.free as f64 / 1e9, d.total as f64 / 1e9)).collect();
        let ok = args.get(2).is_some_and(|f| fs::write(f, list.encode_utf16().flat_map(u16::to_le_bytes).collect::<Vec<u8>>()).is_ok());
        std::process::exit(if ok { 0 } else { 1 });
    }
    remove_login();
    tauri::Builder::default()
        .manage(Running::default())
        .invoke_handler(tauri::generate_handler![
            info, list_drives, load_config, save_config, delete_config, open_upload, open_login, start_receiving, stop_receiving
        ])
        .setup(|app| {
            let title = match mode() { "login" => "Matrix Files: log in", _ => "Matrix Files" };
            let mut w = WebviewWindowBuilder::new(app, "main", WebviewUrl::default())
                .title(title).inner_size(460.0, 680.0).min_inner_size(360.0, 520.0);
            // The window's own files stay on the drive too, not on the computer.
            if let Some(d) = home() { w = w.data_directory(Path::new(&d.path).join(CONFIG_DIR).join("window")).incognito(true); }
            w.build()?;
            Ok(())
        })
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
        assert_eq!(target_folder(root, "matrix files/x"), root.join("x"));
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

    #[test]
    fn wifi_pieces_must_be_genuine() {
        use aes_gcm::{aead::AeadInPlace, Aes256Gcm, KeyInit, Nonce};
        use base64::{engine::general_purpose::STANDARD, Engine};
        let (key, mut data) = ([7u8; 32], b"hello".to_vec());
        let tag = Aes256Gcm::new_from_slice(&key).unwrap().encrypt_in_place_detached(Nonce::from_slice(&[1; 12]), b"id/3", &mut data).unwrap();
        let sent = [vec![1u8; 12], data, tag.to_vec()].concat();
        let k = STANDARD.encode(key);
        assert_eq!(receive::open(sent.clone(), &k, "id", 3).unwrap(), b"hello");
        assert!(receive::open(sent.clone(), &k, "id", 4).is_none(), "wrong piece");
        let mut bad = sent; bad[13] ^= 1;
        assert!(receive::open(bad, &k, "id", 3).is_none(), "changed on the way");
    }

    // Used by the end-to-end check: receives into MF_DIR until a file called "stop" appears there.
    #[test]
    #[ignore]
    fn receive_for_real() {
        struct Dir(PathBuf);
        impl Place for Dir {
            fn room(&self) -> Result<(u64, u64), String> { Ok((40_000_000_000, 0)) }
            fn paths(&self, dest: &str, name: &str, id: &str) -> Result<(PathBuf, PathBuf), String> {
                let f = target_folder(&self.0, dest);
                fs::create_dir_all(&f).unwrap();
                Ok((f.join(format!(".matrix-{id}.part")), free_name(&f, &clean_part(name).unwrap())))
            }
        }
        let dir = PathBuf::from(std::env::var("MF_DIR").unwrap());
        let r = Receiver::new(&std::env::var("MF_API").unwrap(), &std::env::var("MF_TOKEN").unwrap(), Box::new(Dir(dir.clone())),
            Box::new(|e| println!("{}", serde_json::to_string(&e).unwrap())));
        let r2 = r.clone();
        std::thread::spawn(move || { while !dir.join("stop").exists() { std::thread::sleep(Duration::from_millis(50)); } r2.stop(); });
        r.run();
    }
}
