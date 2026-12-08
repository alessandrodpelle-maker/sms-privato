//! Funzioni JNI esposte alla classe `org.smsprivato.NativeCore`.
//! Ogni ingresso intercetta i panic, così un errore in Rust non chiude l'app.
//!
//! Elenchi e messaggi tornano a Kotlin come un unico `byte[]` (interi little endian,
//! stringhe = lunghezza u32 + UTF-8): una sola copia attraverso JNI, nessun oggetto per campo.

use crate::store::{Folder, Message, Store, ThreadSummary, R, W};
use crate::{otp, phone, segments, spam};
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
        w.msg(m);
    }
    Zeroizing::new(w.0)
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
) -> jlong {
    let address = jstr(&mut env, &address);
    let body = Zeroizing::new(jstr(&mut env, &body));
    let cc = jstr(&mut env, &home_cc);
    with_store(-1, |s| {
        let m = Message {
            id: 0,
            thread: phone::thread_key(&address, &cc),
            address: address.clone(),
            body: body.to_string(),
            date_ms,
            folder: Folder::from_u8(folder as u8),
            read: read == JNI_TRUE,
            sub_id,
            status,
        };
        s.insert(m).ok().map(|id| id as jlong)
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
    jbool(with_store(false, |s| Some(s.set_status(id as u64, Folder::from_u8(folder as u8), status).is_ok())))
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

/// Tutti i messaggi, per il backup cifrato (che Kotlin protegge con la password dell'utente).
#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_storeExport(mut env: JNIEnv, _c: JClass) -> jbyteArray {
    let b = with_store(Zeroizing::new(Vec::new()), |s| Some(encode_messages(s.all())));
    out_bytes(&mut env, &b)
}

/// Importa messaggi esportati con `storeExport`, saltando i doppioni
/// (stessa conversazione, data, cartella e testo). Restituisce quanti nuovi, -1 se errore.
#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_storeImport<'l>(
    env: JNIEnv<'l>,
    _c: JClass<'l>,
    data: JByteArray<'l>,
) -> jint {
    let data = Zeroizing::new(env.convert_byte_array(&data).unwrap_or_default());
    with_store(-1, |s| {
        let mut r = R(&data);
        let n = r.u32()?;
        let mut incoming = Vec::with_capacity(n.min(1 << 20) as usize);
        for _ in 0..n {
            incoming.push(r.msg()?);
        }
        let mut seen: std::collections::HashSet<(String, i64, u8, String)> = s
            .all()
            .map(|m| (m.thread.clone(), m.date_ms, m.folder as u8, m.body.clone()))
            .collect();
        let mut added = 0;
        for m in incoming {
            if seen.insert((m.thread.clone(), m.date_ms, m.folder as u8, m.body.clone())) {
                s.insert(m).ok()?;
                added += 1;
            }
        }
        Some(added)
    })
}

#[no_mangle]
pub extern "system" fn Java_org_smsprivato_NativeCore_threadKey<'l>(
    mut env: JNIEnv<'l>,
    _c: JClass<'l>,
    address: JString<'l>,
    home_cc: JString<'l>,
) -> jstring {
    let (a, cc) = (jstr(&mut env, &address), jstr(&mut env, &home_cc));
    let k = guard(String::new(), || phone::thread_key(&a, &cc));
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
    let rules = spam::Rules {
        block_hidden: false,
        block_unknown: block_unknown == JNI_TRUE,
        block_foreign: block_foreign == JNI_TRUE,
        block_telemarketing: block_telemarketing == JNI_TRUE,
        home_cc: jstr(&mut env, &home_cc),
        block_list: spam::Rules::parse_list(&jstr(&mut env, &block_list)),
        allow_list: spam::Rules::parse_list(&jstr(&mut env, &allow_list)),
    };
    // I mittenti alfanumerici (banche, corrieri) non sono numeri: mai "esteri" o "nascosti".
    if number.chars().any(|c| c.is_alphabetic()) {
        return 0;
    }
    guard(0, || spam::verdict(&number, in_contacts == JNI_TRUE, false, &rules) as jint)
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
