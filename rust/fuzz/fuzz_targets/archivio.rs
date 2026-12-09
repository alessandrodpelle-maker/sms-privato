#![no_main]
//! Archivio alterato (coda aggiunta o byte sovrascritti in mezzo): l'apertura con recupero non deve
//! mai andare in panic, e un secondo avvio deve aprire l'archivio ripulito.
use libfuzzer_sys::fuzz_target;
use sms_core::store::{Folder, Message, Store, STATUS_NONE};

fuzz_target!(|data: &[u8]| {
    if data.len() < 3 {
        return;
    }
    let dir = std::env::temp_dir().join(format!("fz_arch_{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).unwrap();
    let p = dir.join("a.db");
    let key = [3u8; 32];
    {
        let mut s = Store::open(&p, &key).unwrap();
        for i in 0..5 {
            let m = Message { id: 0, thread: "+391".into(), address: "+391".into(), body: format!("ciao {i}"), date_ms: i, folder: Folder::Inbox, read: false, sub_id: -1, status: STATUS_NONE, attachments: vec![], flags: 0, raw: String::new() };
            s.insert(m).unwrap();
        }
    }
    let mut raw = std::fs::read(&p).unwrap();
    let mode = data[0] % 3;
    let at = 80 + (u16::from_le_bytes([data[1], data[2]]) as usize) % (raw.len() - 80);
    let payload = &data[3..];
    match mode {
        0 => raw.extend_from_slice(payload),
        1 => { for (i, b) in payload.iter().enumerate() { if at + i < raw.len() { raw[at + i] ^= b; } } }
        _ => { raw.splice(at..at, payload.iter().copied()); }
    }
    std::fs::write(&p, &raw).unwrap();
    let first = Store::open(&p, &key).map(|s| s.len());
    let second = Store::open(&p, &key).map(|s| s.len());
    if let Ok(n) = first {
        assert!(n <= 5);
        assert_eq!(second.ok(), Some(n), "il secondo avvio deve vedere gli stessi messaggi");
    }
});
