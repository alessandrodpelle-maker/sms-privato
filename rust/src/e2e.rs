//! Cifratura end-to-end degli SMS con una chiave condivisa tra due persone.
//!
//! Primitive: solo XChaCha20-Poly1305 (crate `chacha20poly1305` di RustCrypto, verificato da
//! NCC Group), la stessa già usata per l'archivio. Nessun algoritmo fatto in casa.
//!
//! - La chiave (32 byte casuali) la crea una delle due persone e la passa all'altra a voce, di
//!   persona o con un canale di sua scelta, come codice di 56 caratteri con controllo.
//! - Chi crea la chiave ha il ruolo 0, chi la inserisce il ruolo 1. Il ruolo di chi scrive è nei
//!   dati autenticati: un messaggio rimandato indietro al suo autore non viene accettato.
//! - Nonce casuale di 24 byte per ogni messaggio; il destinatario ricorda gli ultimi nonce visti
//!   e rifiuta un SMS ripetuto (replay).
//! - Formato nel SMS: `SPE1:` + base64 di [ruolo | nonce 24 | cifrato(ora u32 | testo | zeri) + tag 16].
//!   Gli zeri finali portano il testo cifrato a multipli di 16 byte, così la lunghezza dell'SMS
//!   non rivela quella esatta del messaggio.
//!   Solo caratteri dell'alfabeto GSM base, quindi 160 caratteri per SMS (non 70).
//!
//! Il gestore vede ancora chi scrive a chi e quando, non il contenuto.

use crate::store::{R, W};
use blake2::digest::Mac;
use blake2::Blake2sMac256;
use chacha20poly1305::aead::{Aead, KeyInit, Payload};
use chacha20poly1305::{XChaCha20Poly1305, XNonce};
use std::collections::VecDeque;
use zeroize::Zeroizing;

pub const PREFIX: &str = "SPE1:";
const AAD: &[u8] = b"SMS Privato E2E v1";
/// Nonce ricordati per conversazione (contro i messaggi ripetuti).
const SEEN_MAX: usize = 2000;
/// Un messaggio scritto più di 7 giorni prima dell'ultimo accettato è considerato ripetuto:
/// copre il caso in cui il nonce è uscito dalla memoria dei nonce visti.
const MAX_AGE_S: u32 = 7 * 24 * 3600;
/// Un'ora di scrittura più avanti di così rispetto al nostro orologio è sbagliata (telefono del
/// mittente con la data errata): il messaggio si accetta ma non diventa il riferimento.
const FUTURE_SLACK_S: u32 = 24 * 3600;
/// Lunghezza del codice della chiave: 32 byte di chiave + 3 di controllo, in base32.
const CODE_BYTES: usize = 35;
/// Il testo in chiaro (ora + messaggio) si riempie fino a un multiplo di questi byte.
const PAD: usize = 16;

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum E2eError {
    /// Non è un messaggio cifrato di SMS Privato.
    NotEncrypted,
    /// Struttura non valida (SMS troncato o alterato).
    Malformed,
    /// Chiave diversa da quella del mittente, o testo alterato.
    BadKey,
    /// Lo stesso messaggio è già arrivato (o è un nostro messaggio rimandato indietro).
    Replay,
    /// Messaggio valido ma con il nostro stesso ruolo, e non scritto da noi: succede quando
    /// entrambi hanno inserito la chiave (nessuno dei due risulta "creatore").
    SameRole,
}

/// Chiave di una conversazione.
#[derive(Clone)]
pub struct Entry {
    pub thread: String,
    pub key: Zeroizing<[u8; 32]>,
    /// 0 = l'ho creata io, 1 = l'ho ricevuta.
    pub role: u8,
    pub created_s: u64,
    /// Invio cifrato attivo (si può sospendere senza perdere la chiave).
    pub send_encrypted: bool,
    seen: VecDeque<[u8; 8]>,
    /// Ora di scrittura (secondi, 32 bit) del messaggio più recente accettato.
    last_ts: u32,
    /// Nonce dei messaggi inviati da noi: un nostro messaggio rimandato indietro si riconosce.
    sent: VecDeque<[u8; 8]>,
    /// È già arrivato almeno un messaggio decifrato dall'altra persona.
    received: bool,
    /// Ruolo cambiato a mano: si può annullare finché non arriva un messaggio decifrato.
    swapped: bool,
}

impl Entry {
    pub fn new(thread: &str, key: [u8; 32], role: u8, now_s: u64) -> Entry {
        Entry {
            thread: thread.to_string(),
            key: Zeroizing::new(key),
            role,
            created_s: now_s,
            send_encrypted: true,
            seen: VecDeque::new(),
            last_ts: 0,
            sent: VecDeque::new(),
            received: false,
            swapped: false,
        }
    }

    fn cipher(&self) -> XChaCha20Poly1305 {
        XChaCha20Poly1305::new(self.key.as_ref().into())
    }

    /// Cifra un testo per l'invio.
    pub fn encrypt(&mut self, text: &str, now_s: u64) -> Option<String> {
        let mut nonce = [0u8; 24];
        getrandom::getrandom(&mut nonce).ok()?;
        let len = (4 + text.len()).div_ceil(PAD) * PAD;
        let mut plain = Zeroizing::new(Vec::with_capacity(len));
        plain.extend_from_slice(&(now_s as u32).to_be_bytes());
        plain.extend_from_slice(text.as_bytes());
        plain.resize(len, 0);
        let ct = self
            .cipher()
            .encrypt(XNonce::from_slice(&nonce), Payload { msg: &plain, aad: &aad(self.role) })
            .ok()?;
        let mut out = Vec::with_capacity(1 + 24 + ct.len());
        out.push(self.role);
        out.extend_from_slice(&nonce);
        out.extend_from_slice(&ct);
        let mut tag8 = [0u8; 8];
        tag8.copy_from_slice(&nonce[..8]);
        self.sent.push_back(tag8);
        while self.sent.len() > SEEN_MAX {
            self.sent.pop_front();
        }
        Some(format!("{PREFIX}{}", base64(&out)))
    }

    /// Come [`Entry::decrypt_at`] con un orologio "infinito" (solo per i test).
    #[cfg(test)]
    pub fn decrypt(&mut self, sms: &str) -> Result<(Zeroizing<String>, u32), E2eError> {
        self.decrypt_at(sms, u64::from(u32::MAX))
    }

    /// Il cambio di ruolo ha senso solo per chi ha inserito la chiave e non ha ancora ricevuto
    /// nulla: altrimenti un messaggio con il nostro ruolo è un nostro messaggio rimandato indietro.
    pub fn can_swap_role(&self) -> bool {
        self.role == 1 && !self.received
    }

    /// Il cambio di ruolo si può annullare finché non arriva un messaggio decifrato (che conferma
    /// che il ruolo nuovo è quello giusto).
    pub fn can_undo_swap(&self) -> bool {
        self.swapped && !self.received
    }

    /// Decifra un SMS ricevuto; restituisce testo e ora di scrittura (secondi, 32 bit).
    /// `now_s` è l'ora del nostro telefono.
    pub fn decrypt_at(&mut self, sms: &str, now_s: u64) -> Result<(Zeroizing<String>, u32), E2eError> {
        let raw = parse(sms)?;
        let sender = raw[0];
        if sender > 1 {
            return Err(E2eError::Malformed);
        }
        let nonce = &raw[1..25];
        let mut tag8 = [0u8; 8];
        tag8.copy_from_slice(&nonce[..8]);
        // il mittente ha il ruolo opposto al nostro: con lo stesso ruolo è un nostro messaggio
        // rimandato indietro, oppure entrambi hanno inserito la chiave
        if sender == self.role && self.sent.contains(&tag8) {
            return Err(E2eError::Replay);
        }
        if self.seen.contains(&tag8) {
            return Err(E2eError::Replay);
        }
        let plain = Zeroizing::new(
            self.cipher()
                .decrypt(XNonce::from_slice(nonce), Payload { msg: &raw[25..], aad: &aad(sender) })
                .map_err(|_| E2eError::BadKey)?,
        );
        if sender == self.role {
            // a chi ha creato la chiave, o a chi ha già ricevuto messaggi veri, non si propone
            // mai di cambiare ruolo: è un suo messaggio rimandato indietro
            return Err(if self.can_swap_role() { E2eError::SameRole } else { E2eError::Replay });
        }
        if plain.len() < 4 {
            return Err(E2eError::Malformed);
        }
        let ts = u32::from_be_bytes(plain[..4].try_into().unwrap());
        let now = now_s.min(u64::from(u32::MAX)) as u32;
        let limit = now.saturating_add(FUTURE_SLACK_S);
        // un riferimento nel futuro viene da un orologio sbagliato (anche di versioni precedenti): si ignora
        let reference = if self.last_ts > limit { 0 } else { self.last_ts };
        if ts.saturating_add(MAX_AGE_S) < reference {
            return Err(E2eError::Replay);
        }
        let text = String::from_utf8(unpad(&plain[4..]).to_vec()).map_err(|_| E2eError::Malformed)?;
        // un'ora nel futuro non diventa il riferimento: un solo SMS con la data sbagliata non
        // deve far scartare tutti i successivi
        self.last_ts = if ts > limit { reference } else { reference.max(ts) };
        self.received = true;
        self.seen.push_back(tag8);
        while self.seen.len() > SEEN_MAX {
            self.seen.pop_front();
        }
        Ok((Zeroizing::new(text), ts))
    }

    /// Codice da dare all'altra persona.
    pub fn code(&self) -> Zeroizing<String> {
        code_for(&self.key)
    }

    /// Codice di verifica breve (uguale sui due telefoni se la chiave è la stessa).
    pub fn fingerprint(&self) -> String {
        let t = derive(&self.key, b"fingerprint");
        let n = u64::from_be_bytes(t[..8].try_into().unwrap());
        // 4 gruppi da 5 cifre, facili da leggere a voce
        let d = format!("{n:020}");
        format!("{} {} {} {}", &d[0..5], &d[5..10], &d[10..15], &d[15..20])
    }
}

fn aad(role: u8) -> Vec<u8> {
    [AAD, &[role]].concat()
}

/// Toglie gli zeri di riempimento (i messaggi delle versioni precedenti non ne hanno).
fn unpad(b: &[u8]) -> &[u8] {
    let end = b.iter().rposition(|&c| c != 0).map_or(0, |i| i + 1);
    &b[..end]
}

/// Derivazione standard (BLAKE2s con chiave) per controllo del codice e codice di verifica:
/// non espone la chiave e non riusa il cifrario.
fn derive(key: &[u8; 32], label: &[u8]) -> [u8; 32] {
    let mut m = <Blake2sMac256 as Mac>::new_from_slice(key).expect("chiave da 32 byte");
    Mac::update(&mut m, b"SMS Privato E2E v2 ");
    Mac::update(&mut m, label);
    m.finalize().into_bytes().into()
}

/// Controllo dei codici creati dalle versioni fino alla 0.3.1 (solo per leggerli).
/// MAC Poly1305 tramite l'AEAD con nonce fisso: lo si accetta ancora ma non si genera più.
fn legacy_mac(key: &[u8; 32], label: &[u8]) -> [u8; 16] {
    let c = XChaCha20Poly1305::new(key.into());
    let ct = c
        .encrypt(XNonce::from_slice(&[0u8; 24]), Payload { msg: &[], aad: &[b"SMS Privato ", label].concat() })
        .expect("cifratura di un messaggio vuoto");
    let mut t = [0u8; 16];
    t.copy_from_slice(&ct);
    t
}

/// Decifratura una tantum con un codice inserito a mano (senza salvarlo né ricordare i nonce).
pub fn decrypt_with_key(key: &[u8; 32], sms: &str) -> Result<Zeroizing<String>, E2eError> {
    let raw = parse(sms)?;
    let sender = raw[0];
    if sender > 1 {
        return Err(E2eError::Malformed);
    }
    let c = XChaCha20Poly1305::new(key.into());
    let plain = Zeroizing::new(
        c.decrypt(XNonce::from_slice(&raw[1..25]), Payload { msg: &raw[25..], aad: &aad(sender) })
            .map_err(|_| E2eError::BadKey)?,
    );
    if plain.len() < 4 {
        return Err(E2eError::Malformed);
    }
    String::from_utf8(unpad(&plain[4..]).to_vec()).map(Zeroizing::new).map_err(|_| E2eError::Malformed)
}

pub fn looks_encrypted(sms: &str) -> bool {
    sms.trim_start().starts_with(PREFIX)
}

fn parse(sms: &str) -> Result<Vec<u8>, E2eError> {
    let s = sms.trim();
    let body = s.strip_prefix(PREFIX).ok_or(E2eError::NotEncrypted)?;
    let raw = unbase64(body).ok_or(E2eError::Malformed)?;
    if raw.len() < 1 + 24 + 16 + 4 {
        return Err(E2eError::Malformed);
    }
    // un nonce tutto a zero non lo genera mai l'app: SMS costruito ad arte
    if raw[1..25].iter().all(|&b| b == 0) {
        return Err(E2eError::Malformed);
    }
    Ok(raw)
}

pub fn new_key() -> Option<[u8; 32]> {
    let mut k = [0u8; 32];
    getrandom::getrandom(&mut k).ok()?;
    Some(k)
}

fn code_for(key: &[u8; 32]) -> Zeroizing<String> {
    let mut b = Zeroizing::new(Vec::with_capacity(CODE_BYTES));
    b.extend_from_slice(key);
    b.extend_from_slice(&derive(key, b"code")[..3]);
    let s = base32(&b);
    let groups: Vec<&str> = (0..s.len()).step_by(4).map(|i| &s[i..(i + 4).min(s.len())]).collect();
    Zeroizing::new(groups.join("-"))
}

/// Legge un codice inserito a mano (spazi, trattini e minuscole ammessi; 0/O, 1/I e 8/B confusi
/// vengono corretti). `None` se il controllo non torna: errore di battitura.
pub fn parse_code(code: &str) -> Option<[u8; 32]> {
    let clean: String = code
        .chars()
        .filter(|c| c.is_ascii_alphanumeric())
        .map(|c| match c.to_ascii_uppercase() {
            '0' => 'O',
            '1' => 'I',
            '8' => 'B',
            c => c,
        })
        .collect();
    let b = Zeroizing::new(unbase32(&clean)?);
    if b.len() != CODE_BYTES {
        return None;
    }
    let mut key = [0u8; 32];
    key.copy_from_slice(&b[..32]);
    // controllo nuovo, oppure quello dei codici creati dalle versioni precedenti
    (derive(&key, b"code")[..3] == b[32..] || legacy_mac(&key, b"code")[..3] == b[32..]).then_some(key)
}

// ---------------------------------------------------------------- portachiavi

/// Tutte le chiavi, salvate cifrate con la chiave dell'archivio (vedi `Store::save_blob`).
#[derive(Default)]
pub struct KeyRing {
    pub entries: Vec<Entry>,
}

impl KeyRing {
    pub fn get(&self, thread: &str) -> Option<&Entry> {
        self.entries.iter().find(|e| e.thread == thread)
    }
    pub fn get_mut(&mut self, thread: &str) -> Option<&mut Entry> {
        self.entries.iter_mut().find(|e| e.thread == thread)
    }
    pub fn set(&mut self, e: Entry) {
        self.entries.retain(|x| x.thread != e.thread);
        self.entries.push(e);
    }
    /// Decifratura a mano con un codice. Se la chat ha già quella chiave passa dai suoi
    /// controlli (ripetizioni comprese); altrimenti si usa una chiave temporanea con il ruolo
    /// opposto al mittente, salvata nella chat solo con `remember`.
    pub fn decrypt_manual(&mut self, thread: &str, key: [u8; 32], sms: &str, remember: bool, now_s: u64) -> Result<Zeroizing<String>, E2eError> {
        if let Some(e) = self.get_mut(thread) {
            if *e.key == key {
                return e.decrypt_at(sms, now_s).map(|(t, _)| t);
            }
        }
        let sender = *parse(sms)?.first().ok_or(E2eError::Malformed)?;
        if sender > 1 {
            return Err(E2eError::Malformed);
        }
        let mut tmp = Entry::new(thread, key, 1 - sender, now_s);
        let (text, _) = tmp.decrypt_at(sms, now_s)?;
        if remember {
            self.set(tmp);
        }
        Ok(text)
    }

    /// Inverte il ruolo della chiave di una chat (quando entrambi l'hanno inserita). I nonce dei
    /// messaggi già inviati diventano "visti": rimandati indietro non passano per messaggi dell'altro.
    pub fn swap_role(&mut self, thread: &str) -> bool {
        let Some(e) = self.get_mut(thread) else { return false };
        if !e.can_swap_role() {
            return false;
        }
        e.role = 0;
        e.swapped = true;
        let sent = std::mem::take(&mut e.sent);
        e.seen.extend(sent);
        while e.seen.len() > SEEN_MAX * 2 {
            e.seen.pop_front();
        }
        true
    }

    /// Azzera il controllo dell'ora (dopo messaggi con la data sbagliata). I nonce visti restano.
    pub fn reset_time(&mut self, thread: &str) -> bool {
        let Some(e) = self.get_mut(thread) else { return false };
        e.last_ts = 0;
        true
    }

    pub fn can_swap_role(&self, thread: &str) -> bool {
        self.get(thread).is_some_and(Entry::can_swap_role)
    }

    /// Torna al ruolo di chi ha inserito la chiave. I nonce inviati nel frattempo restano "visti".
    pub fn undo_swap(&mut self, thread: &str) -> bool {
        let Some(e) = self.get_mut(thread) else { return false };
        if !e.can_undo_swap() {
            return false;
        }
        e.role = 1;
        e.swapped = false;
        let sent = std::mem::take(&mut e.sent);
        e.seen.extend(sent);
        while e.seen.len() > SEEN_MAX * 2 {
            e.seen.pop_front();
        }
        true
    }

    pub fn can_undo_swap(&self, thread: &str) -> bool {
        self.get(thread).is_some_and(Entry::can_undo_swap)
    }

    pub fn remove(&mut self, thread: &str) {
        self.entries.retain(|x| x.thread != thread);
    }

    /// Aggiunge le chiavi di un backup per le conversazioni che non ne hanno già una
    /// (quelle presenti non si toccano). Restituisce quante ne ha aggiunte.
    pub fn merge(&mut self, other: KeyRing) -> usize {
        let mut added = 0;
        for e in other.entries {
            if self.get(&e.thread).is_none() {
                self.entries.push(e);
                added += 1;
            }
        }
        added
    }

    pub fn encode(&self) -> Zeroizing<Vec<u8>> {
        let mut w = W(Vec::new());
        w.u8(5).u32(self.entries.len() as u32);
        for e in &self.entries {
            w.str(&e.thread);
            w.0.extend_from_slice(e.key.as_ref());
            w.u8(e.role).u64(e.created_s).u8(e.send_encrypted as u8).u32(e.seen.len() as u32);
            for s in &e.seen {
                w.0.extend_from_slice(s);
            }
            w.u32(e.last_ts).u32(e.sent.len() as u32);
            for s in &e.sent {
                w.0.extend_from_slice(s);
            }
            w.u8(e.received as u8).u8(e.swapped as u8);
        }
        Zeroizing::new(w.0)
    }

    pub fn decode(b: &[u8]) -> Option<KeyRing> {
        let mut r = R(b);
        let version = r.u8()?;
        if !(1..=5).contains(&version) {
            return None;
        }
        let n = r.u32()? as usize;
        let mut entries = Vec::with_capacity(n.min(4096));
        for _ in 0..n {
            let thread = r.str()?;
            let mut key = Zeroizing::new([0u8; 32]);
            key.copy_from_slice(r.bytes(32)?);
            let role = r.u8()?;
            let created_s = r.u64()?;
            let send_encrypted = r.u8()? != 0;
            let k = r.u32()? as usize;
            let mut seen = VecDeque::with_capacity(k.min(SEEN_MAX));
            for _ in 0..k {
                let mut s = [0u8; 8];
                s.copy_from_slice(r.bytes(8)?);
                seen.push_back(s);
            }
            let last_ts = if version >= 2 { r.u32()? } else { 0 };
            let mut sent = VecDeque::new();
            if version >= 3 {
                let k = r.u32()? as usize;
                for _ in 0..k {
                    let mut s = [0u8; 8];
                    s.copy_from_slice(r.bytes(8)?);
                    sent.push_back(s);
                }
            }
            // chiavi delle versioni precedenti: "ricevuto" se c'è almeno un messaggio visto
            let received = if version >= 4 { r.u8()? != 0 } else { !seen.is_empty() || last_ts > 0 };
            let swapped = version >= 5 && r.u8()? != 0;
            entries.push(Entry { thread, key, role, created_s, send_encrypted, seen, last_ts, sent, received, swapped });
        }
        Some(KeyRing { entries })
    }
}

// ---------------------------------------------------------------- codifiche

const B64: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

/// Base64 standard senza "=" (tutti caratteri dell'alfabeto GSM base).
fn base64(b: &[u8]) -> String {
    let mut s = String::with_capacity(b.len() * 4 / 3 + 3);
    for c in b.chunks(3) {
        let n = (u32::from(c[0]) << 16) | (u32::from(*c.get(1).unwrap_or(&0)) << 8) | u32::from(*c.get(2).unwrap_or(&0));
        for i in 0..=c.len() {
            s.push(B64[((n >> (18 - 6 * i)) & 63) as usize] as char);
        }
    }
    s
}

fn unbase64(s: &str) -> Option<Vec<u8>> {
    let mut out = Vec::with_capacity(s.len() * 3 / 4);
    let mut acc: u32 = 0;
    let mut bits = 0;
    for c in s.bytes().filter(|c| !c.is_ascii_whitespace() && *c != b'=') {
        let v = B64.iter().position(|&x| x == c)? as u32;
        acc = (acc << 6) | v;
        bits += 6;
        if bits >= 8 {
            bits -= 8;
            out.push((acc >> bits) as u8);
            acc &= (1 << bits) - 1;
        }
    }
    Some(out)
}

/// Base32 RFC 4648 (lettere maiuscole e cifre 2-7: niente 0/1/8 da confondere).
const B32: &[u8; 32] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";

fn base32(b: &[u8]) -> String {
    let mut s = String::new();
    let mut acc: u32 = 0;
    let mut bits = 0;
    for &c in b {
        acc = (acc << 8) | u32::from(c);
        bits += 8;
        while bits >= 5 {
            bits -= 5;
            s.push(B32[((acc >> bits) & 31) as usize] as char);
        }
        acc &= (1 << bits) - 1;
    }
    if bits > 0 {
        s.push(B32[((acc << (5 - bits)) & 31) as usize] as char);
    }
    s
}

fn unbase32(s: &str) -> Option<Vec<u8>> {
    let mut out = Vec::new();
    let mut acc: u32 = 0;
    let mut bits = 0;
    for c in s.bytes() {
        let v = B32.iter().position(|&x| x == c)? as u32;
        acc = (acc << 5) | v;
        bits += 5;
        if bits >= 8 {
            bits -= 8;
            out.push((acc >> bits) as u8);
            acc &= (1 << bits) - 1;
        }
    }
    Some(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn pair() -> (Entry, Entry) {
        let k = new_key().unwrap();
        let a = Entry::new("+391", k, 0, 1000);
        let code = a.code();
        let b = Entry::new("+392", parse_code(&code).unwrap(), 1, 1000);
        (a, b)
    }

    #[test]
    fn andata_e_ritorno() {
        let (mut a, mut b) = pair();
        let sms = a.encrypt("Ciao è così 🎉", 1_700_000_000).unwrap();
        assert!(looks_encrypted(&sms));
        assert!(!sms.contains("Ciao"));
        // solo caratteri GSM base: 160 per SMS
        assert!(sms.chars().all(|c| c.is_ascii_alphanumeric() || "+/:".contains(c)));
        let (t, ts) = b.decrypt(&sms).unwrap();
        assert_eq!(t.as_str(), "Ciao è così 🎉");
        assert_eq!(ts, 1_700_000_000);
        // risposta
        let r = b.encrypt("ricevuto", 1).unwrap();
        assert_eq!(a.decrypt(&r).unwrap().0.as_str(), "ricevuto");
        assert_eq!(a.fingerprint(), b.fingerprint());
    }

    #[test]
    fn ripetuto_rimandato_e_alterato() {
        let (mut a, mut b) = pair();
        let sms = a.encrypt("uno", 1).unwrap();
        b.decrypt(&sms).unwrap();
        assert_eq!(b.decrypt(&sms).unwrap_err(), E2eError::Replay);
        // il mio messaggio rimandato a me
        let mut a2 = a.clone();
        assert_eq!(a2.decrypt(&sms).unwrap_err(), E2eError::Replay);
        // un carattere cambiato
        let mut bad: Vec<char> = a.encrypt("due", 1).unwrap().chars().collect();
        let i = bad.len() - 3;
        bad[i] = if bad[i] == 'A' { 'B' } else { 'A' };
        assert!(matches!(b.decrypt(&bad.iter().collect::<String>()), Err(E2eError::BadKey | E2eError::Malformed)));
        // chiave diversa
        let mut other = Entry::new("x", new_key().unwrap(), 1, 0);
        assert_eq!(other.decrypt(&a.encrypt("tre", 1).unwrap()).unwrap_err(), E2eError::BadKey);
        assert_eq!(b.decrypt("ciao").unwrap_err(), E2eError::NotEncrypted);
        // decifratura a mano con il codice
        let sms = a.encrypt("a mano", 1).unwrap();
        assert_eq!(decrypt_with_key(&parse_code(&a.code()).unwrap(), &sms).unwrap().as_str(), "a mano");
        assert_eq!(b.decrypt("SPE1:AAAA").unwrap_err(), E2eError::Malformed);
    }

    #[test]
    fn replay_dopo_molti_messaggi_e_vecchi() {
        let (mut a, mut b) = pair();
        let old = a.encrypt("vecchio", 1_700_000_000).unwrap();
        b.decrypt(&old).unwrap();
        for i in 0..(SEEN_MAX as u64 + 5) {
            b.decrypt(&a.encrypt("x", 1_700_000_000 + 10 * 86400 + i).unwrap()).unwrap();
        }
        // il nonce del vecchio non è più ricordato, ma l'ora di scrittura lo tradisce
        assert_eq!(b.decrypt(&old).unwrap_err(), E2eError::Replay);
    }

    #[test]
    fn decifratura_manuale_controlla_le_ripetizioni() {
        let (mut a, b) = pair();
        let mut ring = KeyRing::default();
        ring.set(b);
        let sms = a.encrypt("Paga 500 euro", 1).unwrap();
        let key = parse_code(&a.code()).unwrap();
        assert!(ring.get_mut("+392").unwrap().decrypt(&sms).is_ok());
        // ripetuto: anche a mano viene rifiutato
        assert_eq!(ring.decrypt_manual("+392", key, &sms, true, 0).unwrap_err(), E2eError::Replay);
        // chat senza chiave: a mano funziona e, se richiesto, la chiave resta con il ruolo giusto
        let mut ring2 = KeyRing::default();
        assert_eq!(ring2.decrypt_manual("+391", key, &sms, true, 0).unwrap().as_str(), "Paga 500 euro");
        assert_eq!(ring2.get("+391").unwrap().role, 1);
        assert_eq!(ring2.decrypt_manual("+391", key, &sms, true, 0).unwrap_err(), E2eError::Replay);
    }

    #[test]
    fn codice_della_chiave() {
        let k = [7u8; 32];
        let c = code_for(&k);
        assert_eq!(c.replace('-', "").len(), 56);
        assert_eq!(parse_code(&c), Some(k));
        // minuscole, spazi e cifre confuse con lettere
        let typed = c.to_lowercase().replace('-', " ").replace('o', "0");
        assert_eq!(parse_code(&typed), Some(k));
        // errore di battitura: rifiutato
        let mut wrong: Vec<char> = c.chars().collect();
        wrong[0] = if wrong[0] == 'A' { 'C' } else { 'A' };
        assert_eq!(parse_code(&wrong.iter().collect::<String>()), None);
    }

    #[test]
    fn portachiavi_salvato() {
        let (mut a, mut b) = pair();
        b.decrypt(&a.encrypt("x", 1).unwrap()).unwrap();
        let mut ring = KeyRing::default();
        ring.set(a.clone());
        ring.set(b);
        let back = KeyRing::decode(&ring.encode()).unwrap();
        assert_eq!(back.entries.len(), 2);
        let mut b2 = back.get("+392").unwrap().clone();
        assert_eq!(b2.role, 1);
        // il nonce visto sopravvive al salvataggio
        assert!(b2.decrypt(&a.encrypt("y", 1).unwrap()).is_ok());
    }

    #[test]
    fn lunghezza_nascosta() {
        let (mut a, mut b) = pair();
        let si = a.encrypt("sì", 1).unwrap();
        let no = a.encrypt("no", 1).unwrap();
        assert_eq!(si.len(), no.len());
        assert_eq!(b.decrypt(&si).unwrap().0.as_str(), "sì");
        assert_eq!(b.decrypt(&no).unwrap().0.as_str(), "no");
        // 12 byte di testo + 4 di ora = 16: nessun riempimento in più
        assert_eq!(b.decrypt(&a.encrypt("dodici byte!", 1).unwrap()).unwrap().0.as_str(), "dodici byte!");
    }

    #[test]
    fn stessa_chiave_inserita_da_entrambi() {
        let k = new_key().unwrap();
        let mut ring_a = KeyRing::default();
        let mut ring_b = KeyRing::default();
        ring_a.set(Entry::new("b", k, 1, 0));
        ring_b.set(Entry::new("a", k, 1, 0));
        let m = ring_a.get_mut("b").unwrap().encrypt("ciao", 1).unwrap();
        assert_eq!(ring_b.get_mut("a").unwrap().decrypt(&m).unwrap_err(), E2eError::SameRole);
        // un mio messaggio rimandato a me resta "ripetuto", non "stesso ruolo"
        assert_eq!(ring_a.get_mut("b").unwrap().decrypt(&m).unwrap_err(), E2eError::Replay);
        // B cambia ruolo: ora si leggono a vicenda
        assert!(ring_b.swap_role("a"));
        assert_eq!(ring_b.get_mut("a").unwrap().decrypt(&m).unwrap().0.as_str(), "ciao");
        let r = ring_b.get_mut("a").unwrap().encrypt("risposta", 2).unwrap();
        assert_eq!(ring_a.get_mut("b").unwrap().decrypt(&r).unwrap().0.as_str(), "risposta");
        // dopo il cambio, un vecchio messaggio di B rimandato a B non passa per uno di A
        let mut ring_c = KeyRing::default();
        ring_c.set(Entry::new("x", k, 1, 0));
        let mine = ring_c.get_mut("x").unwrap().encrypt("mio", 1).unwrap();
        ring_c.swap_role("x");
        assert_eq!(ring_c.get_mut("x").unwrap().decrypt(&mine).unwrap_err(), E2eError::Replay);
        // il cambio si salva
        let back = KeyRing::decode(&ring_c.encode()).unwrap();
        assert_eq!(back.get("x").unwrap().role, 0);
    }

    #[test]
    fn messaggio_rimandato_non_propone_il_cambio_di_ruolo() {
        // chi ha creato la chiave (ruolo 0), con una chiave salvata senza l'elenco degli inviati
        let (mut a, mut b) = pair();
        let mine = a.encrypt("mio", 1).unwrap();
        let mut ring = KeyRing::default();
        ring.set(a.clone());
        let mut old = KeyRing::decode(&ring.encode()).unwrap();
        old.get_mut("+391").unwrap().sent.clear();
        assert_eq!(old.get_mut("+391").unwrap().decrypt(&mine).unwrap_err(), E2eError::Replay);
        assert!(!old.swap_role("+391"));
        // chi ha inserito la chiave e ha già ricevuto messaggi veri: niente cambio di ruolo
        b.decrypt(&a.encrypt("vero", 2).unwrap()).unwrap();
        let mut b_old = b.clone();
        let mine_b = b.encrypt("di b", 3).unwrap();
        b_old.sent.clear();
        assert_eq!(b_old.decrypt(&mine_b).unwrap_err(), E2eError::Replay);
        let mut ring_b = KeyRing::default();
        ring_b.set(b_old);
        assert!(!ring_b.swap_role("+392"));
        // "ricevuto" sopravvive al salvataggio, anche dalle versioni senza il campo
        let back = KeyRing::decode(&ring_b.encode()).unwrap();
        assert!(!back.can_swap_role("+392"));
    }

    #[test]
    fn chiavi_dal_backup_non_sovrascrivono() {
        let mut mine = KeyRing::default();
        mine.set(Entry::new("a", [1; 32], 0, 0));
        let mut backup = KeyRing::default();
        backup.set(Entry::new("a", [9; 32], 1, 0));
        backup.set(Entry::new("b", [2; 32], 1, 0));
        let restored = KeyRing::decode(&backup.encode()).unwrap();
        assert_eq!(mine.merge(restored), 1);
        assert_eq!(mine.get("a").unwrap().fingerprint(), Entry::new("a", [1; 32], 0, 0).fingerprint());
        assert!(mine.get("b").is_some());
    }

    #[test]
    fn cambio_di_ruolo_annullabile() {
        // Bob ha inserito la chiave, ha inviato ma non ricevuto; un suo vecchio SMS gli torna indietro
        let k = new_key().unwrap();
        let mut alice = Entry::new("b", k, 0, 0);
        let mut ring = KeyRing::default();
        ring.set(Entry::new("a", k, 1, 0));
        let mine = ring.get_mut("a").unwrap().encrypt("mio", 1).unwrap();
        ring.get_mut("a").unwrap().sent.clear(); // chiavi salvate da una versione vecchia
        assert_eq!(ring.get_mut("a").unwrap().decrypt(&mine).unwrap_err(), E2eError::SameRole);
        assert!(ring.swap_role("a"));
        assert!(ring.can_undo_swap("a"));
        // i messaggi veri di Alice ora non passano: Bob annulla
        let vero = alice.encrypt("ciao Bob", 2).unwrap();
        assert!(ring.get_mut("a").unwrap().decrypt(&vero).is_err());
        let back = KeyRing::decode(&ring.encode()).unwrap();
        assert!(back.can_undo_swap("a"));
        assert!(ring.undo_swap("a"));
        assert_eq!(ring.get_mut("a").unwrap().decrypt(&alice.encrypt("di nuovo", 3).unwrap()).unwrap().0.as_str(), "di nuovo");
        // ricevuto un messaggio vero: niente più cambi né annullamenti
        assert!(!ring.can_undo_swap("a"));
        assert!(!ring.swap_role("a"));
        assert!(!ring.undo_swap("a"));
    }

    #[test]
    fn orologio_del_mittente_nel_futuro() {
        let (mut a, mut b) = pair();
        let now: u64 = 1_800_000_000;
        // un SMS con la data del 2036
        b.decrypt_at(&a.encrypt("data sbagliata", 2_100_000_000).unwrap(), now).unwrap();
        // i successivi con l'ora giusta passano ancora
        assert_eq!(b.decrypt_at(&a.encrypt("ora giusta", now).unwrap(), now).unwrap().0.as_str(), "ora giusta");
        // un riferimento già "avvelenato" da una versione precedente si ignora
        b.last_ts = 2_100_000_000;
        assert!(b.decrypt_at(&a.encrypt("dopo", now + 10).unwrap(), now + 10).is_ok());
        assert_eq!(b.last_ts, (now + 10) as u32);
        // il controllo dell'età resta attivo
        let vecchio = a.encrypt("vecchio", now - 30 * 86400).unwrap();
        assert_eq!(b.decrypt_at(&vecchio, now + 20).unwrap_err(), E2eError::Replay);
        // comando "azzera il controllo dell'ora"
        let mut ring = KeyRing::default();
        ring.set(b);
        assert!(ring.reset_time("+392"));
        assert!(ring.get_mut("+392").unwrap().decrypt_at(&vecchio, now + 20).is_ok());
    }

    #[test]
    fn nonce_a_zero_rifiutato_e_codici_vecchi_accettati() {
        let mut raw = vec![0u8; 1 + 24 + 16 + 16];
        raw[0] = 0;
        let sms = format!("{PREFIX}{}", base64(&raw));
        let (_, mut b) = pair();
        assert_eq!(b.decrypt(&sms).unwrap_err(), E2eError::Malformed);
        // codice nel formato delle versioni precedenti (controllo con il vecchio MAC)
        let k = [9u8; 32];
        let mut old = k.to_vec();
        old.extend_from_slice(&legacy_mac(&k, b"code")[..3]);
        assert_eq!(parse_code(&base32(&old)), Some(k));
        // il codice nuovo è diverso ma porta alla stessa chiave
        assert_ne!(code_for(&k).replace('-', ""), base32(&old));
        assert_eq!(parse_code(&code_for(&k)), Some(k));
    }

    #[test]
    fn base64_e_base32() {
        for n in 0..40u8 {
            let v: Vec<u8> = (0..n).map(|i| i.wrapping_mul(37)).collect();
            assert_eq!(unbase64(&base64(&v)).unwrap(), v);
            assert_eq!(unbase32(&base32(&v)).unwrap(), v);
        }
    }
}
