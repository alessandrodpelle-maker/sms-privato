#![no_main]
//! SMS cifrati arbitrari, codici chiave arbitrari, portachiavi arbitrari, decifratura manuale e cambio ruolo.
use libfuzzer_sys::fuzz_target;
use sms_core::e2e;

fuzz_target!(|data: &[u8]| {
    let s = String::from_utf8_lossy(data);
    let mut a = e2e::Entry::new("+391", [7u8; 32], 1, 0);
    let now = 1_765_000_000u64 + u64::from(data.first().copied().unwrap_or(0)) * 86_400;
    let _ = a.decrypt_at(&s, now);
    let _ = e2e::decrypt_with_key(&[7u8; 32], &s);
    let _ = e2e::parse_code(&s);
    let _ = e2e::looks_encrypted(&s);
    if let Some(mut ring) = e2e::KeyRing::decode(data) {
        let _ = ring.encode();
        let threads: Vec<String> = ring.entries.iter().map(|e| e.thread.clone()).collect();
        for t in threads {
            let _ = ring.can_swap_role(&t);
            let _ = ring.swap_role(&t);
            let _ = ring.reset_time(&t);
            let _ = ring.can_undo_swap(&t);
            let _ = ring.undo_swap(&t);
            let _ = ring.decrypt_manual(&t, [7u8; 32], &s, true, 0);
        }
    }
    let mut ring = e2e::KeyRing::default();
    let _ = ring.decrypt_manual("+391", [7u8; 32], &s, data.first() == Some(&1), 0);
    // un testo qualsiasi cifrato e decifrato torna uguale (salvo i NUL finali, tolti dal riempimento)
    let mut b = e2e::Entry::new("+392", [7u8; 32], 0, 0);
    let ct = b.encrypt(&s, 1).unwrap();
    let mut c = e2e::Entry::new("+391", [7u8; 32], 1, 0);
    assert_eq!(c.decrypt_at(&ct, 1).unwrap().0.as_str(), s.trim_end_matches('\0'));
});
