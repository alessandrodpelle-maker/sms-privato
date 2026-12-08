#![no_main]
//! PDU MMS arbitrarie (notifica WAP push, messaggio scaricato, conferma di invio):
//! nessun panic, nessun ciclo infinito, nessuna allocazione enorme.
use libfuzzer_sys::fuzz_target;
use sms_core::mms;

fuzz_target!(|data: &[u8]| {
    let _ = mms::message_type(data);
    let _ = mms::parse_notification(data);
    let _ = mms::parse_send_conf(data);
    if let Ok(r) = mms::parse_retrieve(data) {
        let _ = mms::participants(&r, "+393331234567", "39");
        for p in &r.parts {
            let _ = p.text();
            let _ = p.is_text();
        }
        // rilettura di ciò che scriviamo noi
        let to = vec!["+393331234567".to_string()];
        let pdu = mms::encode_send_req("t", &to, "", false, &r.parts);
        let _ = mms::parse_retrieve(&pdu);
    }
});
