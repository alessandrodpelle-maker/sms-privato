#![no_main]
//! Archivio con coda alterata: l'apertura non deve mai andare in panic.
use libfuzzer_sys::fuzz_target;
use sms_core::store::{Folder, Message, Store, STATUS_NONE};
use std::io::Write;

fuzz_target!(|data: &[u8]| {
    let dir = std::env::temp_dir().join(format!("fz_arch_{}", std::process::id()));
    let _ = std::fs::create_dir_all(&dir);
    let p = dir.join("a.db");
    let _ = std::fs::remove_file(&p);
    let key = [3u8; 32];
    {
        let mut s = Store::open(&p, &key).unwrap();
        let m = Message { id: 0, thread: "+391".into(), address: "+391".into(), body: "ciao".into(), date_ms: 1, folder: Folder::Inbox, read: false, sub_id: -1, status: STATUS_NONE, attachments: vec![], flags: 0, raw: String::new() };
        s.insert(m).unwrap();
    }
    // byte arbitrari in coda (record finto o troncato)
    let mut f = std::fs::OpenOptions::new().append(true).open(&p).unwrap();
    f.write_all(data).unwrap();
    drop(f);
    let _ = Store::open(&p, &key);
});
