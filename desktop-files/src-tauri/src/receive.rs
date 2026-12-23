//! Gets files onto the drive as fast as the connection allows. Pieces come straight from the
//! phone when it's on the same network (encrypted), otherwise straight from cloud storage,
//! several at once, and are written to the drive in order.
use aes_gcm::{aead::AeadInPlace, Aes256Gcm, KeyInit, Nonce, Tag};
use base64::{engine::general_purpose::STANDARD, Engine};
use serde::{Deserialize, Serialize};
use std::collections::{BTreeMap, HashMap, HashSet};
use std::fs::{self, File};
use std::io::{Read, Write};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering::SeqCst};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

const WORKERS: usize = 16;
const AHEAD: usize = 18; // pieces held in memory while an earlier one is still on its way

#[derive(Deserialize, Clone, Default)]
#[serde(rename_all = "camelCase", default)]
pub struct Entry {
    pub file_id: String,
    pub name: String,
    pub dest: String,
    pub size: u64,
    piece_size: u64, // 0: sent by an older phone app, pieces of any size
    pieces: Vec<Option<String>>,
    key: String,
    lan: Vec<String>,
}

/// How to fetch one piece straight from cloud storage.
#[derive(Deserialize, Default)]
#[serde(default)]
struct Pass { url: Option<String>, headers: HashMap<String, String> }

#[derive(Deserialize)]
struct Inbox { version: String, files: Vec<Entry> }

#[derive(Serialize, Clone, Debug)]
#[serde(tag = "kind", rename_all = "lowercase")]
pub enum Event {
    State { ok: bool, text: String },
    File { id: String, name: String, status: String, text: String, got: u64, size: u64, wifi: bool },
    Unpaired,
}

/// Where files go. Checked again for every file, so nothing is written anywhere else.
pub trait Place: Send + Sync {
    /// (bytes that may be used, biggest file or 0)
    fn room(&self) -> Result<(u64, u64), String>;
    /// (temporary file, final name)
    fn paths(&self, dest: &str, name: &str, id: &str) -> Result<(PathBuf, PathBuf), String>;
}

#[derive(PartialEq, Clone)]
enum Lan { Looking, At(String), Dead }

struct Active {
    entry: Entry,
    file: Option<File>,
    part: PathBuf,
    target: PathBuf,
    next: usize,                      // first piece nobody has taken yet
    again: Vec<usize>,                // pieces to fetch once more
    ready: BTreeMap<usize, Vec<u8>>,  // here, waiting for their turn
    written: usize,
    got: u64,
    lan: Lan,
    misses: u32,
    fails: u32,
    pause: Option<Instant>,
    told: bool,
    over: bool, // cancelled or given up: anything still arriving is thrown away
}

impl Active {
    fn count(&self) -> usize { self.entry.pieces.len() }
    /// The next piece that can be fetched right now.
    fn take(&mut self) -> Option<usize> {
        if self.pause.is_some_and(|t| t > Instant::now()) { return None; }
        let here = |s: &Self, i: usize| matches!(s.lan, Lan::At(_)) || (s.lan == Lan::Dead && s.entry.pieces[i].is_some());
        if let Some(k) = self.again.iter().position(|&i| here(self, i)) { return Some(self.again.remove(k)); }
        if self.next < self.count() && self.next < self.written + AHEAD && here(self, self.next) {
            self.next += 1;
            return Some(self.next - 1);
        }
        None
    }
}

enum Fail { Gone, Try(String) }

pub struct Receiver {
    api: String,
    token: String,
    agent: ureq::Agent,
    lan_agent: ureq::Agent,
    place: Box<dyn Place>,
    emit: Box<dyn Fn(Event) + Send + Sync>,
    stop: AtomicBool,
    files: Mutex<HashMap<String, Arc<Mutex<Active>>>>,
    order: Mutex<Vec<String>>,
    saved: Mutex<HashSet<String>>,
    held: Mutex<HashMap<String, Instant>>, // couldn't be saved: not tried again before this
    pub bytes: AtomicU64,
}

fn agent(connect: u64, read: u64, proxy: bool) -> ureq::Agent {
    let mut b = ureq::AgentBuilder::new()
        .timeout_connect(Duration::from_millis(connect))
        .timeout_read(Duration::from_secs(read))
        .try_proxy_from_env(proxy)
        .max_idle_connections(32)
        .max_idle_connections_per_host(20);
    if let Ok(tls) = native_tls::TlsConnector::new() { b = b.tls_connector(Arc::new(tls)); }
    b.build()
}

impl Receiver {
    pub fn new(api: &str, token: &str, place: Box<dyn Place>, emit: Box<dyn Fn(Event) + Send + Sync>) -> Arc<Self> {
        Arc::new(Receiver {
            api: api.into(), token: token.into(), agent: agent(15_000, 40, true), lan_agent: agent(1_500, 12, false), place, emit,
            stop: AtomicBool::new(false), files: Default::default(), order: Default::default(), saved: Default::default(),
            held: Default::default(), bytes: AtomicU64::new(0),
        })
    }
    pub fn stop(&self) { self.stop.store(true, SeqCst); }
    fn stopped(&self) -> bool { self.stop.load(SeqCst) }

    /// Runs until stopped or unpaired.
    pub fn run(self: &Arc<Self>) {
        let workers: Vec<_> = (0..WORKERS).map(|_| { let me = self.clone(); std::thread::spawn(move || me.work()) }).collect();
        let mut since = String::new();
        while !self.stopped() {
            match self.poll(&since) {
                Ok(v) => since = v,
                Err(Some(text)) => { (self.emit)(Event::State { ok: false, text }); since.clear(); self.nap(3000); }
                Err(None) => { self.stop(); (self.emit)(Event::Unpaired); }
            }
        }
        for w in workers { let _ = w.join(); }
        for (_, f) in self.files.lock().unwrap().drain() {
            let mut f = f.lock().unwrap();
            f.file = None;
            let _ = fs::remove_file(&f.part);
        }
    }
    fn nap(&self, ms: u64) {
        let end = Instant::now() + Duration::from_millis(ms);
        while !self.stopped() && Instant::now() < end { std::thread::sleep(Duration::from_millis(20)); }
    }

    fn poll(self: &Arc<Self>, since: &str) -> Result<String, Option<String>> {
        let (free, max) = self.place.room().map_err(Some)?;
        let r = self.agent.get(&format!("{}/drive/inbox", self.api))
            .query("v", "2").query("since", since).query("free", &free.to_string()).query("maxFile", &max.to_string())
            .set("Authorization", &format!("Bearer {}", self.token)).call();
        let r = match r {
            Ok(r) => r,
            Err(ureq::Error::Status(401, _)) => return Err(None),
            Err(ureq::Error::Status(c, _)) => return Err(Some(format!("Server error ({c})"))),
            Err(_) => return Err(Some("No internet connection".into())),
        };
        let inbox: Inbox = r.into_json().map_err(|_| Some("The connection dropped".to_string()))?;
        if self.stopped() { return Ok(inbox.version); }
        let busy = !inbox.files.is_empty();
        (self.emit)(Event::State { ok: true, text: if busy { "Receiving…" } else { "Waiting for files…" }.into() });
        self.update(inbox.files);
        Ok(inbox.version)
    }

    fn update(self: &Arc<Self>, list: Vec<Entry>) {
        let mut untold = vec![];
        let ids: HashSet<String> = list.iter().map(|e| e.file_id.clone()).collect();
        let mut files = self.files.lock().unwrap();
        // Taken off the list by the phone (cancelled): forget what was here of it.
        files.retain(|id, f| {
            if ids.contains(id) { return true; }
            if let Ok(mut f) = f.lock() {
                f.over = true; f.file = None; f.next = f.count(); f.again.clear(); f.ready.clear();
                let _ = fs::remove_file(&f.part);
            }
            false
        });
        *self.order.lock().unwrap() = list.iter().map(|e| e.file_id.clone()).collect();
        for e in list {
            if self.saved.lock().unwrap().contains(&e.file_id) { untold.push(e.file_id); continue; } // it wasn't told last time
            if let Some(f) = files.get(&e.file_id) {
                f.lock().unwrap().entry.pieces = e.pieces;
                continue;
            }
            if self.held.lock().unwrap().get(&e.file_id).is_some_and(|t| *t > Instant::now()) { continue; }
            let lan = if e.lan.is_empty() || e.key.is_empty() { Lan::Dead } else { Lan::Looking };
            let look = lan == Lan::Looking;
            self.tell(&e, "", "Starting…", 0, false);
            let f = Arc::new(Mutex::new(Active {
                entry: e.clone(), file: None, part: PathBuf::new(), target: PathBuf::new(), next: 0, again: vec![], ready: BTreeMap::new(),
                written: 0, got: 0, lan, misses: 0, fails: 0, pause: None, told: false, over: false,
            }));
            files.insert(e.file_id.clone(), f.clone());
            if look { let me = self.clone(); std::thread::spawn(move || me.look(f, e)); }
        }
        drop(files);
        for id in untold { self.ack(&id); }
    }

    /// Is the phone on this network? Every address it gave is tried at once.
    fn look(self: Arc<Self>, f: Arc<Mutex<Active>>, e: Entry) {
        let (tx, rx) = std::sync::mpsc::channel();
        for a in e.lan.clone() {
            let (tx, agent, id) = (tx.clone(), self.lan_agent.clone(), e.file_id.clone());
            std::thread::spawn(move || {
                let r = agent.get(&format!("http://{a}/{id}/hello")).timeout(Duration::from_millis(2500)).call();
                let ok = r.is_ok_and(|r| r.into_string().is_ok_and(|s| s == id));
                let _ = tx.send(ok.then_some(a));
            });
        }
        drop(tx);
        match rx.iter().flatten().next() {
            Some(a) => f.lock().unwrap().lan = Lan::At(a),
            None => self.lost_phone(&f),
        }
    }

    /// No direct line to the phone (any more): ask for what's missing through the cloud.
    fn lost_phone(&self, f: &Arc<Mutex<Active>>) {
        let (id, want) = {
            let mut f = f.lock().unwrap();
            f.lan = Lan::Dead;
            let want: Vec<usize> = (0..f.count()).filter(|i| f.entry.pieces[*i].is_none() && (*i >= f.next || f.again.contains(i))).collect();
            (f.entry.file_id.clone(), want)
        };
        if want.is_empty() { return; }
        for _ in 0..5 {
            let r = self.agent.post(&format!("{}/drive/inbox/want", self.api)).set("Authorization", &format!("Bearer {}", self.token))
                .send_json(serde_json::json!({ "fileId": id, "want": want }));
            if r.is_ok() || self.stopped() { return; }
            self.nap(1500);
        }
    }

    fn work(self: Arc<Self>) {
        while !self.stopped() {
            let order = self.order.lock().unwrap().clone();
            let idle = order.is_empty();
            let mut job = None;
            for id in order {
                let Some(f) = self.files.lock().unwrap().get(&id).cloned() else { continue };
                let Ok(mut a) = f.try_lock() else { continue };
                if let Some(i) = a.take() { drop(a); job = Some((f, i)); break; }
                if a.next == 0 && !a.told && a.lan == Lan::Dead { a.told = true; self.tell(&a.entry, "", "Your phone is sending it…", 0, false); }
            }
            match job {
                Some((f, i)) => self.fetch(&f, i),
                None => std::thread::sleep(Duration::from_millis(if idle { 150 } else { 20 })),
            }
        }
    }

    fn fetch(&self, f: &Arc<Mutex<Active>>, i: usize) {
        let (e, lan, fails) = { let a = f.lock().unwrap(); (a.entry.clone(), a.lan.clone(), a.fails) };
        let len = if e.piece_size == 0 { None } else { Some((e.size - i as u64 * e.piece_size).min(e.piece_size) as usize) };
        let wifi = matches!(lan, Lan::At(_));
        let got = match &lan {
            Lan::At(a) => self.from_phone(a, &e, i, len.unwrap_or(0)),
            _ => match &e.pieces[i] { Some(p) => self.from_cloud(p, len, fails % 2 == 0), None => Err(Fail::Try(String::new())) },
        };
        match got {
            Ok(bytes) => {
                self.bytes.fetch_add(bytes.len() as u64, SeqCst);
                if let Err(text) = self.write(f, i, bytes, wifi) { self.give_up(&e, &text, 30) }
            }
            Err(Fail::Gone) => {
                self.give_up(&e, "This file is no longer on the server", 3600);
                self.ack(&e.file_id);
            }
            Err(Fail::Try(text)) => {
                let mut a = f.lock().unwrap();
                if a.over { return; }
                a.again.push(i);
                a.again.sort();
                if wifi {
                    a.misses += 1;
                    // Pieces that were on their way when the line went are asked for as well.
                    if a.misses >= 3 || a.lan == Lan::Dead { drop(a); self.lost_phone(f); }
                } else {
                    a.fails += 1;
                    a.pause = Some(Instant::now() + Duration::from_millis(400 * a.fails.min(10) as u64));
                    if a.fails >= 40 { drop(a); self.give_up(&e, &text, 30); }
                }
            }
        }
    }

    fn from_cloud(&self, id: &str, len: Option<usize>, direct: bool) -> Result<Vec<u8>, Fail> {
        // Straight from cloud storage; every second try goes through the server instead.
        let lost = || Fail::Try("The connection dropped".into());
        let file = format!("{}/files/{id}", self.api);
        let ask = |url: &str| self.agent.get(url).call().map_err(|e| match e { ureq::Error::Status(404 | 410, _) => Fail::Gone, _ => lost() });
        if direct {
            let p: Pass = ask(&format!("{file}/direct"))?.into_json().map_err(|_| lost())?;
            if let Some(url) = p.url {
                let r = p.headers.iter().fold(self.agent.get(&url), |r, (k, v)| r.set(k, v)).call().map_err(|_| lost())?;
                return read(r, len);
            }
        }
        let r = ask(&format!("{file}/download"))?;
        read(r, len)
    }

    fn from_phone(&self, addr: &str, e: &Entry, i: usize, len: usize) -> Result<Vec<u8>, Fail> {
        let r = self.lan_agent.get(&format!("http://{addr}/{}/{i}", e.file_id)).call().map_err(|_| Fail::Try("Lost the phone".into()))?;
        open(read(r, Some(len + 28))?, &e.key, &e.file_id, i).ok_or(Fail::Try("That piece was damaged".into()))
    }

    fn write(&self, f: &Arc<Mutex<Active>>, i: usize, bytes: Vec<u8>, wifi: bool) -> Result<(), String> {
        let mut a = f.lock().unwrap();
        if self.stopped() || a.over { return Ok(()); }
        a.misses = 0; a.fails = 0; a.pause = None;
        a.ready.insert(i, bytes);
        if a.file.is_none() {
            let (usable, max) = self.place.room()?;
            if a.entry.size > usable { return Err("Not enough space on the drive".into()); }
            if max > 0 && a.entry.size > max { return Err("This drive is FAT32, which can't hold files over 4 GB. Format it as exFAT for bigger files.".into()); }
            let (part, target) = self.place.paths(&a.entry.dest, &a.entry.name, &a.entry.file_id)?;
            a.file = Some(File::create(&part).map_err(|e| e.to_string())?);
            a.part = part; a.target = target;
        }
        while let Some(b) = { let n = a.written; a.ready.remove(&n) } {
            a.got += b.len() as u64;
            if a.got > a.entry.size { return Err("The file is bigger than expected".into()); }
            a.file.as_mut().unwrap().write_all(&b).map_err(|_| "Couldn't write to the drive. Is it still plugged in?".to_string())?;
            a.written += 1;
        }
        if a.written < a.count() {
            self.tell(&a.entry, "", "", a.got, wifi);
            return Ok(());
        }
        if a.got != a.entry.size { return Err("The download was cut off".into()); }
        self.tell(&a.entry, "", "Finishing…", a.got, wifi);
        // Really on the stick before it counts as saved, so it's safe to pull out afterwards.
        a.file.take().unwrap().sync_all().map_err(|e| e.to_string())?;
        let id = a.entry.file_id.clone();
        let (_, target) = self.place.paths(&a.entry.dest, &a.entry.name, &id)?; // the name may have been taken meanwhile
        fs::rename(&a.part, &target).map_err(|e| e.to_string())?;
        a.target = target;
        self.saved.lock().unwrap().insert(id.clone());
        self.tell(&a.entry, "ok", &format!("Saved to {}", a.target.display()), a.got, wifi);
        drop(a);
        self.files.lock().unwrap().remove(&id);
        self.ack(&id);
        Ok(())
    }

    fn give_up(&self, e: &Entry, text: &str, secs: u64) {
        self.held.lock().unwrap().insert(e.file_id.clone(), Instant::now() + Duration::from_secs(secs));
        let f = self.files.lock().unwrap().remove(&e.file_id);
        if let Some(f) = f {
            let mut a = f.lock().unwrap();
            a.over = true; a.file = None; a.next = a.count(); a.again.clear(); a.ready.clear();
            let _ = fs::remove_file(&a.part);
            self.tell(e, "bad", text, 0, false);
        }
    }

    fn ack(&self, id: &str) {
        let _ = self.agent.post(&format!("{}/drive/inbox/ack", self.api)).set("Authorization", &format!("Bearer {}", self.token))
            .send_json(serde_json::json!({ "fileId": id }));
    }
    fn tell(&self, e: &Entry, status: &str, text: &str, got: u64, wifi: bool) {
        (self.emit)(Event::File { id: e.file_id.clone(), name: e.name.clone(), status: status.into(), text: text.into(), got, size: e.size, wifi });
    }
}

fn read(r: ureq::Response, len: Option<usize>) -> Result<Vec<u8>, Fail> {
    let cut = || Fail::Try("The connection dropped".into());
    let most = len.unwrap_or(64 << 20);
    let mut out = Vec::with_capacity(len.unwrap_or(1 << 20));
    r.into_reader().take(most as u64 + 1).read_to_end(&mut out).map_err(|_| cut())?;
    if out.len() > most || len.is_some_and(|n| n != out.len()) { return Err(cut()); }
    Ok(out)
}

/// Unlocks a piece that came over wifi: nonce, data, tag. The file and piece number are part of
/// the check, so nothing on the network can read, change or swap pieces.
pub fn open(mut b: Vec<u8>, key: &str, id: &str, i: usize) -> Option<Vec<u8>> {
    if b.len() < 28 { return None; }
    let cipher = Aes256Gcm::new_from_slice(&STANDARD.decode(key).ok()?).ok()?;
    let tag = b.split_off(b.len() - 16);
    let mut data = b.split_off(12);
    cipher.decrypt_in_place_detached(Nonce::from_slice(&b), format!("{id}/{i}").as_bytes(), &mut data, Tag::from_slice(&tag)).ok()?;
    Some(data)
}
