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
use std::collections::{BTreeMap, BTreeSet, HashMap};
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
    /// Allegati MMS (vuoto per gli SMS). Il contenuto sta in file cifrati a parte.
    pub attachments: Vec<Attachment>,
    /// FLAG_E2E, FLAG_E2E_FAILED...
    pub flags: u8,
    /// Per gli SMS cifrati: il testo esattamente come viaggia in rete (quello che vede l'operatore).
    pub raw: String,
}

/// Messaggio arrivato o partito con cifratura end-to-end (vedi `e2e`).
pub const FLAG_E2E: u8 = 1;
/// SMS cifrato che non si è potuto decifrare (chiave mancante o diversa): il corpo è il testo cifrato.
pub const FLAG_E2E_FAILED: u8 = 2;
/// Messaggio speciale (stella): si ritrova nella pagina apposita e la conservazione automatica non lo elimina.
pub const FLAG_STAR: u8 = 32;

/// Allegato di un MMS. `file` è il nome del file cifrato nella cartella degli allegati.
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct Attachment {
    pub mime: String,
    pub name: String,
    pub file: String,
    pub size: u64,
}

/// MMS ricevuto ma non ancora scaricato: l'allegato segnaposto porta l'indirizzo di
/// scaricamento in `name` e l'id della transazione in `file`.
pub const MIME_MMS_PENDING: &str = "application/x-mms-pending";

const ATT_MAGIC: &[u8; 8] = b"SMSATT01";
/// Un allegato MMS non supera qualche MB (i gestori accettano 300 KB - 1 MB, alcuni 5 MB).
const MAX_ATTACHMENT: usize = 16 << 20;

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
    /// Nel cestino dal momento `at` (ms); 0 = ripristinato.
    SetTrash { id: u64, at: i64 },
}

pub struct Store {
    path: PathBuf,
    att_dir: PathBuf,
    file: File,
    cipher: XChaCha20Poly1305,
    file_id: [u8; 16],
    seq: u64,
    msgs: BTreeMap<u64, Message>,
    /// Indice conversazione → id dei suoi messaggi: aprire una chat non scorre tutto l'archivio.
    by_thread: HashMap<String, BTreeSet<u64>>,
    /// Messaggi nel cestino → quando ci sono finiti. Non compaiono in chat, elenco e ricerca.
    trashed: HashMap<u64, i64>,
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
            att_dir: attachment_dir(&path),
            path,
            file,
            cipher,
            file_id,
            seq: 0,
            msgs: BTreeMap::new(),
            by_thread: HashMap::new(),
            trashed: HashMap::new(),
            next_id: 1,
            dead: 0,
        };
        let mut data = Vec::new();
        s.file.read_to_end(&mut data)?;
        let mut pos = 0usize;
        let mut recovered = false;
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
            let valid_len = len <= MAX_RECORD && (len as usize) >= NONCE + TAG;
            if valid_len && rest.len() < 4 + len as usize {
                // ultimo record interrotto da uno spegnimento: si scarta
                s.truncate_at(pos)?;
                break;
            }
            match s.read_record(rest, s.seq) {
                Some((op, used)) => {
                    s.apply(op);
                    s.seq += 1;
                    pos += used;
                }
                None => {
                    // Record rovinato (es. scrittura a metà di una versione precedente con la
                    // memoria piena): si cerca il record valido successivo invece di rifiutare
                    // tutto l'archivio. I byte saltati vanno in un file a parte.
                    // stesso numero di sequenza (scrittura fallita) o il successivo (record alterato)
                    let next = s.seq + 1;
                    let skip = (0..rest.len()).find_map(|o| {
                        if o > 0 && s.read_record(&rest[o..], s.seq).is_some() {
                            Some((o, s.seq))
                        } else if s.read_record(&rest[o..], next).is_some() {
                            Some((o, next))
                        } else {
                            None
                        }
                    });
                    let skip = skip.map(|(o, seq)| {
                        s.seq = seq;
                        o
                    });
                    let end = skip.map(|o| pos + o).unwrap_or(data.len());
                    s.save_damaged(&data[pos..end]);
                    recovered = true;
                    match skip {
                        Some(o) => pos += o,
                        None => {
                            s.truncate_at(pos)?;
                            break;
                        }
                    }
                }
            }
        }
        s.file.seek(SeekFrom::End(0))?;
        if recovered {
            // riscrive un archivio pulito con i soli record buoni. Se non ci riesce (memoria
            // piena) l'archivio si apre comunque: i record buoni sono già in memoria, quelli nuovi
            // si aggiungono in coda e la pulizia si riprova al prossimo avvio
            let _ = s.compact();
        }
        Ok(s)
    }

    /// Decifra il record all'inizio di `b` con il numero di sequenza atteso.
    fn read_record(&self, b: &[u8], seq: u64) -> Option<(Op, usize)> {
        if b.len() < 4 {
            return None;
        }
        let len = u32::from_le_bytes(b[..4].try_into().unwrap()) as usize;
        if len > MAX_RECORD as usize || len < NONCE + TAG || b.len() < 4 + len {
            return None;
        }
        let rec = &b[4..4 + len];
        let plain = Zeroizing::new(
            self.cipher
                .decrypt(
                    XNonce::from_slice(&rec[..NONCE]),
                    Payload { msg: &rec[NONCE..], aad: &record_aad(&self.file_id, seq) },
                )
                .ok()?,
        );
        decode_op(&plain).map(|op| (op, 4 + len))
    }

    /// Conserva i byte illeggibili accanto all'archivio (restano cifrati: non si perde nulla
    /// che si potrebbe ancora recuperare).
    fn save_damaged(&self, bytes: &[u8]) {
        // stesso punto e stessa lunghezza = stessa copia (se la pulizia non è riuscita, al
        // prossimo avvio non se ne crea un'altra)
        let path = self.path.with_file_name(format!("danneggiato-{}-{}.bin", self.seq, bytes.len()));
        if !path.exists() {
            let _ = fs::write(path, bytes);
        }
    }

    fn truncate_at(&mut self, pos: usize) -> io::Result<()> {
        self.file.set_len(HEADER_LEN + pos as u64)?;
        self.file.sync_data()
    }

    fn apply(&mut self, op: Op) {
        match op {
            Op::Put(m) => {
                self.next_id = self.next_id.max(m.id + 1);
                let (id, thread) = (m.id, m.thread.clone());
                if let Some(old) = self.msgs.insert(id, m) {
                    self.dead += 1;
                    if old.thread != thread {
                        self.unindex(&old.thread, id);
                    }
                }
                self.by_thread.entry(thread).or_default().insert(id);
            }
            Op::SetRead { id, read } => {
                self.dead += 1;
                if let Some(m) = self.msgs.get_mut(&id) {
                    m.read = read;
                }
            }
            Op::ReadThread(t) => {
                self.dead += 1;
                if let Some(ids) = self.by_thread.get(&t) {
                    for id in ids {
                        if let Some(m) = self.msgs.get_mut(id) {
                            m.read = true;
                        }
                    }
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
                self.trashed.remove(&id);
                if let Some(old) = self.msgs.remove(&id) {
                    self.dead += 1;
                    self.unindex(&old.thread, id);
                }
            }
            Op::DeleteThread(t) => {
                self.dead += 1;
                for id in self.by_thread.remove(&t).unwrap_or_default() {
                    self.trashed.remove(&id);
                    if self.msgs.remove(&id).is_some() {
                        self.dead += 1;
                    }
                }
            }
            Op::SetTrash { id, at } => {
                self.dead += 1;
                if at != 0 && self.msgs.contains_key(&id) {
                    self.trashed.insert(id, at);
                } else {
                    self.trashed.remove(&id);
                }
            }
        }
    }

    fn unindex(&mut self, thread: &str, id: u64) {
        if let Some(ids) = self.by_thread.get_mut(thread) {
            ids.remove(&id);
            if ids.is_empty() {
                self.by_thread.remove(thread);
            }
        }
    }

    /// I messaggi di una conversazione, in ordine di id (senza quelli nel cestino).
    fn in_thread<'a>(&'a self, thread: &str) -> impl Iterator<Item = &'a Message> + 'a {
        self.by_thread
            .get(thread)
            .into_iter()
            .flatten()
            .filter(|id| !self.trashed.contains_key(id))
            .filter_map(|id| self.msgs.get(id))
    }

    fn is_trashed(&self, m: &Message) -> bool {
        self.trashed.contains_key(&m.id)
    }

    fn append(&mut self, op: Op) -> Result<(), StoreError> {
        self.append_many(vec![op])
    }

    /// Scrive più record con una sola sincronizzazione del disco. Se la scrittura fallisce
    /// (es. memoria piena) il file torna esattamente com'era: nessun record a metà che
    /// rovinerebbe quelli successivi.
    fn append_many(&mut self, ops: Vec<Op>) -> Result<(), StoreError> {
        if ops.is_empty() {
            return Ok(());
        }
        let mut buf = Zeroizing::new(Vec::with_capacity(ops.len() * 256));
        for (i, op) in ops.iter().enumerate() {
            let plain = Zeroizing::new(encode_op(op));
            let rec = seal(&self.cipher, &plain, &record_aad(&self.file_id, self.seq + i as u64))?;
            buf.extend_from_slice(&(rec.len() as u32).to_le_bytes());
            buf.extend_from_slice(&rec);
        }
        let start = self.file.seek(SeekFrom::End(0))?;
        // Un SMS ricevuto non deve andare perso per uno spegnimento improvviso.
        let written = self.file.write_all(&buf).and_then(|_| self.file.sync_data());
        if let Err(e) = written {
            let _ = self.file.set_len(start);
            let _ = self.file.seek(SeekFrom::Start(start));
            let _ = self.file.sync_data();
            return Err(e.into());
        }
        self.seq += ops.len() as u64;
        for op in ops {
            self.apply(op);
        }
        if self.dead > 256 && self.dead > self.msgs.len() as u64 {
            // pulizia facoltativa: i dati sono già salvati, un errore qui non va riportato
            let _ = self.compact();
        }
        Ok(())
    }

    /// Inserimento in blocco (importazione): una sola sincronizzazione del disco per blocco.
    pub fn insert_many(&mut self, list: Vec<Message>) -> Result<Vec<u64>, StoreError> {
        let mut ids = Vec::with_capacity(list.len());
        let mut ops = Vec::with_capacity(list.len());
        for (i, mut m) in list.into_iter().enumerate() {
            m.id = self.next_id + i as u64;
            ids.push(m.id);
            ops.push(Op::Put(m));
        }
        self.append_many(ops)?;
        Ok(ids)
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
        if !self.in_thread(thread).any(|m| !m.read) {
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
        let files: Vec<String> = self
            .msgs
            .get(&id)
            .map(|m| m.attachments.iter().map(|a| a.file.clone()).collect())
            .unwrap_or_default();
        self.remove_files(&files);
        if !self.msgs.contains_key(&id) {
            return Ok(());
        }
        self.append(Op::Delete(id))
    }

    /// Sposta i messaggi di una conversazione fuori dallo spam (o dentro, solo quelli ricevuti).
    pub fn set_thread_spam(&mut self, thread: &str, spam: bool) -> Result<(), StoreError> {
        let (from, to) = if spam { (Folder::Inbox, Folder::Spam) } else { (Folder::Spam, Folder::Inbox) };
        let ids: Vec<u64> = self.in_thread(thread).filter(|m| m.folder == from).map(|m| m.id).collect();
        for id in ids {
            let status = self.msgs[&id].status;
            self.append(Op::SetStatus { id, folder: to, status })?;
        }
        Ok(())
    }

    pub fn delete_thread(&mut self, thread: &str) -> Result<(), StoreError> {
        let files: Vec<String> = self
            .by_thread
            .get(thread)
            .into_iter()
            .flatten()
            .filter_map(|id| self.msgs.get(id))
            .flat_map(|m| m.attachments.iter().map(|a| a.file.clone()))
            .collect();
        self.remove_files(&files);
        if !self.by_thread.contains_key(thread) {
            return Ok(());
        }
        self.append(Op::DeleteThread(thread.to_string()))
    }

    /// Elimina i messaggi più vecchi di `before_ms` (eliminazione automatica). Restituisce quanti.
    pub fn delete_older_than(&mut self, before_ms: i64) -> Result<usize, StoreError> {
        // i messaggi speciali (stella) restano finché l'utente non li elimina
        let old: Vec<u64> =
            self.msgs.values().filter(|m| m.date_ms < before_ms && m.flags & FLAG_STAR == 0).map(|m| m.id).collect();
        let files: Vec<String> = old
            .iter()
            .filter_map(|id| self.msgs.get(id))
            .flat_map(|m| m.attachments.iter().map(|a| a.file.clone()))
            .collect();
        self.remove_files(&files);
        if !old.is_empty() {
            self.append_many(old.iter().map(|&id| Op::Delete(id)).collect())?;
            let _ = self.compact();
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
        let mut v: Vec<&Message> = self.in_thread(thread).collect();
        v.sort_by_key(|m| (m.date_ms, m.id));
        v
    }

    /// Elenco delle conversazioni, la più recente per prima. Con `spam` solo i messaggi
    /// fermati dal filtro, altrimenti tutti gli altri.
    pub fn threads(&self, spam: bool) -> Vec<ThreadSummary> {
        // prima si trovano l'ultimo messaggio e i contatori, poi si costruisce una riga per
        // conversazione (anteprima e indirizzo una volta sola, non a ogni messaggio)
        struct Acc<'a> {
            last: &'a Message,
            unread: u32,
            count: u32,
        }
        let mut map: HashMap<&str, Acc> = HashMap::with_capacity(self.by_thread.len());
        for m in self.msgs.values().filter(|m| (m.folder == Folder::Spam) == spam && !self.is_trashed(m)) {
            let e = map.entry(m.thread.as_str()).or_insert(Acc { last: m, unread: 0, count: 0 });
            e.count += 1;
            if !m.read && m.folder == Folder::Inbox {
                e.unread += 1;
            }
            if m.date_ms >= e.last.date_ms {
                e.last = m;
            }
        }
        let mut v: Vec<ThreadSummary> = map
            .into_values()
            .map(|a| ThreadSummary {
                thread: a.last.thread.clone(),
                address: a.last.address.clone(),
                snippet: snippet(&a.last.body),
                date_ms: a.last.date_ms,
                folder: a.last.folder,
                unread: a.unread,
                count: a.count,
            })
            .collect();
        v.sort_by(|a, b| b.date_ms.cmp(&a.date_ms).then_with(|| a.thread.cmp(&b.thread)));
        v
    }

    /// Ricerca nel testo, senza distinguere maiuscole e accenti. Risultati dal più recente.
    pub fn search(&self, query: &str, limit: usize) -> Vec<&Message> {
        if query.trim().is_empty() {
            return Vec::new();
        }
        self.search_in(query, None, i64::MIN, i64::MAX, limit)
    }

    /// Ricerca con filtri: solo una conversazione (`thread`) e solo i messaggi con data in
    /// `[from_ms, to_ms]`. Con il testo vuoto restituisce tutti i messaggi che passano i filtri.
    pub fn search_in(&self, query: &str, thread: Option<&str>, from_ms: i64, to_ms: i64, limit: usize) -> Vec<&Message> {
        let q = fold(query.trim());
        // un solo buffer riusato: nessuna allocazione per messaggio
        let mut buf = String::new();
        let mut hit = |m: &Message| {
            if m.date_ms < from_ms || m.date_ms > to_ms {
                return false;
            }
            if q.is_empty() {
                return true;
            }
            let mut found = |text: &str| {
                buf.clear();
                fold_into(text, &mut buf);
                buf.contains(q.as_str())
            };
            found(&m.body) || found(&m.address)
        };
        let mut v: Vec<&Message> = match thread {
            Some(t) => self.in_thread(t).filter(|m| hit(m)).collect(),
            None => self.msgs.values().filter(|m| !self.is_trashed(m) && hit(m)).collect(),
        };
        v.sort_by(|a, b| b.date_ms.cmp(&a.date_ms).then(b.id.cmp(&a.id)));
        v.truncate(limit);
        v
    }

    /// Mette o toglie la stella a un messaggio. false se non esiste.
    pub fn set_starred(&mut self, id: u64, on: bool) -> Result<bool, StoreError> {
        let Some(m) = self.msgs.get(&id) else { return Ok(false) };
        if (m.flags & FLAG_STAR != 0) == on {
            return Ok(true);
        }
        let mut m = m.clone();
        m.flags = if on { m.flags | FLAG_STAR } else { m.flags & !FLAG_STAR };
        self.append(Op::Put(m))?;
        Ok(true)
    }

    /// Messaggi speciali fuori dal cestino, dal più recente.
    pub fn starred(&self) -> Vec<&Message> {
        let mut v: Vec<&Message> = self.all().filter(|m| m.flags & FLAG_STAR != 0).collect();
        v.sort_by(|a, b| b.date_ms.cmp(&a.date_ms).then(b.id.cmp(&a.id)));
        v
    }

    /// Tutti i messaggi fuori dal cestino (backup, coda dei pianificati).
    pub fn all(&self) -> impl Iterator<Item = &Message> {
        self.msgs.values().filter(|m| !self.is_trashed(m))
    }

    // ---------- cestino ----------

    /// Sposta nel cestino dei messaggi (restano cifrati nell'archivio, con i loro allegati).
    pub fn trash(&mut self, ids: &[u64], at: i64) -> Result<usize, StoreError> {
        let ops: Vec<Op> = ids
            .iter()
            .filter(|id| self.msgs.contains_key(id) && !self.trashed.contains_key(id))
            .map(|&id| Op::SetTrash { id, at: at.max(1) })
            .collect();
        let n = ops.len();
        self.append_many(ops)?;
        Ok(n)
    }

    /// Sposta nel cestino tutta una conversazione.
    pub fn trash_thread(&mut self, thread: &str, at: i64) -> Result<usize, StoreError> {
        let ids: Vec<u64> = self.in_thread(thread).map(|m| m.id).collect();
        self.trash(&ids, at)
    }

    /// Riporta dei messaggi dal cestino nelle loro chat.
    pub fn restore(&mut self, ids: &[u64]) -> Result<usize, StoreError> {
        let ops: Vec<Op> =
            ids.iter().filter(|id| self.trashed.contains_key(id)).map(|&id| Op::SetTrash { id, at: 0 }).collect();
        let n = ops.len();
        self.append_many(ops)?;
        Ok(n)
    }

    /// Annulla lo spostamento nel cestino di una conversazione fatto all'istante `at`.
    pub fn restore_thread(&mut self, thread: &str, at: i64) -> Result<usize, StoreError> {
        let ids: Vec<u64> = self
            .by_thread
            .get(thread)
            .into_iter()
            .flatten()
            .filter(|id| self.trashed.get(id) == Some(&at.max(1)))
            .copied()
            .collect();
        self.restore(&ids)
    }

    /// Anche i messaggi nel cestino (per non reimportare quello che l'utente ha eliminato).
    pub fn all_with_trash(&self) -> impl Iterator<Item = &Message> {
        self.msgs.values()
    }

    /// Il contenuto del cestino, dall'ultimo eliminato; con la data in cui ci è finito ogni messaggio.
    pub fn trashed(&self) -> Vec<(&Message, i64)> {
        let mut v: Vec<(&Message, i64)> =
            self.trashed.iter().filter_map(|(id, at)| self.msgs.get(id).map(|m| (m, *at))).collect();
        v.sort_by(|a, b| b.1.cmp(&a.1).then(b.0.id.cmp(&a.0.id)));
        v
    }

    /// Elimina per sempre i messaggi finiti nel cestino prima di `before_ms` (i64::MAX = tutti).
    pub fn empty_trash(&mut self, before_ms: i64) -> Result<usize, StoreError> {
        let old: Vec<u64> = self.trashed.iter().filter(|(_, at)| **at < before_ms).map(|(id, _)| *id).collect();
        let files: Vec<String> = old
            .iter()
            .filter_map(|id| self.msgs.get(id))
            .flat_map(|m| m.attachments.iter().map(|a| a.file.clone()))
            .collect();
        self.remove_files(&files);
        if !old.is_empty() {
            self.append_many(old.iter().map(|&id| Op::Delete(id)).collect())?;
        }
        Ok(old.len())
    }

    // ---------- allegati ----------

    /// Cifra e salva il contenuto di un allegato; restituisce il nome del file da mettere
    /// in `Attachment::file`.
    pub fn save_attachment(&self, data: &[u8]) -> Result<String, StoreError> {
        if data.len() > MAX_ATTACHMENT {
            return Err(StoreError::Io(io::Error::other("allegato troppo grande")));
        }
        fs::create_dir_all(&self.att_dir)?;
        let name: String = random16()?.iter().map(|b| format!("{b:02x}")).collect();
        let mut out = Vec::with_capacity(8 + NONCE + data.len() + TAG);
        out.extend_from_slice(ATT_MAGIC);
        out.extend_from_slice(&seal(&self.cipher, data, &att_aad(&name))?);
        let path = self.att_dir.join(&name);
        let tmp = path.with_extension("tmp");
        {
            let mut f = OpenOptions::new().write(true).create_new(true).open(&tmp)?;
            f.write_all(&out)?;
            f.sync_all()?;
        }
        fs::rename(&tmp, &path)?;
        Ok(name)
    }

    /// Decifra un allegato (in memoria: nessun file in chiaro sul disco).
    pub fn load_attachment(&self, file: &str) -> Result<Zeroizing<Vec<u8>>, StoreError> {
        if !valid_att_name(file) {
            return Err(StoreError::NotFound);
        }
        let raw = fs::read(self.att_dir.join(file)).map_err(|_| StoreError::NotFound)?;
        open_att(&self.cipher, file, &raw)
    }

    /// Elimina i file di allegati che nessun messaggio usa più (es. dopo uno scaricamento
    /// interrotto o una pulizia automatica). Restituisce quanti.
    pub fn clean_attachments(&self) -> usize {
        let used: std::collections::HashSet<&str> =
            self.msgs.values().flat_map(|m| m.attachments.iter().map(|a| a.file.as_str())).collect();
        let Ok(dir) = fs::read_dir(&self.att_dir) else {
            return 0;
        };
        let mut n = 0;
        for e in dir.flatten() {
            let name = e.file_name().to_string_lossy().into_owned();
            if !used.contains(name.as_str()) && fs::remove_file(e.path()).is_ok() {
                n += 1;
            }
        }
        n
    }

    /// Piccolo file cifrato con la chiave dell'archivio (es. il portachiavi end-to-end),
    /// riscritto in modo atomico. `name` è un nome fisso scelto da noi.
    pub fn save_blob(&self, name: &str, data: &[u8]) -> Result<(), StoreError> {
        let path = self.blob_path(name);
        let mut out = Vec::with_capacity(8 + NONCE + data.len() + TAG);
        out.extend_from_slice(ATT_MAGIC);
        out.extend_from_slice(&seal(&self.cipher, data, &att_aad(name))?);
        let tmp = path.with_extension("tmp");
        {
            let mut f = OpenOptions::new().write(true).create(true).truncate(true).open(&tmp)?;
            f.write_all(&out)?;
            f.sync_all()?;
        }
        fs::rename(&tmp, &path)?;
        Ok(())
    }

    /// `Ok(None)` se il file non esiste ancora.
    pub fn load_blob(&self, name: &str) -> Result<Option<Zeroizing<Vec<u8>>>, StoreError> {
        match fs::read(self.blob_path(name)) {
            Ok(raw) => open_att(&self.cipher, name, &raw).map(Some),
            Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(None),
            Err(e) => Err(e.into()),
        }
    }

    fn blob_path(&self, name: &str) -> PathBuf {
        self.path.with_file_name(format!("{}.bin", name.replace(['/', '\\', '.'], "_")))
    }

    fn remove_files(&self, files: &[String]) {
        for f in files.iter().filter(|f| valid_att_name(f)) {
            let _ = fs::remove_file(self.att_dir.join(f));
        }
    }

    /// Riscrive il file con soli messaggi vivi e una nuova identità (i vecchi record non
    /// sono più validi nemmeno se recuperati dal disco).
    pub fn compact(&mut self) -> Result<(), StoreError> {
        let file_id = random16()?;
        let tmp = self.path.with_extension("tmp");
        let trash: Vec<Op> = self.trashed.iter().map(|(&id, &at)| Op::SetTrash { id, at }).collect();
        let ops = self.msgs.values().cloned().map(Op::Put).chain(trash);
        if let Err(e) = write_new(&tmp, &self.cipher, &file_id, ops) {
            let _ = fs::remove_file(&tmp);
            return Err(e);
        }
        // il file nuovo si apre PRIMA di rinominarlo: dopo la rinomina non può più succedere di
        // restare a scrivere nel file vecchio, ormai sostituito
        let mut file = match OpenOptions::new().read(true).write(true).open(&tmp) {
            Ok(f) => f,
            Err(e) => {
                let _ = fs::remove_file(&tmp);
                return Err(e.into());
            }
        };
        file.seek(SeekFrom::End(0))?;
        fs::rename(&tmp, &self.path)?;
        if let Some(dir) = self.path.parent() {
            if let Ok(d) = File::open(dir) {
                let _ = d.sync_all();
            }
        }
        self.file = file;
        self.file_id = file_id;
        self.seq = self.msgs.len() as u64;
        self.dead = 0;
        Ok(())
    }
    // Niente cambio della chiave dell'archivio: non serve all'app e, fatto su più file
    // (archivio, allegati, chiavi E2E), non si può rendere atomico senza un registro di ripristino.
}

fn write_new(
    path: &Path,
    cipher: &XChaCha20Poly1305,
    file_id: &[u8; 16],
    ops: impl Iterator<Item = Op>,
) -> Result<(), StoreError> {
    let mut out = io::BufWriter::new(OpenOptions::new().write(true).create(true).truncate(true).open(path)?);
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

/// Cartella degli allegati cifrati, accanto all'archivio.
fn attachment_dir(store: &Path) -> PathBuf {
    store.parent().unwrap_or(Path::new(".")).join("allegati")
}

fn att_aad(name: &str) -> Vec<u8> {
    [b"att:".as_slice(), name.as_bytes()].concat()
}

/// Solo nomi generati da noi (32 cifre esadecimali): niente percorsi.
fn valid_att_name(name: &str) -> bool {
    name.len() == 32 && name.bytes().all(|c| c.is_ascii_hexdigit())
}

fn open_att(cipher: &XChaCha20Poly1305, name: &str, raw: &[u8]) -> Result<Zeroizing<Vec<u8>>, StoreError> {
    if raw.len() < 8 + NONCE + TAG || &raw[..8] != ATT_MAGIC {
        return Err(StoreError::Corrupt(0));
    }
    let body = &raw[8..];
    cipher
        .decrypt(XNonce::from_slice(&body[..NONCE]), Payload { msg: &body[NONCE..], aad: &att_aad(name) })
        .map(Zeroizing::new)
        .map_err(|_| StoreError::Corrupt(0))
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
    let mut out = String::with_capacity(s.len());
    fold_into(s, &mut out);
    out
}

fn fold_into(s: &str, out: &mut String) {
    for c in s.chars() {
        // ASCII (quasi tutto il testo): solo minuscole, senza tabelle Unicode
        if c.is_ascii() {
            out.push(c.to_ascii_lowercase());
            continue;
        }
        for l in c.to_lowercase() {
            out.push(match l {
                'à' | 'á' | 'â' | 'ã' | 'ä' | 'å' => 'a',
                'è' | 'é' | 'ê' | 'ë' => 'e',
                'ì' | 'í' | 'î' | 'ï' => 'i',
                'ò' | 'ó' | 'ô' | 'õ' | 'ö' => 'o',
                'ù' | 'ú' | 'û' | 'ü' => 'u',
                'ç' => 'c',
                'ñ' => 'n',
                l => l,
            });
        }
    }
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
    pub fn atts(&mut self, list: &[Attachment]) -> &mut Self {
        self.u32(list.len() as u32);
        for a in list {
            self.str(&a.mime).str(&a.name).str(&a.file).u64(a.size);
        }
        self
    }
}

pub(crate) struct R<'a>(pub &'a [u8]);

impl<'a> R<'a> {
    fn take(&mut self, n: usize) -> Option<&'a [u8]> {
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
    #[cfg_attr(not(target_os = "android"), allow(dead_code))]
    pub fn bytes(&mut self, n: usize) -> Option<&'a [u8]> {
        self.take(n)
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
            attachments: Vec::new(),
            flags: 0,
            raw: String::new(),
        })
    }
    pub fn atts(&mut self) -> Option<Vec<Attachment>> {
        let n = self.u32()? as usize;
        if n > 256 {
            return None;
        }
        let mut v = Vec::with_capacity(n);
        for _ in 0..n {
            v.push(Attachment { mime: self.str()?, name: self.str()?, file: self.str()?, size: self.u64()? });
        }
        Some(v)
    }
    /// Messaggio seguito dai suoi allegati.
    pub fn msg_atts(&mut self) -> Option<Message> {
        let mut m = self.msg()?;
        m.attachments = self.atts()?;
        Some(m)
    }
}

fn encode_op(op: &Op) -> Vec<u8> {
    let mut w = W(Vec::with_capacity(128));
    match op {
        // op 1 resta per gli SMS (archivi vecchi compatibili), op 7 = messaggio con allegati
        Op::Put(m) if m.attachments.is_empty() && m.flags == 0 => w.u8(1).msg(m),
        Op::Put(m) if m.flags == 0 && m.raw.is_empty() => w.u8(7).msg(m).atts(&m.attachments),
        // op 8: anche i flag (cifratura end-to-end); op 9: anche il testo cifrato originale
        Op::Put(m) if m.raw.is_empty() => w.u8(8).msg(m).atts(&m.attachments).u8(m.flags),
        Op::Put(m) => w.u8(9).msg(m).atts(&m.attachments).u8(m.flags).str(&m.raw),
        Op::SetRead { id, read } => w.u8(2).u64(*id).u8(*read as u8),
        Op::ReadThread(t) => w.u8(3).str(t),
        Op::SetStatus { id, folder, status } => w.u8(4).u64(*id).u8(*folder as u8).i32(*status),
        Op::Delete(id) => w.u8(5).u64(*id),
        Op::DeleteThread(t) => w.u8(6).str(t),
        Op::SetTrash { id, at } => w.u8(10).u64(*id).i64(*at),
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
        7 => Op::Put(r.msg_atts()?),
        8 => Op::Put({
            let mut m = r.msg_atts()?;
            m.flags = r.u8()?;
            m
        }),
        9 => Op::Put({
            let mut m = r.msg_atts()?;
            m.flags = r.u8()?;
            m.raw = r.str()?;
            m
        }),
        10 => Op::SetTrash { id: r.u64()?, at: r.i64()? },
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
            attachments: Vec::new(),
            flags: 0,
            raw: String::new(),
        }
    }

    #[test]
    fn indice_delle_conversazioni() {
        let p = tmp("indice");
        let key = [3u8; 32];
        let mut s = Store::open(&p, &key).unwrap();
        let a = s.insert(msg("a", "uno", 1, Folder::Inbox)).unwrap();
        let b = s.insert(msg("a", "due", 2, Folder::Inbox)).unwrap();
        s.insert(msg("b", "tre", 3, Folder::Sent)).unwrap();
        // un messaggio che cambia conversazione lascia la vecchia
        let mut m = s.get(b).unwrap().clone();
        m.thread = "b".into();
        s.replace(m).unwrap();
        assert_eq!(s.messages("a").len(), 1);
        assert_eq!(s.messages("b").len(), 2);
        s.delete(a).unwrap();
        assert!(s.messages("a").is_empty());
        assert_eq!(s.threads(false).len(), 1);
        s.mark_thread_read("b").unwrap();
        assert!(s.messages("b").iter().all(|m| m.read));
        drop(s);
        // l'indice si ricostruisce uguale alla riapertura
        let mut s = Store::open(&p, &key).unwrap();
        assert_eq!(s.messages("b").iter().map(|m| m.body.as_str()).collect::<Vec<_>>(), ["due", "tre"]);
        s.delete_thread("b").unwrap();
        assert!(s.messages("b").is_empty() && s.threads(false).is_empty());
        s.compact().unwrap();
        assert!(Store::open(&p, &key).unwrap().is_empty());
    }

    #[test]
    fn cestino_nasconde_ripristina_e_sopravvive_alla_compattazione() {
        let p = tmp("cestino");
        {
            let mut s = Store::open(&p, &K).unwrap();
            let a = s.insert(msg("a", "uno", 1, Folder::Inbox)).unwrap();
            let b = s.insert(msg("a", "due", 2, Folder::Inbox)).unwrap();
            let c = s.insert(msg("b", "tre", 3, Folder::Queued)).unwrap();
            assert_eq!(s.trash(&[a], 100).unwrap(), 1);
            assert_eq!(s.messages("a").len(), 1);
            assert!(s.search("uno", 10).is_empty());
            assert_eq!(s.trash_thread("b", 200).unwrap(), 1);
            // un pianificato nel cestino non parte: non è più tra i messaggi vivi
            assert!(!s.all().any(|m| m.id == c));
            assert!(s.threads(false).iter().all(|t| t.thread == "a"));
            assert_eq!(s.trashed().iter().map(|(m, _)| m.id).collect::<Vec<_>>(), vec![c, a]);
            assert_eq!(s.restore_thread("b", 200).unwrap(), 1);
            assert!(s.all().any(|m| m.id == c));
            s.trash(&[b], 300).unwrap();
            s.compact().unwrap();
        }
        let mut s = Store::open(&p, &K).unwrap();
        assert_eq!(s.trashed().len(), 2);
        assert_eq!(s.messages("a").len(), 0);
        // svuotamento: prima i più vecchi di 200, poi tutto
        assert_eq!(s.empty_trash(200).unwrap(), 1);
        assert_eq!(s.trashed().len(), 1);
        assert_eq!(s.empty_trash(i64::MAX).unwrap(), 1);
        assert!(s.trashed().is_empty());
        assert_eq!(s.len(), 1);
        drop(s);
        let s = Store::open(&p, &K).unwrap();
        assert_eq!(s.len(), 1);
        assert!(s.trashed().is_empty());
        let _ = fs::remove_file(&p);
    }

    #[test]
    fn ricerca_con_filtri() {
        let p = tmp("filtri");
        let mut s = Store::open(&p, &[5u8; 32]).unwrap();
        s.insert(msg("a", "pizza stasera", 1_000, Folder::Inbox)).unwrap();
        s.insert(msg("a", "pizza domani", 5_000, Folder::Sent)).unwrap();
        s.insert(msg("b", "pizza?", 3_000, Folder::Inbox)).unwrap();
        assert_eq!(s.search_in("pizza", Some("a"), i64::MIN, i64::MAX, 10).len(), 2);
        assert_eq!(s.search_in("pizza", None, 2_000, 6_000, 10).len(), 2);
        assert_eq!(s.search_in("", Some("a"), 0, 2_000, 10)[0].body, "pizza stasera");
        assert_eq!(s.search_in("", None, i64::MIN, i64::MAX, 2).len(), 2);
        assert!(s.search("  ", 10).is_empty());
    }

    #[test]
    fn stella_resta_e_non_scade() {
        let p = tmp("stella");
        let (a, b) = {
            let mut s = Store::open(&p, &[6u8; 32]).unwrap();
            let a = s.insert(msg("a", "indirizzo", 1_000, Folder::Inbox)).unwrap();
            let b = s.insert(msg("a", "vecchio", 2_000, Folder::Inbox)).unwrap();
            assert!(s.set_starred(a, true).unwrap());
            assert!(!s.set_starred(999, true).unwrap());
            (a, b)
        };
        let mut s = Store::open(&p, &[6u8; 32]).unwrap();
        assert_eq!(s.starred().len(), 1);
        assert_eq!(s.get(a).unwrap().flags & FLAG_STAR, FLAG_STAR);
        // la conservazione automatica non tocca i messaggi con la stella
        assert_eq!(s.delete_older_than(10_000).unwrap(), 1);
        assert!(s.get(a).is_some() && s.get(b).is_none());
        s.trash(&[a], 5).unwrap();
        assert!(s.starred().is_empty());
        s.restore(&[a]).unwrap();
        s.set_starred(a, false).unwrap();
        assert!(s.starred().is_empty());
    }

    #[test]
    fn ricerca_senza_maiuscole_ne_accenti() {
        let p = tmp("ricerca");
        let mut s = Store::open(&p, &[4u8; 32]).unwrap();
        s.insert(msg("a", "Ci vediamo al CAFFÈ 😀", 1, Folder::Inbox)).unwrap();
        s.insert(msg("a", "niente", 2, Folder::Inbox)).unwrap();
        assert_eq!(s.search("caffe", 10).len(), 1);
        assert_eq!(s.search("Caffè 😀", 10).len(), 1);
        assert!(s.search("zzz", 10).is_empty());
    }

    #[test]
    fn flag_e_file_cifrati() {
        let dir = std::env::temp_dir().join(format!("sms_flag_{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        let p = dir.join("messaggi.store");
        let id = {
            let mut s = Store::open(&p, &K).unwrap();
            let mut m = msg("+391", "segreto", 1, Folder::Inbox);
            m.flags = FLAG_E2E;
            m.raw = "SPE1:abc".into();
            assert_eq!(s.load_blob("chiavi_e2e").unwrap(), None);
            s.save_blob("chiavi_e2e", b"chiave segreta").unwrap();
            s.insert(m).unwrap()
        };
        let raw = fs::read(dir.join("chiavi_e2e.bin")).unwrap();
        assert!(!raw.windows(6).any(|w| w == b"chiave"));
        let s = Store::open(&p, &K).unwrap();
        assert_eq!(s.get(id).unwrap().flags, FLAG_E2E);
        assert_eq!(s.get(id).unwrap().raw, "SPE1:abc");
        assert_eq!(&s.load_blob("chiavi_e2e").unwrap().unwrap()[..], b"chiave segreta");
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn allegati_cifrati() {
        let dir = std::env::temp_dir().join(format!("sms_att_{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        let p = dir.join("messaggi.store");
        let foto = b"\xFF\xD8 dati della foto JPEG".to_vec();
        let (id, file) = {
            let mut s = Store::open(&p, &K).unwrap();
            let file = s.save_attachment(&foto).unwrap();
            let mut m = msg("+391", "guarda", 10, Folder::Inbox);
            m.attachments.push(Attachment {
                mime: "image/jpeg".into(),
                name: "foto.jpg".into(),
                file: file.clone(),
                size: foto.len() as u64,
            });
            (s.insert(m).unwrap(), file)
        };
        let raw = fs::read(dir.join("allegati").join(&file)).unwrap();
        assert!(!raw.windows(4).any(|w| w == b"JPEG"));
        let s = Store::open(&p, &K).unwrap();
        assert_eq!(s.get(id).unwrap().attachments[0].name, "foto.jpg");
        assert_eq!(&s.load_attachment(&file).unwrap()[..], &foto[..]);
        assert!(s.load_attachment("../messaggi.store").is_err());
        drop(s);
        let mut s = Store::open(&p, &K).unwrap();
        assert_eq!(s.get(id).unwrap().attachments.len(), 1);
        // file orfano eliminato dalla pulizia, quello in uso no
        let orfano = s.save_attachment(b"x").unwrap();
        assert_eq!(s.clean_attachments(), 1);
        assert!(!dir.join("allegati").join(&orfano).exists());
        s.delete(id).unwrap();
        assert!(!dir.join("allegati").join(&file).exists());
        fs::remove_dir_all(dir).unwrap();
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

    /// Memoria piena a metà scrittura: il file torna com'era e le scritture dopo non si perdono.
    #[test]
    fn inserimento_a_blocchi() {
        let p = tmp("blocchi");
        let ids = {
            let mut s = Store::open(&p, &K).unwrap();
            s.insert(msg("a", "prima", 1, Folder::Inbox)).unwrap();
            let list: Vec<Message> =
                (0..700).map(|i| msg("b", &format!("m{i}"), 10 + i, Folder::Inbox)).collect();
            s.insert_many(list).unwrap()
        };
        assert_eq!(ids.len(), 700);
        assert!(ids.windows(2).all(|w| w[1] == w[0] + 1));
        let mut s = Store::open(&p, &K).unwrap();
        assert_eq!(s.len(), 701);
        assert_eq!(s.messages("b").len(), 700);
        // gli id continuano dopo il blocco
        let next = s.insert(msg("a", "dopo", 2000, Folder::Inbox)).unwrap();
        assert_eq!(next, ids[699] + 1);
        let _ = fs::remove_file(&p);
    }

    #[test]
    fn archivio_riparato_si_apre_anche_se_la_pulizia_fallisce() {
        let dir = std::env::temp_dir().join(format!("sms_rip_{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        let p = dir.join("messaggi.store");
        {
            let mut s = Store::open(&p, &K).unwrap();
            s.insert(msg("a", "uno", 1, Folder::Inbox)).unwrap();
            s.insert(msg("a", "due", 2, Folder::Inbox)).unwrap();
            s.insert(msg("a", "tre", 3, Folder::Inbox)).unwrap();
        }
        // rovina il secondo record
        let mut raw = fs::read(&p).unwrap();
        let first_len =
            u32::from_le_bytes(raw[HEADER_LEN as usize..HEADER_LEN as usize + 4].try_into().unwrap())
                as usize;
        let i = HEADER_LEN as usize + 4 + first_len + 40;
        raw[i] ^= 0xFF;
        fs::write(&p, &raw).unwrap();
        // la riscrittura pulita non può avvenire (come con la memoria piena)
        fs::create_dir(p.with_extension("tmp")).unwrap();
        {
            let mut s = Store::open(&p, &K).unwrap();
            let bodies: Vec<&str> = s.all().map(|m| m.body.as_str()).collect();
            assert_eq!(bodies, vec!["uno", "tre"]);
            s.insert(msg("a", "quattro", 4, Folder::Inbox)).unwrap();
        }
        {
            let s = Store::open(&p, &K).unwrap();
            let bodies: Vec<&str> = s.all().map(|m| m.body.as_str()).collect();
            assert_eq!(bodies, vec!["uno", "tre", "quattro"]);
        }
        // spazio di nuovo disponibile: la pulizia riesce al prossimo avvio
        fs::remove_dir(p.with_extension("tmp")).unwrap();
        let s = Store::open(&p, &K).unwrap();
        assert_eq!(s.len(), 3);
        drop(s);
        let damaged = fs::read_dir(&dir)
            .unwrap()
            .filter(|e| e.as_ref().unwrap().file_name().to_string_lossy().starts_with("danneggiato"))
            .count();
        assert_eq!(damaged, 1);
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn scrittura_a_meta_non_rovina_l_archivio() {
        let p = tmp("meta");
        {
            let mut s = Store::open(&p, &K).unwrap();
            s.insert(msg("a", "uno", 1, Folder::Inbox)).unwrap();
        }
        // simula una versione vecchia che ha lasciato un record a metà, poi altri record validi
        let good_len = fs::metadata(&p).unwrap().len();
        {
            let mut s = Store::open(&p, &K).unwrap();
            s.insert(msg("a", "perso a metà", 2, Folder::Inbox)).unwrap();
        }
        let raw = fs::read(&p).unwrap();
        let partial = &raw[good_len as usize..good_len as usize + 30];
        let mut f = raw[..good_len as usize].to_vec();
        f.extend_from_slice(partial);
        fs::write(&p, &f).unwrap();
        // il record a metà ora è in coda: viene scartato come tronco
        {
            let mut s = Store::open(&p, &K).unwrap();
            s.insert(msg("a", "dopo", 3, Folder::Inbox)).unwrap();
        }
        // record a metà in mezzo (come lasciato da build vecchie) + record buoni dopo
        let mut f2 = raw[..good_len as usize].to_vec();
        f2.extend_from_slice(partial);
        let dopo = fs::read(&p).unwrap();
        f2.extend_from_slice(&dopo[good_len as usize..]);
        fs::write(&p, &f2).unwrap();
        let s = Store::open(&p, &K).unwrap();
        let bodies: Vec<&str> = s.all().map(|m| m.body.as_str()).collect();
        assert_eq!(bodies, vec!["uno", "dopo"]);
        drop(s);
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
        // il record alterato non viene mai accettato; gli altri si salvano
        let s = Store::open(&p, &K).unwrap();
        assert_eq!(s.len(), 1);
        assert_eq!(s.all().next().unwrap().body, "due");
        drop(s);
        assert_eq!(Store::open(&p, &K).unwrap().len(), 1);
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
        // fuori ordine: non si accettano entrambi come se nulla fosse
        assert!(Store::open(&p, &K).unwrap().len() < 2);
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
        let p = tmp("ricerca_accenti");
        let mut s = Store::open(&p, &K).unwrap();
        s.insert(msg("a", "Ci vediamo PERCHÉ è tardi", 1, Folder::Inbox)).unwrap();
        s.insert(msg("b", "niente", 2, Folder::Inbox)).unwrap();
        assert_eq!(s.search("perche", 10).len(), 1);
        assert_eq!(s.search("  ", 10).len(), 0);
        fs::remove_file(p).unwrap();
    }
}
