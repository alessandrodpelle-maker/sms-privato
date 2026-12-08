#![no_main]
//! SMS cifrati arbitrari e codici chiave arbitrari.
use libfuzzer_sys::fuzz_target;
use sms_core::e2e;

fuzz_target!(|data: &[u8]| {
    let s = String::from_utf8_lossy(data);
    let mut a = e2e::Entry::new("+391", [7u8; 32], 1, 0);
    let _ = a.decrypt(&s);
    let _ = e2e::decrypt_with_key(&[7u8; 32], &s);
    let _ = e2e::parse_code(&s);
    let _ = e2e::looks_encrypted(&s);
    let _ = e2e::KeyRing::decode(data);
    // un testo qualsiasi cifrato e decifrato torna uguale
    let b = e2e::Entry::new("+392", [7u8; 32], 0, 0);
    let ct = b.encrypt(&s, 1).unwrap();
    let mut c = e2e::Entry::new("+391", [7u8; 32], 1, 0);
    assert_eq!(c.decrypt(&ct).unwrap().0.as_str(), &*s);
});
