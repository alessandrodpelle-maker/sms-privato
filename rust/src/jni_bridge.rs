//! Funzioni JNI esposte alla classe `org.smsprivato.NativeCore`.
//! Ogni ingresso intercetta i panic, così un errore in Rust non chiude l'app.
//!
//! Elenchi e messaggi tornano a Kotlin come un unico `byte[]` (interi little endian,
//! stringhe = lunghezza u32 + UTF-8): una sola copia attraverso JNI, nessun oggetto per campo.

use crate::store::{Attachment, Folder, Message, Store, ThreadSummary, MIME_MMS_PENDING, R, W};
use crate::{e2e, mms, otp, phone, segments, spam};
use jni::objects::{JByteArray, JClass, JString};
use jni::sys::{jboolean, jbyteArray, jint, jintArray, jlong, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use std::ffi::CString;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::sync::Mutex;
use zeroize::Zeroizing;

static STORE: Mutex<Option<Store>> = Mutex::new(None);

fn log(msg: &str) {
    let tag = CString::new("sms_core").unwrap();
    let text = CString::new(msg.replace('\0', "")).unwrap();
    unsafe {
        android_log_sys::__android_log_write(
            android_log_sys::LogPriority::INFO as i32,
            tag.as_ptr(),
            text.as_ptr(),
        );
    }
}

fn guard<T>(default: T, f: impl FnOnce() -> T) -> T {
    catch_unwind(AssertUnwindSafe(f)).unwrap_or_else(|_| {
        log("panic intercettato in sms_core");
        default
    })
}

/// Esegue `f` sull'archivio aperto; `default` se chiuso, in errore o in panico.
fn with_store<T>(default: T, f: impl FnOnce(&mut Store) -> Option<T>) -> T {
    guard(None, || {
        let mut g = STORE.lock().unwrap_or_else(|e| e.into_inner());
        g.as_mut().and_then(f)
    })
    .unwrap_or(default)
}

fn jstr(env: &mut JNIEnv, s: &JString) -> String {
    if s.is_null() {
        return String::new();
    }
    env.get_string(s).map(Into::into).unwrap_or_default()
}

fn out_str(env: &mut JNIEnv, s: &str) -> jstring {
    env.new_string(s).map(|j| j.into_raw()).unwrap_or(std::ptr::null_mut())
}

fn out_bytes(env: &mut JNIEnv, b: &[u8]) -> jbyteArray {
    env.byte_array_from_slice(b).map(|a| a.into_raw()).unwrap_or(std::ptr::null_mut())
}

fn jbool(b: bool) -> jboolean {
    if b { JNI_TRUE } else { JNI_FALSE }
}

fn encode_messages<'a>(list: impl IntoIterator<Item = &'a Message>) -> Zeroizing<Vec<u8>> {
    let list: Vec<&Message> = list.into_iter().collect();
    let mut w = W(Vec::with_capacity(64 + list.len() * 96));
    w.u32(list.len() as u32);
    for m in list {
        w.msg(m).atts(&m.attachments).u8(m.flags).str(&m.raw);
    }
    Zeroizing::new(w.0)
}

/// Chiave della conversazione: indirizzi separati da virgola = gruppo.
fn key_for(address: &str, cc: &str) -> String {
    if address.contains(',') {
        let list: Vec<String> = address.split(',').map(|a| a.trim().to_string()).collect();
        phone::group_key(&list, cc)
    } else {
        phone::thread_key(address, cc)
    }
}

fn random_hex(n: usize) -> String {
    let mut b = vec![0u8; n];
    let _ = getrandom::getrandom(&mut b);
    b.iter().map(|c| format!("{c:02x}")).collect()
}

/// Parti di un messaggio da Kotlin: [u32 n][mime, nome, u32 len, dati]...
fn read_parts(data: &[u8]) -> Option<Vec<mms::Part>> {
    let mut r = R(data);
    let n = r.u32()? as usize;
    if n > 64 {
        return None;
    }
    let mut v = Vec::with_capacity(n);
    for _ in 0..n {
        let content_type = r.str()?;
        let name = r.str()?;
        let len = r.u32()? as usize;
        let data = r.bytes(len)?.to_vec();
        v.push(mms::Part { content_type, name, data, ..Default::default() });
    }
    r.0.is_empty().then_some(v)
}

/// Salva cifrate le parti non testuali (niente SMIL) e restituisce testo e allegati.
fn store_parts(s: &Store, parts: &[mms::Part]) -> Option<(String, Vec<Attachment>)> {
    let mut texts = Vec::new();
    let mut atts = Vec::new();
    for p in parts {
        if p.is_smil() {
            continue;
        }
        if p.is_text() {
            let t = p.text();
            if !t.trim().is_empty() {
                texts.push(t.trim().to_string());
            }
            continue;
        }
        let file = s.save_attachment(&p.data).ok()?;
        atts.push(Attachment { mime: p.content_type.clone(), name: p.name.clone(), file, size: p.data.len() as u64 });
    }
    Some((texts.join("\n"), atts))
}

fn encode_threads(list: &[ThreadSummary]) -> Zeroizing<Vec<u8>> {
    let mut w = W(Vec::with_capacity(16 + list.len() * 96));
    w.u32(list.len() as u32);
    for t in list {
        w.str(&t.thread)
            .str(&t.address)
            .str(&t.snippet)
            .i64(t.date_ms)
            .u8(t.folder as u8)
            .u32(t.unread)
            .u32(t.count);
    }
    Zeroizing::new(w.0)
}

/// Apre l'archivio cifrato. `null` se riuscito, altrimenti l'errore.
#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_storeOpen<'l>(
    mut env: JNIEnv<'l>,
    _c: JClass<'l>,
    path: JString<'l>,
    key: JByteArray<'l>,
) -> jstring {
    let path = jstr(&mut env, &path);
    let key = Zeroizing::new(env.convert_byte_array(&key).unwrap_or_default());
    let err = guard(Some("panic".to_string()), || match Store::open(&path, &key) {
        Ok(s) => {
            *STORE.lock().unwrap_or_else(|e| e.into_inner()) = Some(s);
            None
        }
        Err(e) => Some(e.to_string()),
    });
    match err {
        None => std::ptr::null_mut(),
        Some(e) => out_str(&mut env, &e),
    }
}

#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_storeIsOpen(_env: JNIEnv, _c: JClass) -> jboolean {
    jbool(guard(false, || STORE.lock().map(|g| g.is_some()).unwrap_or(false)))
}

/// Salva un messaggio; la conversazione si ricava dall'indirizzo. Restituisce l'id o -1.
#[no_mangle]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_org_smsprivato_NativeCore_storeInsert<'l>(
    mut env: JNIEnv<'l>,
    _c: JClass<'l>,
    address: JString<'l>,
    body: JString<'l>,
    date_ms: jlong,
    folder: jint,
    read: jboolean,
    sub_id: jint,
    status: jint,
    home_cc: JString<'l>,
    flags: jint,
) -> jlong {
    let address = jstr(&mut env, &address);
    let body = Zeroizing::new(jstr(&mut env, &body));
    let cc = jstr(&mut env, &home_cc);
    with_store(-1, |s| {
        let m = Message {
            id: 0,
            thread: key_for(&address, &cc),
            address: address.clone(),
            body: body.to_string(),
            date_ms,
            folder: Folder::from_u8(folder as u8),
            read: read == JNI_TRUE,
            sub_id,
            status,
            attachments: Vec::new(),
            flags: flags as u8,
            raw: String::new(),
        };
        s.insert(m).ok().map(|id| id as jlong)
    })
}

const IMPORT_BATCH: usize = 500;

/// Inserisce un blocco di SMS (importazione dal telefono) con una sola scrittura su disco.
/// Formato: u32 n, poi per ognuno indirizzo, testo, i64 data, u8 cartella, u8 letto, i32 SIM, i32 stato.
/// Restituisce quanti ne ha salvati, -1 se errore (in quel caso nessuno).
#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_storeInsertBatch<'l>(
    env: JNIEnv<'l>,
    _c: JClass<'l>,
    data: JByteArray<'l>,
    home_cc: JString<'l>,
) -> jint {
    let mut env = env;
    let data = Zeroizing::new(env.convert_byte_array(&data).unwrap_or_default());
    let cc = jstr(&mut env, &home_cc);
    with_store(-1, |s| {
        let mut r = R(&data);
        let n = r.u32()? as usize;
        let mut list = Vec::with_capacity(n.min(IMPORT_BATCH * 4));
        for _ in 0..n {
            let address = r.str()?;
            let body = r.str()?;
            let date_ms = r.i64()?;
            let folder = Folder::from_u8(r.u8()?);
            let read = r.u8()? != 0;
            let sub_id = r.i32()?;
            let status = r.i32()?;
            list.push(Message {
                id: 0,
                thread: key_for(&address, &cc),
                address,
                body,
                date_ms,
                folder,
                read,
                sub_id,
                status,
                attachments: Vec::new(),
                flags: 0,
                raw: String::new(),
            });
        }
        let count = list.len() as jint;
        s.insert_many(list).ok()?;
        Some(count)
    })
}

#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_storeSetStatus(
    _env: JNIEnv,
    _c: JClass,
    id: jlong,
    folder: jint,
    status: jint,
) -> jboolean {
    jbool(with_store(false, |s| {
        // cartella negativa = resta dov'è (es. MMS da scaricare finito nello spam)
        let f = if folder < 0 { s.get(id as u64)?.folder } else { Folder::from_u8(folder as u8) };
        Some(s.set_status(id as u64, f, status).is_ok())
    }))
}

#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_storeSetRead(
    _env: JNIEnv,
    _c: JClass,
    id: jlong,
    read: jboolean,
) -> jboolean {
    jbool(with_store(false, |s| Some(s.set_read(id as u64, read == JNI_TRUE).is_ok())))
}

#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_storeMarkThreadRead<'l>(
    mut env: JNIEnv<'l>,
    _c: JClass<'l>,
    thread: JString<'l>,
) -> jboolean {
    let t = jstr(&mut env, &thread);
    jbool(with_store(false, |s| Some(s.mark_thread_read(&t).is_ok())))
}

#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_storeDelete(_env: JNIEnv, _c: JClass, id: jlong) -> jboolean {
    jbool(with_store(false, |s| Some(s.delete(id as u64).is_ok())))
}

// ---------- cestino ----------

#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_storeTrash(_env: JNIEnv, _c: JClass, id: jlong, at_ms: jlong) -> jboolean {
    jbool(with_store(false, |s| Some(s.trash(&[id as u64], at_ms).is_ok())))
}

#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_storeTrashThread<'l>(
    mut env: JNIEnv<'l>,
    _c: JClass<'l>,
    thread: JString<'l>,
    at_ms: jlong,
) -> jint {
    let t = jstr(&mut env, &thread);
    with_store(-1, |s| s.trash_thread(&t, at_ms).ok().map(|n| n as jint))
}

#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_storeRestore(_env: JNIEnv, _c: JClass, id: jlong) -> jboolean {
    jbool(with_store(false, |s| Some(s.restore(&[id as u64]).is_ok())))
}

#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_storeRestoreThread<'l>(
    mut env: JNIEnv<'l>,
    _c: JClass<'l>,
    thread: JString<'l>,
    at_ms: jlong,
) -> jint {
    let t = jstr(&mut env, &thread);
    with_store(-1, |s| s.restore_thread(&t, at_ms).ok().map(|n| n as jint))
}

/// Il cestino, dall'ultimo eliminato.
#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_storeTrashList(mut env: JNIEnv, _c: JClass) -> jbyteArray {
    let b = with_store(Zeroizing::new(Vec::new()), |s| Some(encode_messages(s.trashed().into_iter().map(|(m, _)| m))));
    out_bytes(&mut env, &b)
}

/// Mette o toglie la stella (messaggio speciale).
#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_storeSetStarred(_env: JNIEnv, _c: JClass, id: jlong, on: jboolean) -> jboolean {
    jbool(with_store(false, |s| s.set_starred(id as u64, on == JNI_TRUE).ok()))
}

/// Messaggi speciali di tutte le conversazioni, dal più recente.
#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_storeStarred(mut env: JNIEnv, _c: JClass) -> jbyteArray {
    let b = with_store(Zeroizing::new(Vec::new()), |s| Some(encode_messages(s.starred())));
    out_bytes(&mut env, &b)
}

/// Svuota il cestino: i messaggi entrati prima di `before_ms` (Long.MAX_VALUE = tutti).
#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_storeEmptyTrash(_env: JNIEnv, _c: JClass, before_ms: jlong) -> jint {
    with_store(-1, |s| s.empty_trash(before_ms).ok().map(|n| n as jint))
}

#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_storeSetThreadSpam<'l>(
    mut env: JNIEnv<'l>,
    _c: JClass<'l>,
    thread: JString<'l>,
    spam: jboolean,
) -> jboolean {
    let t = jstr(&mut env, &thread);
    jbool(with_store(false, |s| Some(s.set_thread_spam(&t, spam == JNI_TRUE).is_ok())))
}

#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_storeDeleteThread<'l>(
    mut env: JNIEnv<'l>,
    _c: JClass<'l>,
    thread: JString<'l>,
) -> jboolean {
    let t = jstr(&mut env, &thread);
    jbool(with_store(false, |s| Some(s.delete_thread(&t).is_ok())))
}

/// Eliminazione automatica: messaggi più vecchi di `beforeMs`. Restituisce quanti, -1 se errore.
#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_storeDeleteOlderThan(
    _env: JNIEnv,
    _c: JClass,
    before_ms: jlong,
) -> jint {
    with_store(-1, |s| s.delete_older_than(before_ms).ok().map(|n| n as jint))
}

/// Conversazioni: u32 n, poi per ognuna thread, indirizzo, anteprima, data, cartella, non letti, totale.
/// `spam` = solo i messaggi fermati dal filtro.
#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_storeThreads(
    mut env: JNIEnv,
    _c: JClass,
    spam: jboolean,
) -> jbyteArray {
    let b = with_store(Zeroizing::new(Vec::new()), |s| Some(encode_threads(&s.threads(spam == JNI_TRUE))));
    out_bytes(&mut env, &b)
}

/// Messaggi di una conversazione, dal più vecchio.
#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_storeMessages<'l>(
    mut env: JNIEnv<'l>,
    _c: JClass<'l>,
    thread: JString<'l>,
) -> jbyteArray {
    let t = jstr(&mut env, &thread);
    let b = with_store(Zeroizing::new(Vec::new()), |s| Some(encode_messages(s.messages(&t))));
    out_bytes(&mut env, &b)
}

/// Messaggi pianificati (cartella Queued) di tutte le conversazioni, dal più vicino.
#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_storeQueued(mut env: JNIEnv, _c: JClass) -> jbyteArray {
    let b = with_store(Zeroizing::new(Vec::new()), |s| {
        let mut q: Vec<&Message> = s.all().filter(|m| m.folder == Folder::Queued).collect();
        q.sort_by_key(|m| m.date_ms);
        Some(encode_messages(q))
    });
    out_bytes(&mut env, &b)
}

/// Cambia la data di un messaggio (orario di un invio pianificato).
#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_storeSetDate(_env: JNIEnv, _c: JClass, id: jlong, date_ms: jlong) -> jboolean {
    jbool(with_store(false, |s| {
        let mut m = s.get(id as u64)?.clone();
        m.date_ms = date_ms;
        s.replace(m).ok().map(|_| true)
    }))
}

#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_storeSearch<'l>(
    mut env: JNIEnv<'l>,
    _c: JClass<'l>,
    query: JString<'l>,
    limit: jint,
) -> jbyteArray {
    let q = jstr(&mut env, &query);
    let b = with_store(Zeroizing::new(Vec::new()), |s| {
        Some(encode_messages(s.search(&q, limit.max(0) as usize)))
    });
    out_bytes(&mut env, &b)
}

/// Ricerca con filtri: conversazione (vuota = tutte) e intervallo di date in millisecondi.
#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_storeSearchFiltered<'l>(
    mut env: JNIEnv<'l>,
    _c: JClass<'l>,
    query: JString<'l>,
    thread: JString<'l>,
    from_ms: jlong,
    to_ms: jlong,
    limit: jint,
) -> jbyteArray {
    let q = jstr(&mut env, &query);
    let t = jstr(&mut env, &thread);
    let b = with_store(Zeroizing::new(Vec::new()), |s| {
        let thread = (!t.is_empty()).then_some(t.as_str());
        Some(encode_messages(s.search_in(&q, thread, from_ms, to_ms, limit.max(0) as usize)))
    });
    out_bytes(&mut env, &b)
}

/// Tutti i messaggi, per il backup cifrato (che Kotlin protegge con la password dell'utente).
#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_storeExport(mut env: JNIEnv, _c: JClass) -> jbyteArray {
    let b = with_store(Zeroizing::new(Vec::new()), |s| {
        // formato 2: u32::MAX, versione, poi i messaggi con il contenuto degli allegati
        let mut w = W(Vec::with_capacity(64 + s.len() * 96));
        w.u32(u32::MAX).u8(3).u32(s.len() as u32);
        for m in s.all() {
            w.msg(m).atts(&m.attachments).u8(m.flags);
            for a in &m.attachments {
                let data = if a.mime == MIME_MMS_PENDING { Default::default() } else { s.load_attachment(&a.file).unwrap_or_default() };
                w.u32(data.len() as u32);
                w.0.extend_from_slice(&data);
            }
        }
        Some(Zeroizing::new(w.0))
    });
    out_bytes(&mut env, &b)
}

/// Importa messaggi esportati con `storeExport`, saltando i doppioni
/// (stessa conversazione, data, cartella e testo). Restituisce quanti nuovi, -1 se errore.
#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_storeImport<'l>(
    env: JNIEnv<'l>,
    _c: JClass<'l>,
    data: JByteArray<'l>,
    off: jint,
    len: jint,
) -> jint {
    // una sola copia in Rust; si usa solo la parte dei messaggi (il backup decifrato contiene
    // anche impostazioni e bloccati, pochi byte)
    let all = Zeroizing::new(env.convert_byte_array(&data).unwrap_or_default());
    if off < 0 || len < 0 || (off as usize).checked_add(len as usize).is_none_or(|e| e > all.len()) {
        return -1;
    }
    let data = &all[off as usize..off as usize + len as usize];
    with_store(-1, |s| {
        // prima passata: solo controllo della struttura (niente copie), così un file rovinato
        // non lascia un'importazione a metà
        let mut count = 0usize;
        read_export(data, |_, _| {
            count += 1;
            Some(())
        })?;
        // doppioni: impronta di conversazione, data, cartella e testo (non una copia dei testi)
        let mut seen: std::collections::HashSet<[u8; 16]> = s.all_with_trash().map(dedup_key).collect();
        // a blocchi: una sola scrittura su disco per blocco invece che per messaggio
        let mut added = 0;
        let mut batch = Vec::with_capacity(IMPORT_BATCH.min(count));
        read_export(data, |mut m, datas| {
            if !seen.insert(dedup_key(&m)) {
                return Some(());
            }
            for (a, d) in m.attachments.iter_mut().zip(datas.iter()) {
                if a.mime != MIME_MMS_PENDING {
                    a.file = s.save_attachment(d).ok()?;
                }
            }
            batch.push(m);
            if batch.len() == IMPORT_BATCH {
                added += batch.len() as jint;
                s.insert_many(std::mem::take(&mut batch)).ok()?;
            }
            Some(())
        })?;
        added += batch.len() as jint;
        s.insert_many(batch).ok()?;
        Some(added)
    })
}

/// Impronta per riconoscere i doppioni in importazione.
fn dedup_key(m: &Message) -> [u8; 16] {
    use blake2::{Blake2s256, Digest};
    let mut h = Blake2s256::new();
    h.update(m.thread.as_bytes());
    h.update([0]);
    h.update(m.date_ms.to_le_bytes());
    h.update([m.folder as u8, 0]);
    h.update(m.body.as_bytes());
    let d = h.finalize();
    let mut k = [0u8; 16];
    k.copy_from_slice(&d[..16]);
    k
}

/// Legge un'esportazione di `storeExport` (formati 1, 2 e 3) messaggio per messaggio; il
/// contenuto degli allegati resta nel buffer (nessuna copia).
fn read_export<'a>(data: &'a [u8], mut f: impl FnMut(Message, Vec<&'a [u8]>) -> Option<()>) -> Option<()> {
    let mut r = R(data);
    let mut n = r.u32()?;
    let v2 = n == u32::MAX;
    let mut with_flags = false;
    if v2 {
        match r.u8()? {
            2 => {}
            3 => with_flags = true,
            _ => return None,
        }
        n = r.u32()?;
    }
    for _ in 0..n {
        if !v2 {
            f(r.msg()?, Vec::new())?;
            continue;
        }
        let mut m = r.msg_atts()?;
        if with_flags {
            m.flags = r.u8()?;
        }
        let mut datas = Vec::with_capacity(m.attachments.len());
        for _ in 0..m.attachments.len() {
            let len = r.u32()? as usize;
            datas.push(r.bytes(len)?);
        }
        f(m, datas)?;
    }
    Some(())
}

#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_threadKey<'l>(
    mut env: JNIEnv<'l>,
    _c: JClass<'l>,
    address: JString<'l>,
    home_cc: JString<'l>,
) -> jstring {
    let (a, cc) = (jstr(&mut env, &address), jstr(&mut env, &home_cc));
    // con più indirizzi separati da virgola è la chiave del gruppo
    let k = guard(String::new(), || key_for(&a, &cc));
    out_str(&mut env, &k)
}

/// Contatore sotto il campo di testo: [parti, caratteri rimasti, 1 se Unicode].
#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_smsCount<'l>(
    mut env: JNIEnv<'l>,
    _c: JClass<'l>,
    text: JString<'l>,
) -> jintArray {
    let t = Zeroizing::new(jstr(&mut env, &text));
    let c = guard(segments::Count { parts: 1, remaining: 160, unicode: false }, || segments::count(&t));
    let vals = [c.parts as jint, c.remaining as jint, c.unicode as jint];
    match env.new_int_array(3) {
        Ok(a) => {
            let _ = env.set_int_array_region(&a, 0, &vals);
            a.into_raw()
        }
        Err(_) => std::ptr::null_mut(),
    }
}

/// Codice di verifica nel testo, null se il messaggio non sembra un OTP.
#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_otpCode<'l>(
    mut env: JNIEnv<'l>,
    _c: JClass<'l>,
    body: JString<'l>,
) -> jstring {
    let b = Zeroizing::new(jstr(&mut env, &body));
    match guard(None, || otp::code(&b)) {
        Some(c) => out_str(&mut env, &c),
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_normalize<'l>(
    mut env: JNIEnv<'l>,
    _c: JClass<'l>,
    raw: JString<'l>,
) -> jstring {
    let r = jstr(&mut env, &raw);
    let n = guard(String::new(), || phone::normalize(&r));
    out_str(&mut env, &n)
}

#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_sameNumber<'l>(
    mut env: JNIEnv<'l>,
    _c: JClass<'l>,
    a: JString<'l>,
    b: JString<'l>,
) -> jboolean {
    let (a, b) = (jstr(&mut env, &a), jstr(&mut env, &b));
    jbool(guard(false, || phone::same_number(&a, &b)))
}

/// Filtro spam: 0 consenti, 1 nascosto, 2 sconosciuto, 3 in lista, 4 estero, 5 call center.
#[no_mangle]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_org_smsprivato_NativeCore_spamVerdict<'l>(
    mut env: JNIEnv<'l>,
    _c: JClass<'l>,
    number: JString<'l>,
    in_contacts: jboolean,
    block_unknown: jboolean,
    block_foreign: jboolean,
    block_telemarketing: jboolean,
    home_cc: JString<'l>,
    block_list: JString<'l>,
    allow_list: JString<'l>,
) -> jint {
    let number = jstr(&mut env, &number);
    let (block_text, allow_text) = (jstr(&mut env, &block_list), jstr(&mut env, &allow_list));
    // I mittenti alfanumerici (banche, corrieri) non sono numeri: mai "esteri" o "nascosti";
    // si fermano solo se il loro nome è nell'elenco spam (e non in quello dei consentiti).
    if number.chars().any(|c| c.is_alphabetic()) {
        return guard(0, || {
            let blocked = spam::name_listed(&number, &spam::parse_names(&block_text))
                && !spam::name_listed(&number, &spam::parse_names(&allow_text));
            blocked as jint
        });
    }
    let rules = spam::Rules {
        block_hidden: false,
        block_unknown: block_unknown == JNI_TRUE,
        block_foreign: block_foreign == JNI_TRUE,
        block_telemarketing: block_telemarketing == JNI_TRUE,
        home_cc: jstr(&mut env, &home_cc),
        block_list: spam::Rules::parse_list(&block_text),
        allow_list: spam::Rules::parse_list(&allow_text),
    };
    guard(0, || spam::verdict(&number, in_contacts == JNI_TRUE, false, &rules) as jint)
}

/// Controllo del testo: 0 = passa, 1 = parola dell'elenco, 2 = link truffa (vedi `spam::text_verdict`).
#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_spamText<'l>(
    mut env: JNIEnv<'l>,
    _c: JClass<'l>,
    body: JString<'l>,
    words: JString<'l>,
    heuristics: jboolean,
) -> jint {
    let body = Zeroizing::new(jstr(&mut env, &body));
    let words = jstr(&mut env, &words);
    guard(0, || spam::text_verdict(&body, &spam::parse_words(&words), heuristics == JNI_TRUE) as jint)
}

#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_matchesPattern<'l>(
    mut env: JNIEnv<'l>,
    _c: JClass<'l>,
    pattern: JString<'l>,
    number: JString<'l>,
    home_cc: JString<'l>,
) -> jboolean {
    let (p, n, cc) = (jstr(&mut env, &pattern), jstr(&mut env, &number), jstr(&mut env, &home_cc));
    jbool(guard(false, || spam::matches_cc(&p, &n, &cc)))
}

// ---------------------------------------------------------------- MMS

/// Contenuto decifrato di un allegato (`null` se non esiste).
#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_storeAttachment<'l>(
    mut env: JNIEnv<'l>,
    _c: JClass<'l>,
    file: JString<'l>,
) -> jbyteArray {
    let f = jstr(&mut env, &file);
    match with_store(None, |s| Some(s.load_attachment(&f).ok())) {
        Some(b) => out_bytes(&mut env, &b),
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_storeCleanAttachments(_env: JNIEnv, _c: JClass) -> jint {
    with_store(0, |s| Some(s.clean_attachments() as jint))
}

/// Salva un MMS in uscita (o una bozza con allegati). `addresses` separati da virgola,
/// `parts` come in `read_parts`. Restituisce l'id o -1.
#[no_mangle]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_org_smsprivato_NativeCore_storeInsertMms<'l>(
    mut env: JNIEnv<'l>,
    _c: JClass<'l>,
    addresses: JString<'l>,
    parts: JByteArray<'l>,
    date_ms: jlong,
    folder: jint,
    sub_id: jint,
    status: jint,
    home_cc: JString<'l>,
) -> jlong {
    let address = jstr(&mut env, &addresses);
    let cc = jstr(&mut env, &home_cc);
    let data = Zeroizing::new(env.convert_byte_array(&parts).unwrap_or_default());
    with_store(-1, |s| {
        let parts = read_parts(&data)?;
        let (body, attachments) = store_parts(s, &parts)?;
        let m = Message {
            id: 0,
            thread: key_for(&address, &cc),
            address: address.clone(),
            body,
            date_ms,
            folder: Folder::from_u8(folder as u8),
            read: true,
            sub_id,
            status,
            attachments,
            flags: 0,
            raw: String::new(),
        };
        s.insert(m).ok().map(|id| id as jlong)
    })
}

/// Notifica WAP push di un MMS: la salva come messaggio "da scaricare" e restituisce
/// [id i64][transaction id][content location][mittente] (vuoto se non è una notifica valida
/// o se è un doppione già ricevuto).
#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_mmsOnNotification<'l>(
    mut env: JNIEnv<'l>,
    _c: JClass<'l>,
    pdu: JByteArray<'l>,
    date_ms: jlong,
    sub_id: jint,
    home_cc: JString<'l>,
) -> jbyteArray {
    let pdu = env.convert_byte_array(&pdu).unwrap_or_default();
    let cc = jstr(&mut env, &home_cc);
    let b = with_store(Vec::new(), |s| {
        let n = mms::parse_notification(&pdu).ok()?;
        // i gestori a volte ripetono la notifica: stesso indirizzo di scaricamento = doppione
        if s.all().any(|m| m.attachments.iter().any(|a| a.mime == MIME_MMS_PENDING && a.name == n.content_location)) {
            return None;
        }
        let from = if n.from.is_empty() { "?".to_string() } else { n.from.clone() };
        let m = Message {
            id: 0,
            thread: phone::thread_key(&from, &cc),
            address: from.clone(),
            body: n.subject.clone(),
            date_ms,
            folder: Folder::Inbox,
            read: false,
            sub_id,
            status: crate::store::STATUS_PENDING,
            attachments: vec![Attachment {
                mime: MIME_MMS_PENDING.into(),
                name: n.content_location.clone(),
                file: n.transaction_id.clone(),
                size: n.size,
            }],
            flags: 0,
            raw: String::new(),
        };
        let id = s.insert(m).ok()?;
        let mut w = W(Vec::new());
        w.i64(id as i64).str(&n.transaction_id).str(&n.content_location).str(&from);
        Some(w.0)
    });
    out_bytes(&mut env, &b)
}

/// MMS scaricato: sostituisce il segnaposto `pending_id` con il messaggio completo
/// (allegati cifrati, conversazione di gruppo se ci sono altri destinatari).
/// Restituisce [thread][mittente][testo][u32 allegati] oppure vuoto se la PDU non è valida.
#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_mmsOnRetrieved<'l>(
    mut env: JNIEnv<'l>,
    _c: JClass<'l>,
    pending_id: jlong,
    pdu: JByteArray<'l>,
    my_number: JString<'l>,
    home_cc: JString<'l>,
) -> jbyteArray {
    let pdu = Zeroizing::new(env.convert_byte_array(&pdu).unwrap_or_default());
    let me = jstr(&mut env, &my_number);
    let cc = jstr(&mut env, &home_cc);
    let b = with_store(Vec::new(), |s| {
        let r = mms::parse_retrieve(&pdu).ok()?;
        let old = s.get(pending_id as u64)?.clone();
        let (text, attachments) = store_parts(s, &r.parts)?;
        let subject = r.subject.trim();
        let body = if subject.is_empty() || subject.eq_ignore_ascii_case("nosubject") || text.contains(subject) {
            text
        } else if text.is_empty() {
            subject.to_string()
        } else {
            format!("{subject}\n{text}")
        };
        let people = if r.from.is_empty() { vec![old.address.clone()] } else { mms::participants(&r, &me, &cc) };
        let address = people.join(",");
        let m = Message {
            id: old.id,
            thread: key_for(&address, &cc),
            address,
            body,
            date_ms: if r.date > 0 { (r.date as i64) * 1000 } else { old.date_ms },
            folder: old.folder,
            read: old.read,
            sub_id: old.sub_id,
            status: crate::store::STATUS_NONE,
            attachments,
            flags: 0,
            raw: String::new(),
        };
        let mut w = W(Vec::new());
        w.str(&m.thread).str(&r.from).str(&m.body).u32(m.attachments.len() as u32);
        s.replace(m).ok()?;
        Some(w.0)
    });
    out_bytes(&mut env, &b)
}

/// PDU m-send-req per `addresses` (separati da virgola) con le parti date.
#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_mmsEncodeSend<'l>(
    mut env: JNIEnv<'l>,
    _c: JClass<'l>,
    addresses: JString<'l>,
    parts: JByteArray<'l>,
    delivery_report: jboolean,
) -> jbyteArray {
    let to: Vec<String> = jstr(&mut env, &addresses).split(',').map(|a| a.trim().to_string()).filter(|a| !a.is_empty()).collect();
    let data = Zeroizing::new(env.convert_byte_array(&parts).unwrap_or_default());
    let b = guard(Vec::new(), || {
        let mut parts = read_parts(&data).unwrap_or_default();
        for p in parts.iter_mut().filter(|p| p.content_type.starts_with("text/")) {
            p.charset = 106;
        }
        if to.is_empty() || parts.is_empty() {
            return Vec::new();
        }
        mms::encode_send_req(&random_hex(8), &to, "", delivery_report == JNI_TRUE, &parts)
    });
    out_bytes(&mut env, &b)
}

/// Esito di m-send-conf: 0x80 = accettato, altro = errore del gestore, -1 = PDU non valida.
#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_mmsSendConfStatus<'l>(
    env: JNIEnv<'l>,
    _c: JClass<'l>,
    pdu: JByteArray<'l>,
) -> jint {
    let pdu = env.convert_byte_array(&pdu).unwrap_or_default();
    guard(-1, || mms::parse_send_conf(&pdu).map(|c| c.response_status as jint).unwrap_or(-1))
}

/// m-notifyresp-ind (retrieved = true dopo lo scaricamento, false per rimandarlo).
#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_mmsEncodeNotifyResp<'l>(
    mut env: JNIEnv<'l>,
    _c: JClass<'l>,
    transaction_id: JString<'l>,
    retrieved: jboolean,
) -> jbyteArray {
    let tid = jstr(&mut env, &transaction_id);
    let status = if retrieved == JNI_TRUE { mms::STATUS_RETRIEVED } else { mms::STATUS_DEFERRED };
    let b = guard(Vec::new(), || mms::encode_notify_resp(&tid, status));
    out_bytes(&mut env, &b)
}

// ---------------------------------------------------------------- cifratura end-to-end

const KEYRING_BLOB: &str = "chiavi_e2e";
static KEYRING: Mutex<Option<e2e::KeyRing>> = Mutex::new(None);

fn now_s() -> u64 {
    std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map(|d| d.as_secs()).unwrap_or(0)
}

/// Esegue `f` sul portachiavi (caricato dall'archivio la prima volta); con `save` lo riscrive cifrato.
/// Salvataggio delle chiavi dopo un'operazione.
#[derive(PartialEq, Eq, Clone, Copy)]
enum Save {
    No,
    /// Se il salvataggio fallisce l'operazione è fallita (assegnare o togliere una chiave).
    Must,
    /// Si salva se si può, ma il risultato vale comunque (es. testo già decifrato: perderlo per
    /// la memoria piena lo farebbe poi scartare come "ripetuto").
    Try,
}

fn with_keys<T>(default: T, save: Save, f: impl FnOnce(&mut e2e::KeyRing) -> Option<T>) -> T {
    guard(None, || {
        let g = STORE.lock().unwrap_or_else(|e| e.into_inner());
        let store = g.as_ref()?;
        let mut k = KEYRING.lock().unwrap_or_else(|e| e.into_inner());
        if k.is_none() {
            *k = Some(match store.load_blob(KEYRING_BLOB) {
                Ok(Some(b)) => e2e::KeyRing::decode(&b)?,
                Ok(None) => e2e::KeyRing::default(),
                Err(_) => return None,
            });
        }
        let ring = k.as_mut()?;
        let out = f(ring)?;
        match save {
            Save::No => {}
            Save::Must => store.save_blob(KEYRING_BLOB, &ring.encode()).ok()?,
            Save::Try => {
                if store.save_blob(KEYRING_BLOB, &ring.encode()).is_err() {
                    log("chiavi E2E non salvate");
                }
            }
        }
        Some(out)
    })
    .unwrap_or(default)
}

/// Tutte le chiavi E2E (con lo stato contro le ripetizioni), per il backup cifrato con password.
#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_e2eExport(mut env: JNIEnv, _c: JClass) -> jbyteArray {
    let b = with_keys(Zeroizing::new(Vec::new()), Save::No, |r| Some(r.encode()));
    out_bytes(&mut env, &b)
}

/// Chiavi E2E di un backup: [len] byte da [off]. Aggiunge solo quelle delle conversazioni senza
/// chiave. Restituisce quante, -1 se il blocco non è leggibile o non si può salvare.
#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_e2eImport<'l>(
    env: JNIEnv<'l>,
    _c: JClass<'l>,
    data: JByteArray<'l>,
    off: jint,
    len: jint,
) -> jint {
    let all = Zeroizing::new(env.convert_byte_array(&data).unwrap_or_default());
    let (off, len) = (off.max(0) as usize, len.max(0) as usize);
    let Some(part) = all.get(off..off.saturating_add(len)) else { return -1 };
    let Some(other) = e2e::KeyRing::decode(part) else { return -1 };
    with_keys(-1, Save::Must, |r| Some(r.merge(other) as jint))
}

/// 0 = nessuna chiave, 1 = chiave e invio cifrato, 2 = chiave ma invio in chiaro.
#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_e2eStatus<'l>(mut env: JNIEnv<'l>, _c: JClass<'l>, thread: JString<'l>) -> jint {
    let t = jstr(&mut env, &thread);
    with_keys(0, Save::No, |k| Some(k.get(&t).map(|e| if e.send_encrypted { 1 } else { 2 }).unwrap_or(0)))
}

/// Genera una chiave nuova (casuale, 256 bit) e ne restituisce il codice. Non la salva.
#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_e2eGenerate(mut env: JNIEnv, _c: JClass) -> jstring {
    let code = guard(None, || e2e::new_key().map(|k| e2e::Entry::new("", k, 0, 0).code()));
    match code {
        Some(c) => out_str(&mut env, &c),
        None => std::ptr::null_mut(),
    }
}

/// Assegna una chiave (codice) a una conversazione. `created` = generata su questo telefono.
#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_e2eAssign<'l>(
    mut env: JNIEnv<'l>,
    _c: JClass<'l>,
    thread: JString<'l>,
    code: JString<'l>,
    created: jboolean,
) -> jboolean {
    let t = jstr(&mut env, &thread);
    let code = Zeroizing::new(jstr(&mut env, &code));
    jbool(with_keys(false, Save::Must, |k| {
        let key = e2e::parse_code(&code)?;
        k.set(e2e::Entry::new(&t, key, if created == JNI_TRUE { 0 } else { 1 }, now_s()));
        Some(true)
    }))
}

#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_e2eRemove<'l>(mut env: JNIEnv<'l>, _c: JClass<'l>, thread: JString<'l>) -> jboolean {
    let t = jstr(&mut env, &thread);
    jbool(with_keys(false, Save::Must, |k| {
        k.remove(&t);
        Some(true)
    }))
}

#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_e2eSetSendEncrypted<'l>(
    mut env: JNIEnv<'l>,
    _c: JClass<'l>,
    thread: JString<'l>,
    on: jboolean,
) -> jboolean {
    let t = jstr(&mut env, &thread);
    jbool(with_keys(false, Save::Must, |k| {
        k.get_mut(&t)?.send_encrypted = on == JNI_TRUE;
        Some(true)
    }))
}

/// Codice della chiave assegnata (per mostrarlo di nuovo), oppure null.
#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_e2eCode<'l>(mut env: JNIEnv<'l>, _c: JClass<'l>, thread: JString<'l>) -> jstring {
    let t = jstr(&mut env, &thread);
    match with_keys(None, Save::No, |k| Some(k.get(&t).map(|e| e.code()))) {
        Some(c) => out_str(&mut env, &c),
        None => std::ptr::null_mut(),
    }
}

/// Codice di verifica breve, da confrontare con l'altra persona.
#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_e2eFingerprint<'l>(mut env: JNIEnv<'l>, _c: JClass<'l>, thread: JString<'l>) -> jstring {
    let t = jstr(&mut env, &thread);
    match with_keys(None, Save::No, |k| Some(k.get(&t).map(|e| e.fingerprint()))) {
        Some(c) => out_str(&mut env, &c),
        None => std::ptr::null_mut(),
    }
}

/// Testo cifrato da inviare (null se la conversazione non ha una chiave).
#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_e2eEncrypt<'l>(
    mut env: JNIEnv<'l>,
    _c: JClass<'l>,
    thread: JString<'l>,
    text: JString<'l>,
) -> jstring {
    let t = jstr(&mut env, &thread);
    let text = Zeroizing::new(jstr(&mut env, &text));
    // si salva: il nonce inviato serve a riconoscere i nostri messaggi rimandati indietro
    match with_keys(None, Save::Try, |k| Some(k.get_mut(&t).and_then(|e| e.encrypt(&text, now_s())))) {
        Some(c) => out_str(&mut env, &c),
        None => std::ptr::null_mut(),
    }
}

/// Inverte il ruolo della chiave della chat (quando entrambi l'hanno inserita).
#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_e2eSwapRole<'l>(mut env: JNIEnv<'l>, _c: JClass<'l>, thread: JString<'l>) -> jboolean {
    let t = jstr(&mut env, &thread);
    jbool(with_keys(false, Save::Must, |k| Some(k.swap_role(&t))))
}

/// Azzera il controllo dell'ora di una chat (dopo SMS con la data sbagliata).
#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_e2eResetTime<'l>(mut env: JNIEnv<'l>, _c: JClass<'l>, thread: JString<'l>) -> jboolean {
    let t = jstr(&mut env, &thread);
    jbool(with_keys(false, Save::Must, |k| Some(k.reset_time(&t))))
}

/// Si può proporre il cambio di ruolo? (solo chi ha inserito la chiave e non ha ancora ricevuto nulla)
#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_e2eCanSwapRole<'l>(mut env: JNIEnv<'l>, _c: JClass<'l>, thread: JString<'l>) -> jboolean {
    let t = jstr(&mut env, &thread);
    jbool(with_keys(false, Save::No, |k| Some(k.can_swap_role(&t))))
}

/// Annulla il cambio di ruolo (finché non è arrivato un messaggio decifrato).
#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_e2eUndoSwapRole<'l>(mut env: JNIEnv<'l>, _c: JClass<'l>, thread: JString<'l>) -> jboolean {
    let t = jstr(&mut env, &thread);
    jbool(with_keys(false, Save::Must, |k| Some(k.undo_swap(&t))))
}

#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_e2eCanUndoSwapRole<'l>(mut env: JNIEnv<'l>, _c: JClass<'l>, thread: JString<'l>) -> jboolean {
    let t = jstr(&mut env, &thread);
    jbool(with_keys(false, Save::No, |k| Some(k.can_undo_swap(&t))))
}

fn status_text(r: Result<Zeroizing<String>, e2e::E2eError>) -> Zeroizing<String> {
    // primo carattere = esito: 0 decifrato, 1 chiave mancante o diversa, 2 ripetuto, 3 non valido,
    // 4 stesso ruolo (entrambi hanno inserito la chiave)
    Zeroizing::new(match r {
        Ok(t) => format!("0{}", t.as_str()),
        Err(e2e::E2eError::Replay) => "2".into(),
        Err(e2e::E2eError::Malformed | e2e::E2eError::NotEncrypted) => "3".into(),
        Err(e2e::E2eError::BadKey) => "1".into(),
        Err(e2e::E2eError::SameRole) => "4".into(),
    })
}

/// Decifra un SMS con la chiave della conversazione (e ne ricorda il nonce).
/// Esito nel primo carattere (vedi `status_text`).
#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_e2eDecrypt<'l>(
    mut env: JNIEnv<'l>,
    _c: JClass<'l>,
    thread: JString<'l>,
    sms: JString<'l>,
) -> jstring {
    let t = jstr(&mut env, &thread);
    let sms = jstr(&mut env, &sms);
    let r = with_keys(Zeroizing::new("1".to_string()), Save::Try, |k| {
        Some(match k.get_mut(&t) {
            Some(e) => status_text(e.decrypt_at(&sms, now_s()).map(|(p, _)| p)),
            None => Zeroizing::new("1".to_string()),
        })
    });
    out_str(&mut env, &r)
}

/// Decifratura a mano con un codice (controlla le ripetizioni; con `remember` assegna la chiave).
/// Esito nel primo carattere (vedi `status_text`).
#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_e2eDecryptManual<'l>(
    mut env: JNIEnv<'l>,
    _c: JClass<'l>,
    thread: JString<'l>,
    code: JString<'l>,
    sms: JString<'l>,
    remember: jboolean,
) -> jstring {
    let t = jstr(&mut env, &thread);
    let code = Zeroizing::new(jstr(&mut env, &code));
    let sms = jstr(&mut env, &sms);
    let r = with_keys(Zeroizing::new("3".to_string()), Save::Try, |k| {
        let key = Zeroizing::new(match e2e::parse_code(&code) {
            Some(k) => k,
            None => return Some(Zeroizing::new("3".to_string())),
        });
        Some(status_text(k.decrypt_manual(&t, *key, &sms, remember == JNI_TRUE, now_s())))
    });
    out_str(&mut env, &r)
}

/// Sostituisce testo e flag di un messaggio (SMS cifrato decifrato dopo l'arrivo).
#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_storeSetBody<'l>(
    mut env: JNIEnv<'l>,
    _c: JClass<'l>,
    id: jlong,
    body: JString<'l>,
    flags: jint,
) -> jboolean {
    let body = Zeroizing::new(jstr(&mut env, &body));
    jbool(with_store(false, |s| {
        let mut m = s.get(id as u64)?.clone();
        // il testo cifrato arrivato resta come "vista dell'operatore"
        if e2e::looks_encrypted(&m.body) {
            m.raw = m.body.clone();
        }
        m.body = body.to_string();
        // la stella resta: la mette e la toglie solo l'utente
        m.flags = (flags as u8 & !crate::store::FLAG_STAR) | (m.flags & crate::store::FLAG_STAR);
        s.replace(m).ok().map(|_| true)
    }))
}

/// Salva il testo cifrato originale di un SMS (vista "come lo vede l'operatore").
#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_storeSetRaw<'l>(
    mut env: JNIEnv<'l>,
    _c: JClass<'l>,
    id: jlong,
    raw: JString<'l>,
) -> jboolean {
    let raw = jstr(&mut env, &raw);
    jbool(with_store(false, |s| {
        let mut m = s.get(id as u64)?.clone();
        m.raw = raw;
        s.replace(m).ok().map(|_| true)
    }))
}
