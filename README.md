# SMS Privato

App SMS per Android (**arm64-v8a**, Android 10+) con la logica scritta in **Rust**,
sorella di [Dialer Privato](https://github.com/alessandrodpelle-maker/dialer-privato):
stessa interfaccia, stesse scelte di privacy. Nessun servizio Google, nessuna
telemetria, **nessun permesso INTERNET**.

I messaggi **non** finiscono nell'archivio SMS di sistema, dove ogni app con il
permesso SMS può leggerli: restano solo in un **archivio cifrato** dentro l'app.

## Architettura

```
┌──────────────── Kotlin (strato minimo, solo API Android) ───────────────┐
│ MainActivity          conversazioni, non letti, spam, ricerca           │
│ ConversationActivity  fumetti, campo di testo, contatore SMS, doppia SIM│
│ SmsReceiver           SMS in arrivo (ruolo di app SMS predefinita)      │
│ SmsSender/SentReceiver invio, esito e conferme di consegna              │
│ Notifier              notifiche con risposta diretta e "Copia codice"   │
│ KeyVault              chiave dell'archivio protetta da Android Keystore │
└──────────────────────────────┬──────────────────────────────────────────┘
                               │ JNI  (NativeCore.kt ⇄ jni_bridge.rs)
┌──────────────────────────────▼──────── Rust: libsms_core.so ────────────┐
│ store.rs     archivio cifrato XChaCha20-Poly1305, registro in sola      │
│              aggiunta, rileva record alterati/spostati, compattazione   │
│ segments.rs  parti SMS e caratteri rimasti (GSM 7 bit / UCS-2)          │
│ otp.rs       riconoscimento dei codici di verifica                      │
│ spam.rs      filtro spam locale (ripreso dal dialer)                    │
│ phone.rs     normalizzazione numeri e chiave di conversazione           │
└─────────────────────────────────────────────────────────────────────────┘
```

Dal dialer sono ripresi tema, colori d'accento, componenti dell'interfaccia,
blocco dell'app (PIN, impronta, scorrimento), traduzioni, filtro spam,
numeri bloccati di sistema e i controlli di sicurezza della CI.

## Funzioni

- Conversazioni con ricerca nel testo (in Rust, senza distinguere maiuscole e accenti),
  schede **Conversazioni / Non letti / Spam**, bozze salvate anch'esse cifrate.
- Invio e ricezione SMS, messaggi lunghi, **doppia SIM**, conferme di consegna (facoltative),
  nuovo tentativo per i messaggi non inviati, "Rispondi con un messaggio" dalle chiamate.
- **Notifiche** con risposta diretta, "Segna come letto" e **"Copia codice"** per i codici di
  verifica (gli appunti lo segnano come dato sensibile); sulla schermata di blocco solo
  "Nuovo messaggio" (predefinito).
- **Filtro spam** solo locale: call center 0843/0844, mittenti non in rubrica, numeri esteri,
  elenco di schemi ed eccezioni; i messaggi fermati vanno nello Spam senza notifica.
- **Privacy**: screenshot bloccati di default, tastiera in incognito, eliminazione automatica
  dei messaggi vecchi, blocco dell'app.
- **Importazione** degli SMS della app precedente nell'archivio cifrato, con la scelta di
  cancellarli dall'archivio di sistema.
- **Backup cifrato** `.spbk` (PBKDF2 600.000 iterazioni + AES-256-GCM) per spostare messaggi e
  impostazioni su un altro telefono, senza cloud.
- 9 lingue, come il dialer.

MMS: ricezione con scaricamento automatico, foto nei fumetti, invio di una foto con testo, gruppi in arrivo. Le foto inviate perdono i dati EXIF (posizione GPS compresa) e tutti gli allegati restano cifrati nell'archivio. Ancora da fare: nuove conversazioni di gruppo, video e audio.
RCS non è possibile: il servizio è chiuso nell'app di Google.

## Archivio cifrato

- File `no_backup/messaggi.store` nella memoria privata dell'app.
- Chiave casuale di 32 byte, cifrata con una chiave AES dell'Android Keystore che non lascia
  mai il telefono.
- Ogni modifica è un record cifrato a sé con nonce casuale; i dati autenticati legano il record
  al file e alla sua posizione. Un record finale incompleto (spegnimento durante la scrittura)
  viene scartato; qualsiasi altra alterazione blocca l'apertura senza toccare il file.
- Se cambi app SMS, esporta prima un backup o usa la nuova app per importare: i messaggi di
  SMS Privato non sono visibili alle altre app.

## Compilare

Requisiti: JDK 17, Android SDK (platform 35), Android NDK r26+, Rust stabile.

```bash
rustup target add aarch64-linux-android
cargo install cargo-ndk
export ANDROID_HOME=~/Android/Sdk
export ANDROID_NDK_HOME=$ANDROID_HOME/ndk/<versione>

cd rust && cargo test && cd ..           # test della logica Rust
cd android && ./gradlew assembleRelease  # compila anche la libreria Rust
```

Su GitHub la firma fissa si attiva con i segreti `KEYSTORE_B64` (keystore PKCS12 in base64,
alias `sms`) e `KEYSTORE_PASSWORD`. Senza, l'APK usa una chiave di debug temporanea e gli
aggiornamenti non si installano sopra la versione precedente.

## Primo avvio

1. Apri "SMS Privato" e accetta di impostarla come app SMS predefinita.
2. Concedi rubrica, telefono (solo elenco SIM) e notifiche.
3. Scegli se importare gli SMS della app precedente.

## Licenza

GNU GPL v3 o successiva, come Dialer Privato. Vedi [LICENSE](LICENSE).

## Crittografia end-to-end (SMS)

Due persone che usano SMS Privato possono cifrare i loro SMS con una chiave condivisa:
dettagli della chat → "Crittografia end-to-end" → genera una chiave e passala all'altra persona
(meglio di persona o a voce), oppure inserisci quella ricevuta. Il "codice di verifica" deve
essere uguale sui due telefoni. Gli SMS partono come `SPE1:…` (XChaCha20-Poly1305, nonce casuale,
protezione dai messaggi ripetuti e rimandati indietro) e occupano circa il doppio dello spazio.
Il gestore vede ancora chi scrive a chi e quando, non il testo. Gli MMS non sono cifrati.
Le chiavi stanno cifrate nell'archivio dell'app e non sono incluse nel backup.
