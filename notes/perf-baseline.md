# Base di partenza per il report prestazioni (v0.3.7-build32, commit 74167b6)

Misurato il 2026-12-09. Le misure Rust sono del container (Intel Xeon 2,3 GHz, 4 core), non di un telefono: servono per il confronto prima/dopo.

## APK (misurato)
- APK firmato: 1.064.340 byte
- lib/arm64-v8a/libsms_core.so: 667.552 byte (non compresso)
- classes.dex: 276.148 byte

## Nucleo Rust (`cargo run --release --example perf`)
```
[10000] inserimento in blocco (import)               33.278 ms
[10000] inserimento di 1 messaggio                    0.112 ms
[10000] dimensione archivio                          2136.0 KB
[10000] apertura archivio (avvio app)                25.911 ms
[10000] memoria dell'archivio aperto                    6.5 MB
[10000] elenco conversazioni                          4.362 ms
[10000] apertura di una chat                          0.245 ms
[10000] ricerca "caffè" (limite 200)                 12.150 ms
[10000] ricerca senza risultati                      13.134 ms
[10000] compattazione                                32.621 ms
[50000] inserimento in blocco (import)              160.763 ms
[50000] inserimento di 1 messaggio                    0.093 ms
[50000] dimensione archivio                         10561.8 KB
[50000] apertura archivio (avvio app)               118.695 ms
[50000] memoria dell'archivio aperto                   31.8 MB
[50000] elenco conversazioni                         15.724 ms
[50000] apertura di una chat                          0.966 ms
[50000] ricerca "caffè" (limite 200)                 53.715 ms
[50000] ricerca senza risultati                      58.693 ms
[50000] compattazione                               129.328 ms
E2E cifratura SMS (160 car.)                          0.003 ms
E2E decifratura SMS                                   0.009 ms
conteggio segmenti (300 car. con emoji)               0.001 ms
normalizzazione numero (thread_key)                   0.000 ms
```
