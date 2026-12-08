#![no_main]
//! Funzioni sul testo degli SMS e sui numeri: conteggio, OTP, numeri, filtro spam.
use libfuzzer_sys::fuzz_target;
use sms_core::{otp, phone, segments, spam};

fuzz_target!(|data: &[u8]| {
    let s = String::from_utf8_lossy(data);
    let (a, b) = s.split_at(s.char_indices().nth(s.chars().count() / 2).map(|x| x.0).unwrap_or(0));
    let _ = segments::count(&s);
    let _ = otp::code(&s);
    let _ = phone::normalize(&s);
    let _ = phone::to_e164(a, b);
    let _ = phone::strip_trunk(a, b);
    let _ = phone::same_number(a, b);
    let _ = phone::thread_key(a, b);
    let _ = phone::group_key(&[a.to_string(), b.to_string()], "39");
    let _ = spam::matches(a, b);
    let _ = spam::matches_cc(a, b, "39");
    let rules = spam::Rules {
        block_hidden: true,
        block_unknown: false,
        block_foreign: true,
        block_telemarketing: true,
        home_cc: "39".into(),
        block_list: spam::Rules::parse_list(a),
        allow_list: spam::Rules::parse_list(b),
    };
    let _ = spam::verdict(&s, false, false, &rules);
    let _ = spam::suspects(&[a, b], &rules);
});
