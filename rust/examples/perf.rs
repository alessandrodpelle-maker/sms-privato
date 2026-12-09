//! Misure delle operazioni del nucleo Rust (`cargo run --release --example perf`).
//! Archivio sintetico: 200 conversazioni, testi realistici di lunghezza variabile.
//! I tempi sono del computer su cui gira (non di un telefono): servono per i confronti prima/dopo.

use sms_core::{e2e, phone, segments, store::{Folder, Message, Store}};
use std::time::Instant;

fn msg(i: usize) -> Message {
    let t = i % 200;
    Message {
        id: 0,
        thread: format!("+39333{:07}", t),
        address: format!("+39333{:07}", t),
        body: format!("Messaggio numero {i}: ci vediamo domani alle {} per il caffè, ok? 😀 {}", i % 24, "testo ".repeat(i % 12)),
        date_ms: 1_700_000_000_000 + i as i64 * 60_000,
        folder: if i.is_multiple_of(2) { Folder::Inbox } else { Folder::Sent },
        read: true,
        sub_id: -1,
        status: 0,
        attachments: vec![],
        flags: 0,
        raw: String::new(),
    }
}

/// Memoria residente del processo in KB (Linux), 0 se non disponibile.
fn rss_kb() -> u64 {
    std::fs::read_to_string("/proc/self/status").ok()
        .and_then(|s| s.lines().find(|l| l.starts_with("VmRSS:")).and_then(|l| l.split_whitespace().nth(1)?.parse().ok()))
        .unwrap_or(0)
}

fn time<T>(label: &str, reps: u32, mut f: impl FnMut() -> T) -> T {
    let mut out = None;
    let start = Instant::now();
    for _ in 0..reps {
        out = Some(std::hint::black_box(f()));
    }
    let per = start.elapsed().as_secs_f64() * 1000.0 / reps as f64;
    println!("{label:<48} {per:>10.3} ms");
    out.unwrap()
}

fn main() {
    let dir = std::env::temp_dir().join(format!("perf-{}", std::process::id()));
    std::fs::create_dir_all(&dir).unwrap();
    let key = [7u8; 32];
    for n in [10_000usize, 50_000] {
        let path = dir.join(format!("a{n}.bin"));
        let _ = std::fs::remove_file(&path);
        let mut s = Store::open(&path, &key).unwrap();
        time(&format!("[{n}] inserimento in blocco (import)"), 1, || s.insert_many((0..n).map(msg).collect()).unwrap().len());
        time(&format!("[{n}] inserimento di 1 messaggio"), 200, || s.insert(msg(n + 1)).unwrap());
        drop(s);
        let base = rss_kb();
        let size = std::fs::metadata(&path).unwrap().len();
        println!("{:<48} {:>10.1} KB", format!("[{n}] dimensione archivio"), size as f64 / 1024.0);
        let mut s = time(&format!("[{n}] apertura archivio (avvio app)"), 3, || Store::open(&path, &key).unwrap());
        println!("{:<48} {:>10.1} MB", format!("[{n}] memoria dell'archivio aperto"), rss_kb().saturating_sub(base) as f64 / 1024.0);
        time(&format!("[{n}] elenco conversazioni"), 20, || s.threads(false).len());
        time(&format!("[{n}] apertura di una chat"), 50, || s.messages("+393330000007").len());
        time(&format!("[{n}] ricerca \"caffè\" (limite 200)"), 20, || s.search("caffè", 200).len());
        time(&format!("[{n}] ricerca senza risultati"), 20, || s.search("zzzqqq", 200).len());
        time(&format!("[{n}] compattazione"), 1, || s.compact().unwrap());
    }
    let mut a = e2e::Entry::new("t", [1u8; 32], 0, 1_700_000_000);
    let mut b = e2e::Entry::new("t", [1u8; 32], 1, 1_700_000_000);
    let mut i = 0u64;
    let sms = time("E2E cifratura SMS (160 car.)", 2000, || { i += 1; a.encrypt(&"x".repeat(160), 1_700_000_000 + i).unwrap() });
    time("E2E decifratura SMS", 1, || b.decrypt_at(&sms, 1_700_000_100).is_ok());
    time("conteggio segmenti (300 car. con emoji)", 20000, || segments::count(&"ciao 😀 ".repeat(40)));
    time("normalizzazione numero (thread_key)", 20000, || phone::thread_key("333 123 4567", "39"));
    std::fs::remove_dir_all(&dir).ok();
}
