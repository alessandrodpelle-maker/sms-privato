//! Archivio cifrato dei messaggi. Niente database di sistema: i messaggi vivono solo qui,
//! in un file privato dell'app che nessun'altra app può leggere, nemmeno con il permesso SMS.
//!
//! Formato: registro in sola aggiunta. Ogni modifica (nuovo messaggio, letto, eliminato...)
//! è un record cifrato a sé con XChaCha20-Poly1305 (nonce casuale di 24 byte). I dati
//! aggiuntivi autenticati legano ogni record al file (id casuale) e alla sua posizione,
//! quindi record spostati, copiati da un altro archivio o alterati vengono rifiutati.
//!
//! ```text
//! intestazione: "SMSPRIV1" | id file (16) | nonce (24) | verifica chiave (16 + 16 tag)
//! record:       lunghezza u32 LE | nonce (24) | testo cifrato + tag (16)
//! ```
//!
//! All'apertura il registro si rilegge tutto e i messaggi restano in memoria (per migliaia di
//! messaggi bastano pochi millisecondi); quando i record superati sono troppi, il file viene
//! riscritto compatto con una nuova identità, in modo atomico (file temporaneo + rename).

use chacha20poly1305::aead::{Aead, KeyInit, Payload};
use chacha20poly1305::{XChaCha20Poly1305, XNonce};
use std::collections::{BTreeMap, HashMap};
use std::fs::{self, File, OpenOptions};
use std::io::{self, Read, Seek, SeekFrom, Write};
use std::path::{Path, PathBuf};
use zeroize::Zeroizing;

const MAGIC: &[u8; 8] = b"SMSPRIV1";
const HEADER_LEN: u64 = 8 + 16 + 24 + 32;
const NONCE: usize = 24;
const TAG: usize = 16;
/// Limite di sicurezza per un record (un SMS lungo è al massimo qualche KB).
const MAX_RECORD: u32 = 1 << 20;

#[derive(Debug, thiserror::Error)]
pub enum StoreError {
    #[error("I/O: {0}")]
    Io(#[from] io::Error),
    #[error("chiave errata o file non valido")]
    BadKey,
    #[error("archivio danneggiato o alterato al record {0}")]
    Corrupt(u64),
    #[error("messaggio inesistente")]
    NotFound,
}

/// Cartella del messaggio, con gli stessi valori di `Telephony.Sms.MESSAGE_TYPE_*`.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum Folder {
    Inbox = 1,
    Sent = 2,
    Draft = 3,
    Outbox = 4,
    Failed = 5,
    Queued = 6,
    /// Ricevuto ma fermato dal filtro spam (non solo nell'elenco "Spam", nessuna notifica).
    Spam = 7,
}

impl Folder {
    pub fn from_u8(v: u8) -> Folder {
        match v {
            2 => Folder::Sent,
            3 => Folder::Draft,
            4 => Folder::Outbox,
            5 => Folder::Failed,
            6 => Folder::Queued,
            7 => Folder::Spam,
            _ => Folder::Inbox,
        }
    }
}

/// Stato di consegna, come `Telephony.Sms.STATUS_*`.
pub const STATUS_NONE: i32 = -1;
pub const STATUS_COMPLETE: i32 = 0;
pub const STATUS_PENDING: i32 = 32;
pub const STATUS_FAILED: i32 = 64;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Message {
    pub id: u64,
    /// Chiave della conversazione (vedi `phone::thread_key`).
    pub thread: String,
    /// Indirizzo così come arriva/parte (numero o mittente alfanumerico).
    pub address: String,
    pub body: String,
    pub date_ms: i64,
    pub folder: Folder,
    pub read: bool,
    /// Abbonamento SIM (doppia SIM); -1 = predefinito.
    pub sub_id: i32,
    pub status: i32,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ThreadSummary {
    pub thread: String,
    pub address: String,
    pub snippet: String,
    pub date_ms: i64,
    pub folder: Folder,
    pub unread: u32,
    pub count: u32,
}

enum Op {
    Put(Message),
    SetRead { id: u64, read: bool },
    ReadThread(String),
    SetStatus { id: u64, folder: Folder, status: i32 },
    Delete(u64),
    DeleteThread(String),
}

pub struct Store {
    path: PathBuf,
    file: File,
    cipher: XChaCha20Poly1305,
    key: Zeroizing<[u8; 32]>,
    file_id: [u8; 16],
    seq: u64,
    msgs: BTreeMap<u64, Message>,
    next_id: u64,
    /// Record che non descrivono più nulla di vivo (sovrascritti o eliminati).
    dead: u64,
}

impl Store {
    /// Apre (o crea) l'archivio. Un record finale incompleto, lasciato da uno spegnimento
    /// durante la scrittura, viene scartato; qualsiasi altra anomalia è un errore e il file
    /// non viene toccato.
    pub fn open(path: impl AsRef<Path>, key: &[u8]) -> Result<Store, StoreError> {
        let path = path.as_ref().to_path_buf();
        let mut k = Zeroizing::new([0u8; 32]);
        if key.len() != 32 {
            return Err(StoreError::BadKey);
        }
        k.copy_from_slice(key);
        let cipher = XChaCha20Poly1305::new(k.as_ref().into());
        let exists = path.exists() && fs::metadata(&path)?.len() > 0;
        if !exists {
            let file_id = random16()?;
            write_new(&path, &cipher, &file_id, std::iter::empty())?;
        }
        let mut file = OpenOptions::new().read(true).write(true).open(&path)?;
        let mut header = [0u8; HEADER_LEN as usize];
        file.read_exact(&mut header).map_err(|_| StoreError::BadKey)?;
        if &header[..8] != MAGIC {
            return Err(StoreError::BadKey);
        }
        let mut file_id = [0u8; 16];
        file_id.copy_from_slice(&header[8..24]);
        let check = cipher
            .decrypt(
                XNonce::from_slice(&header[24..48]),
                Payload { msg: &header[48..], aad: &check_aad(&file_id) },
            )
            .map_err(|_| StoreError::BadKey)?;
        if check != [0u8; 16] {
            return Err(StoreError::BadKey);
        }

        let mut s = Store {
            path,
            file,
            cipher,
            key: k,
            file_id,
            seq: 0,
            msgs: BTreeMap::new(),
            next_id: 1,
            dead: 0,
        };
        let mut data = Vec::new();
        s.file.read_to_end(&mut data)?;
        let mut pos = 0usize;
        loop {
            let rest = &data[pos..];
            if rest.is_empty() {
                break;
            }
            if rest.len() < 4 {
                s.truncate_at(pos)?;
                break;
            }
            let len = u32::from_le_bytes(rest[..4].try_into().unwrap());
            if len > MAX_RECORD || (len as usize) < NONCE + TAG {
                return Err(StoreError::Corrupt(s.seq));
            }
            if rest.len() < 4 + len as usize {
                s.truncate_at(pos)?;
                break;
            }
            let rec = &rest[4..4 + len as usize];
            let plain = Zeroizing::new(
                s.cipher
                    .decrypt(
                        XNonce::from_slice(&rec[..NONCE]),
                        Payload { msg: &rec[NONCE..], aad: &record_aad(&s.file_id, s.seq) },
                    )
                    .map_err(|_| StoreError::Corrupt(s.seq))?,
            );
            let op = decode_op(&plain).ok_or(StoreError::Corrupt(s.seq))?;
            s.apply(op);
            s.seq += 1;
            pos += 4 + len as usize;
        }
        s.file.seek(SeekFrom::End(0))?;
        Ok(s)
    }

    fn truncate_at(&mut self, pos: usize) -> io::Result<()> {
        self.file.set_len(HEADER_LEN + pos as u64)?;
        self.file.sync_data()
    }

    fn apply(&mut self, op: Op) {
        match op {
            Op::Put(m) => {
                self.next_id = self.next_id.max(m.id + 1);
                if self.msgs.insert(m.id, m).is_some() {
                    self.dead += 1;
                }
            }
            Op::SetRead { id, read } => {
                self.dead += 1;
                if let Some(m) = self.msgs.get_mut(&id) {
                    m.read = read;
                }
            }
            Op::ReadThread(t) => {
                self.dead += 1;
                for m in self.msgs.values_mut().filter(|m| m.thread == t) {
                    m.read = true;
                }
            }
            Op::SetStatus { id, folder, status } => {
                self.dead += 1;
                if let Some(m) = self.msgs.get_mut(&id) {
                    m.folder = folder;
                    m.status = status;
                }
            }
            Op::Delete(id) => {
                self.dead += 1;
                if self.msgs.remove(&id).is_some() {
                    self.dead += 1;
                }
            }
            Op::DeleteThread(t) => {
                self.dead += 1;
                let before = self.msgs.len();
                self.msgs.retain(|_, m| m.thread != t);
                self.dead += (before - self.msgs.len()) as u64;
            }
        }
    }

    fn append(&mut self, op: Op) -> Result<(), StoreError> {
        let plain = Zeroizing::new(encode_op(&op));
        let rec = seal(&self.cipher, &plain, &record_aad(&self.file_id, self.seq))?;
        let mut buf = Vec::with_capacity(4 + rec.len());
        buf.extend_from_slice(&(rec.len() as u32).to_le_bytes());
        buf.extend_from_slice(&rec);
        self.file.write_all(&buf)?;
        // Un SMS ricevuto non deve andare perso per uno spegnimento improvviso.
        self.file.sync_data()?;
        self.seq += 1;
        self.apply(op);
        if self.dead > 256 && self.dead > self.msgs.len() as u64 {
            self.compact()?;
        }
        Ok(())
    }

    /// Aggiunge un messaggio (l'id passato viene ignorato) e restituisce il nuovo id.
    pub fn insert(&mut self, mut m: Message) -> Result<u64, StoreError> {
        m.id = self.next_id;
        let id = m.id;
        self.append(Op::Put(m))?;
        Ok(id)
    }

    /// Sostituisce un messaggio esistente (es. bozza modificata).
    pub fn replace(&mut self, m: Message) -> Result<(), StoreError> {
        if !self.msgs.contains_key(&m.id) {
            return Err(StoreError::NotFound);
        }
        self.append(Op::Put(m))
    }

    pub fn set_read(&mut self, id: u64, read: bool) -> Result<(), StoreError> {
        match self.msgs.get(&id) {
            None => Err(StoreError::NotFound),
            Some(m) if m.read == read => Ok(()),
            Some(_) => self.append(Op::SetRead { id, read }),
        }
    }

    pub fn mark_thread_read(&mut self, thread: &str) -> Result<(), StoreError> {
        if !self.msgs.values().any(|m| m.thread == thread && !m.read) {
            return Ok(());
        }
        self.append(Op::ReadThread(thread.to_string()))
    }

    pub fn set_status(&mut self, id: u64, folder: Folder, status: i32) -> Result<(), StoreError> {
        if !self.msgs.contains_key(&id) {
            return Err(StoreError::NotFound);
        }
        self.append(Op::SetStatus { id, folder, status })
    }

    pub fn delete(&mut self, id: u64) -> Result<(), StoreError> {
        if !self.msgs.contains_key(&id) {
            return Ok(());
        }
        self.append(Op::Delete(id))
    }

    /// Sposta i messaggi di una conversazione fuori dallo spam (o dentro, solo quelli ricevuti).
    pub fn set_thread_spam(&mut self, thread: &str, spam: bool) -> Result<(), StoreError> {
        let (from, to) = if spam { (Folder::Inbox, Folder::Spam) } else { (Folder::Spam, Folder::Inbox) };
        let ids: Vec<u64> = self.msgs.values().filter(|m| m.thread == thread && m.folder == from).map(|m| m.id).collect();
        for id in ids {
            let status = self.msgs[&id].status;
            self.append(Op::SetStatus { id, folder: to, status })?;
        }
        Ok(())
    }

    pub fn delete_thread(&mut self, thread: &str) -> Result<(), StoreError> {
        if !self.msgs.values().any(|m| m.thread == thread) {
            return Ok(());
        }
        self.append(Op::DeleteThread(thread.to_string()))
    }

    /// Elimina i messaggi più vecchi di `before_ms` (eliminazione automatica). Restituisce quanti.
    pub fn delete_older_than(&mut self, before_ms: i64) -> Result<usize, StoreError> {
        let old: Vec<u64> = self.msgs.values().filter(|m| m.date_ms < before_ms).map(|m| m.id).collect();
        for &id in &old {
            let plain = Zeroizing::new(encode_op(&Op::Delete(id)));
            let rec = seal(&self.cipher, &plain, &record_aad(&self.file_id, self.seq))?;
            self.file.write_all(&(rec.len() as u32).to_le_bytes())?;
            self.file.write_all(&rec)?;
            self.seq += 1;
            self.apply(Op::Delete(id));
        }
        if !old.is_empty() {
            self.file.sync_data()?;
            self.compact()?;
        }
        Ok(old.len())
    }

    pub fn get(&self, id: u64) -> Option<&Message> {
        self.msgs.get(&id)
    }

    pub fn len(&self) -> usize {
        self.msgs.len()
    }

    pub fn is_empty(&self) -> bool {
        self.msgs.is_empty()
    }

    /// Messaggi di una conversazione, dal più vecchio al più recente.
    pub fn messages(&self, thread: &str) -> Vec<&Message> {
        let mut v: Vec<&Message> = self.msgs.values().filter(|m| m.thread == thread).collect();
        v.sort_by_key(|m| (m.date_ms, m.id));
        v
    }

    /// Elenco delle conversazioni, la più recente per prima. Con `spam` solo i messaggi
    /// fermati dal filtro, altrimenti tutti gli altri.
    pub fn threads(&self, spam: bool) -> Vec<ThreadSummary> {
        let mut map: HashMap<&str, ThreadSummary> = HashMap::new();
        for m in self.msgs.values().filter(|m| (m.folder == Folder::Spam) == spam) {
            let e = map.entry(m.thread.as_str()).or_insert_with(|| ThreadSummary {
                thread: m.thread.clone(),
                address: m.address.clone(),
                snippet: String::new(),
                date_ms: i64::MIN,
                folder: m.folder,
                unread: 0,
                count: 0,
            });
            e.count += 1;
            if !m.read && m.folder == Folder::Inbox {
                e.unread += 1;
            }
            if m.date_ms >= e.date_ms {
                e.date_ms = m.date_ms;
                e.snippet = snippet(&m.body);
                e.folder = m.folder;
                e.address = m.address.clone();
            }
        }
        let mut v: Vec<ThreadSummary> = map.into_values().collect();
        v.sort_by(|a, b| b.date_ms.cmp(&a.date_ms).then_with(|| a.thread.cmp(&b.thread)));
        v
    }

    /// Ricerca nel testo, senza distinguere maiuscole e accenti. Risultati dal più recente.
    pub fn search(&self, query: &str, limit: usize) -> Vec<&Message> {
        let q = fold(query.trim());
        if q.is_empty() {
            return Vec::new();
        }
        let mut v: Vec<&Message> = self
            .msgs
            .values()
            .filter(|m| fold(&m.body).contains(&q) || fold(&m.address).contains(&q))
            .collect();
        v.sort_by(|a, b| b.date_ms.cmp(&a.date_ms).then(b.id.cmp(&a.id)));
        v.truncate(limit);
        v
    }

    pub fn all(&self) -> impl Iterator<Item = &Message> {
        self.msgs.values()
    }

    /// Riscrive il file con soli messaggi vivi e una nuova identità (i vecchi record non
    /// sono più validi nemmeno se recuperati dal disco).
    pub fn compact(&mut self) -> Result<(), StoreError> {
        let file_id = random16()?;
        let tmp = self.path.with_extension("tmp");
        let ops = self.msgs.values().cloned().map(Op::Put);
        write_new(&tmp, &self.cipher, &file_id, ops)?;
        fs::rename(&tmp, &self.path)?;
        if let Some(dir) = self.path.parent() {
            if let Ok(d) = File::open(dir) {
                let _ = d.sync_all();
            }
        }
        self.file = OpenOptions::new().read(true).write(true).open(&self.path)?;
        self.file.seek(SeekFrom::End(0))?;
        self.file_id = file_id;
        self.seq = self.msgs.len() as u64;
        self.dead = 0;
        Ok(())
    }

    /// Cambia la chiave dell'archivio (riscrive tutto).
    pub fn rekey(&mut self, new_key: &[u8]) -> Result<(), StoreError> {
        if new_key.len() != 32 {
            return Err(StoreError::BadKey);
        }
        self.key.copy_from_slice(new_key);
        self.cipher = XChaCha20Poly1305::new(self.key.as_ref().into());
        self.compact()
    }
}

fn write_new(
    path: &Path,
    cipher: &XChaCha20Poly1305,
    file_id: &[u8; 16],
    ops: impl Iterator<Item = Op>,
) -> Result<(), StoreError> {
    let mut out = io::BufWriter::new(
        OpenOptions::new().write(true).create(true).truncate(true).open(path)?,
    );
    out.write_all(MAGIC)?;
    out.write_all(file_id)?;
    out.write_all(&seal(cipher, &[0u8; 16], &check_aad(file_id))?)?;
    for (seq, op) in ops.enumerate() {
        let plain = Zeroizing::new(encode_op(&op));
        let rec = seal(cipher, &plain, &record_aad(file_id, seq as u64))?;
        out.write_all(&(rec.len() as u32).to_le_bytes())?;
        out.write_all(&rec)?;
    }
    let f = out.into_inner().map_err(|e| e.into_error())?;
    f.sync_all()?;
    Ok(())
}

fn seal(cipher: &XChaCha20Poly1305, plain: &[u8], aad: &[u8]) -> Result<Vec<u8>, StoreError> {
    let mut nonce = [0u8; NONCE];
    getrandom::getrandom(&mut nonce).map_err(|e| io::Error::other(e.to_string()))?;
    let ct = cipher
        .encrypt(XNonce::from_slice(&nonce), Payload { msg: plain, aad })
        .map_err(|_| StoreError::BadKey)?;
    let mut v = Vec::with_capacity(NONCE + ct.len());
    v.extend_from_slice(&nonce);
    v.extend_from_slice(&ct);
    Ok(v)
}

fn random16() -> Result<[u8; 16], StoreError> {
    let mut id = [0u8; 16];
    getrandom::getrandom(&mut id).map_err(|e| io::Error::other(e.to_string()))?;
    Ok(id)
}

fn check_aad(file_id: &[u8; 16]) -> Vec<u8> {
    [b"check".as_slice(), file_id].concat()
}

fn record_aad(file_id: &[u8; 16], seq: u64) -> Vec<u8> {
    [file_id.as_slice(), &seq.to_le_bytes()].concat()
}

/// Prima riga del messaggio, al massimo 120 caratteri.
fn snippet(body: &str) -> String {
    let line = body.lines().map(str::trim).find(|l| !l.is_empty()).unwrap_or("");
    line.chars().take(120).collect()
}

/// Minuscolo e senza accenti, per la ricerca.
pub fn fold(s: &str) -> String {
    s.chars()
        .flat_map(char::to_lowercase)
        .map(|c| match c {
            'à' | 'á' | 'â' | 'ã' | 'ä' | 'å' => 'a',
            'è' | 'é' | 'ê' | 'ë' => 'e',
            'ì' | 'í' | 'î' | 'ï' => 'i',
            'ò' | 'ó' | 'ô' | 'õ' | 'ö' => 'o',
            'ù' | 'ú' | 'û' | 'ü' => 'u',
            'ç' => 'c',
            'ñ' => 'n',
            c => c,
        })
        .collect()
}

// --- codifica binaria dei record (niente serde: zero dipendenze in più) ---

pub(crate) struct W(pub Vec<u8>);

impl W {
    pub fn u8(&mut self, v: u8) -> &mut Self {
        self.0.push(v);
        self
    }
    pub fn i32(&mut self, v: i32) -> &mut Self {
        self.0.extend_from_slice(&v.to_le_bytes());
        self
    }
    pub fn u32(&mut self, v: u32) -> &mut Self {
        self.0.extend_from_slice(&v.to_le_bytes());
        self
    }
    pub fn u64(&mut self, v: u64) -> &mut Self {
        self.0.extend_from_slice(&v.to_le_bytes());
        self
    }
    pub fn i64(&mut self, v: i64) -> &mut Self {
        self.0.extend_from_slice(&v.to_le_bytes());
        self
    }
    pub fn str(&mut self, s: &str) -> &mut Self {
        self.u32(s.len() as u32);
        self.0.extend_from_slice(s.as_bytes());
        self
    }
    pub fn msg(&mut self, m: &Message) -> &mut Self {
        self.u64(m.id)
            .str(&m.thread)
            .str(&m.address)
            .str(&m.body)
            .i64(m.date_ms)
            .u8(m.folder as u8)
            .u8(m.read as u8)
            .i32(m.sub_id)
            .i32(m.status)
    }
}

pub(crate) struct R<'a>(pub &'a [u8]);

impl R<'_> {
    fn take(&mut self, n: usize) -> Option<&[u8]> {
        if self.0.len() < n {
            return None;
        }
        let (a, b) = self.0.split_at(n);
        self.0 = b;
        Some(a)
    }
    pub fn u8(&mut self) -> Option<u8> {
        self.take(1).map(|b| b[0])
    }
    pub fn i32(&mut self) -> Option<i32> {
        self.take(4).map(|b| i32::from_le_bytes(b.try_into().unwrap()))
    }
    pub fn u32(&mut self) -> Option<u32> {
        self.take(4).map(|b| u32::from_le_bytes(b.try_into().unwrap()))
    }
    pub fn u64(&mut self) -> Option<u64> {
        self.take(8).map(|b| u64::from_le_bytes(b.try_into().unwrap()))
    }
    pub fn i64(&mut self) -> Option<i64> {
        self.take(8).map(|b| i64::from_le_bytes(b.try_into().unwrap()))
    }
    pub fn str(&mut self) -> Option<String> {
        let n = self.u32()? as usize;
        String::from_utf8(self.take(n)?.to_vec()).ok()
    }
    pub fn msg(&mut self) -> Option<Message> {
        Some(Message {
            id: self.u64()?,
            thread: self.str()?,
            address: self.str()?,
            body: self.str()?,
            date_ms: self.i64()?,
            folder: Folder::from_u8(self.u8()?),
            read: self.u8()? != 0,
            sub_id: self.i32()?,
            status: self.i32()?,
        })
    }
}

fn encode_op(op: &Op) -> Vec<u8> {
    let mut w = W(Vec::with_capacity(128));
    match op {
        Op::Put(m) => w.u8(1).msg(m),
        Op::SetRead { id, read } => w.u8(2).u64(*id).u8(*read as u8),
        Op::ReadThread(t) => w.u8(3).str(t),
        Op::SetStatus { id, folder, status } => w.u8(4).u64(*id).u8(*folder as u8).i32(*status),
        Op::Delete(id) => w.u8(5).u64(*id),
        Op::DeleteThread(t) => w.u8(6).str(t),
    };
    w.0
}

fn decode_op(b: &[u8]) -> Option<Op> {
    let mut r = R(b);
    let op = match r.u8()? {
        1 => Op::Put(r.msg()?),
        2 => Op::SetRead { id: r.u64()?, read: r.u8()? != 0 },
        3 => Op::ReadThread(r.str()?),
        4 => Op::SetStatus { id: r.u64()?, folder: Folder::from_u8(r.u8()?), status: r.i32()? },
        5 => Op::Delete(r.u64()?),
        6 => Op::DeleteThread(r.str()?),
        _ => return None,
    };
    r.0.is_empty().then_some(op)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn tmp(name: &str) -> PathBuf {
        let d = std::env::temp_dir().join(format!("sms_store_{}_{name}", std::process::id()));
        let _ = fs::remove_file(&d);
        d
    }

    fn msg(thread: &str, body: &str, date: i64, folder: Folder) -> Message {
        Message {
            id: 0,
            thread: thread.into(),
            address: thread.into(),
            body: body.into(),
            date_ms: date,
            folder,
            read: folder != Folder::Inbox,
            sub_id: -1,
            status: STATUS_NONE,
        }
    }

    const K: [u8; 32] = [7; 32];

    #[test]
    fn salva_e_rilegge() {
        let p = tmp("rilegge");
        {
            let mut s = Store::open(&p, &K).unwrap();
            let a = s.insert(msg("+391", "ciao", 10, Folder::Inbox)).unwrap();
            s.insert(msg("+391", "ciao a te", 20, Folder::Sent)).unwrap();
            s.insert(msg("+392", "altro", 15, Folder::Inbox)).unwrap();
            s.set_read(a, true).unwrap();
        }
        let s = Store::open(&p, &K).unwrap();
        assert_eq!(s.len(), 3);
        let t = s.threads(false);
        assert_eq!(t[0].thread, "+391");
        assert_eq!(t[0].snippet, "ciao a te");
        assert_eq!(t[0].unread, 0);
        assert_eq!(t[1].unread, 1);
        assert_eq!(s.messages("+391").len(), 2);
        // nessun testo in chiaro nel file
        let raw = fs::read(&p).unwrap();
        assert!(!raw.windows(4).any(|w| w == b"ciao"));
        fs::remove_file(p).unwrap();
    }

    #[test]
    fn chiave_sbagliata() {
        let p = tmp("chiave");
        Store::open(&p, &K).unwrap().insert(msg("a", "x", 1, Folder::Inbox)).unwrap();
        assert!(matches!(Store::open(&p, &[8; 32]), Err(StoreError::BadKey)));
        fs::remove_file(p).unwrap();
    }

    #[test]
    fn record_troncato_scartato() {
        let p = tmp("troncato");
        {
            let mut s = Store::open(&p, &K).unwrap();
            s.insert(msg("a", "uno", 1, Folder::Inbox)).unwrap();
            s.insert(msg("a", "due", 2, Folder::Inbox)).unwrap();
        }
        let len = fs::metadata(&p).unwrap().len();
        OpenOptions::new().write(true).open(&p).unwrap().set_len(len - 5).unwrap();
        let mut s = Store::open(&p, &K).unwrap();
        assert_eq!(s.len(), 1);
        // si continua a scrivere dopo il punto di taglio
        s.insert(msg("a", "tre", 3, Folder::Inbox)).unwrap();
        drop(s);
        assert_eq!(Store::open(&p, &K).unwrap().len(), 2);
        fs::remove_file(p).unwrap();
    }

    #[test]
    fn alterazione_rilevata() {
        let p = tmp("alterato");
        {
            let mut s = Store::open(&p, &K).unwrap();
            s.insert(msg("a", "uno", 1, Folder::Inbox)).unwrap();
            s.insert(msg("a", "due", 2, Folder::Inbox)).unwrap();
        }
        let mut raw = fs::read(&p).unwrap();
        let i = HEADER_LEN as usize + 40;
        raw[i] ^= 1;
        fs::write(&p, &raw).unwrap();
        assert!(matches!(Store::open(&p, &K), Err(StoreError::Corrupt(0))));
        fs::remove_file(p).unwrap();
    }

    #[test]
    fn record_scambiati_rifiutati() {
        let p = tmp("scambio");
        {
            let mut s = Store::open(&p, &K).unwrap();
            s.insert(msg("a", "uno", 1, Folder::Inbox)).unwrap();
            s.insert(msg("a", "due", 2, Folder::Inbox)).unwrap();
        }
        let raw = fs::read(&p).unwrap();
        let h = HEADER_LEN as usize;
        let l1 = 4 + u32::from_le_bytes(raw[h..h + 4].try_into().unwrap()) as usize;
        let mut swapped = raw[..h].to_vec();
        swapped.extend_from_slice(&raw[h + l1..]);
        swapped.extend_from_slice(&raw[h..h + l1]);
        fs::write(&p, &swapped).unwrap();
        assert!(matches!(Store::open(&p, &K), Err(StoreError::Corrupt(_))));
        fs::remove_file(p).unwrap();
    }

    #[test]
    fn elimina_e_compatta() {
        let p = tmp("compatta");
        let mut s = Store::open(&p, &K).unwrap();
        for i in 0..600 {
            let id = s.insert(msg("a", &format!("m{i}"), i, Folder::Inbox)).unwrap();
            if i % 2 == 0 {
                s.delete(id).unwrap();
            }
        }
        assert_eq!(s.len(), 300);
        s.compact().unwrap();
        let id = s.insert(msg("b", "dopo", 1000, Folder::Sent)).unwrap();
        drop(s);
        let mut s = Store::open(&p, &K).unwrap();
        assert_eq!(s.len(), 301);
        assert_eq!(s.get(id).unwrap().body, "dopo");
        s.delete_thread("a").unwrap();
        assert_eq!(s.threads(false).len(), 1);
        assert_eq!(s.delete_older_than(2000).unwrap(), 1);
        drop(s);
        assert!(Store::open(&p, &K).unwrap().is_empty());
        fs::remove_file(p).unwrap();
    }

    #[test]
    fn stato_e_lettura_conversazione() {
        let p = tmp("stato");
        let mut s = Store::open(&p, &K).unwrap();
        s.insert(msg("a", "1", 1, Folder::Inbox)).unwrap();
        s.insert(msg("a", "2", 2, Folder::Inbox)).unwrap();
        let out = s.insert(msg("a", "3", 3, Folder::Outbox)).unwrap();
        s.mark_thread_read("a").unwrap();
        s.set_status(out, Folder::Sent, STATUS_COMPLETE).unwrap();
        drop(s);
        let s = Store::open(&p, &K).unwrap();
        assert_eq!(s.threads(false)[0].unread, 0);
        assert_eq!(s.get(out).unwrap().folder, Folder::Sent);
        assert_eq!(s.get(out).unwrap().status, STATUS_COMPLETE);
        fs::remove_file(p).unwrap();
    }

    #[test]
    fn spam_separato() {
        let p = tmp("spam");
        let mut s = Store::open(&p, &K).unwrap();
        s.insert(msg("a", "ciao", 1, Folder::Inbox)).unwrap();
        s.insert(msg("b", "vinci!", 2, Folder::Spam)).unwrap();
        assert_eq!(s.threads(false).len(), 1);
        assert_eq!(s.threads(true)[0].thread, "b");
        s.set_thread_spam("b", false).unwrap();
        assert_eq!(s.threads(false).len(), 2);
        assert!(s.threads(true).is_empty());
        fs::remove_file(p).unwrap();
    }

    #[test]
    fn ricerca_senza_accenti() {
        let p = tmp("ricerca");
        let mut s = Store::open(&p, &K).unwrap();
        s.insert(msg("a", "Ci vediamo PERCHÉ è tardi", 1, Folder::Inbox)).unwrap();
        s.insert(msg("b", "niente", 2, Folder::Inbox)).unwrap();
        assert_eq!(s.search("perche", 10).len(), 1);
        assert_eq!(s.search("  ", 10).len(), 0);
        fs::remove_file(p).unwrap();
    }

    #[test]
    fn rekey() {
        let p = tmp("rekey");
        let mut s = Store::open(&p, &K).unwrap();
        s.insert(msg("a", "x", 1, Folder::Inbox)).unwrap();
        s.rekey(&[9; 32]).unwrap();
        drop(s);
        assert!(Store::open(&p, &K).is_err());
        assert_eq!(Store::open(&p, &[9; 32]).unwrap().len(), 1);
        fs::remove_file(p).unwrap();
    }
}
