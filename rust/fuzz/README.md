# Fuzzing di sms_core

Richiede Rust nightly e `cargo install cargo-fuzz`. Dalla cartella `rust/`:

    cargo +nightly fuzz run mms      -- -max_total_time=600   # PDU MMS (WAP push, scaricati, conferme)
    cargo +nightly fuzz run e2e      -- -max_total_time=600   # SMS cifrati, codici chiave, portachiavi
    cargo +nightly fuzz run testo    -- -max_total_time=600   # conteggio SMS, OTP, numeri, filtro spam
    cargo +nightly fuzz run archivio -- -max_total_time=600   # archivio con coda alterata

Audit del 2026-12-08: 10 minuti per bersaglio, circa 8,5 milioni di input, nessun crash.
