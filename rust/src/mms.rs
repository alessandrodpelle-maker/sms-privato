//! Codifica e decodifica delle PDU MMS (OMA MMS Encapsulation 1.2, codifica binaria WSP).
//!
//! Solo il necessario per un'app di messaggistica: leggere la notifica di un MMS in arrivo
//! (m-notification-ind), il messaggio scaricato (m-retrieve-conf) e la conferma di invio
//! (m-send-conf); scrivere la richiesta di invio (m-send-req) e le risposte al gestore
//! (m-notifyresp-ind, m-acknowledge-ind). Il trasporto HTTP lo fa Android (`SmsManager`):
//! questa libreria non apre connessioni.
//!
//! Privacy: le risposte chiedono sempre "Report-Allowed: No", quindi il mittente non
//! riceve conferme di lettura/consegna generate da noi.

/// Tipo di PDU (X-Mms-Message-Type).
pub const SEND_REQ: u8 = 0x80;
pub const SEND_CONF: u8 = 0x81;
pub const NOTIFICATION_IND: u8 = 0x82;
pub const NOTIFYRESP_IND: u8 = 0x83;
pub const RETRIEVE_CONF: u8 = 0x84;
pub const ACKNOWLEDGE_IND: u8 = 0x85;
pub const DELIVERY_IND: u8 = 0x86;

/// X-Mms-Status nelle risposte.
pub const STATUS_RETRIEVED: u8 = 0x81;
pub const STATUS_DEFERRED: u8 = 0x83;

/// X-Mms-Response-Status di m-send-conf.
pub const RESPONSE_OK: u8 = 0x80;

const MMS_VERSION_1_2: u8 = 0x92;

// codici dei campi di intestazione (già con il bit alto)
const H_CC: u8 = 0x82;
const H_CONTENT_LOCATION: u8 = 0x83;
const H_CONTENT_TYPE: u8 = 0x84;
const H_DATE: u8 = 0x85;
const H_DELIVERY_REPORT: u8 = 0x86;
const H_EXPIRY: u8 = 0x88;
const H_FROM: u8 = 0x89;
const H_MESSAGE_CLASS: u8 = 0x8A;
const H_MESSAGE_ID: u8 = 0x8B;
const H_MESSAGE_TYPE: u8 = 0x8C;
const H_MMS_VERSION: u8 = 0x8D;
const H_MESSAGE_SIZE: u8 = 0x8E;
const H_READ_REPORT: u8 = 0x90;
const H_REPORT_ALLOWED: u8 = 0x91;
const H_RESPONSE_STATUS: u8 = 0x92;
const H_STATUS: u8 = 0x95;
const H_SUBJECT: u8 = 0x96;
const H_TO: u8 = 0x97;
const H_TRANSACTION_ID: u8 = 0x98;

const YES: u8 = 0x80;
const NO: u8 = 0x81;

const CHARSET_UTF8: u32 = 106;

/// Tipi di contenuto noti WSP (tabella 40 di WAP-230), solo quelli che si incontrano negli MMS.
const WELL_KNOWN_TYPES: &[(u8, &str)] = &[
    (0x00, "*/*"),
    (0x01, "text/*"),
    (0x02, "text/html"),
    (0x03, "text/plain"),
    (0x06, "text/x-vcalendar"),
    (0x07, "text/x-vcard"),
    (0x1C, "image/*"),
    (0x1D, "image/gif"),
    (0x1E, "image/jpeg"),
    (0x1F, "image/tiff"),
    (0x20, "image/png"),
    (0x21, "image/vnd.wap.wbmp"),
    (0x22, "application/vnd.wap.multipart.*"),
    (0x23, "application/vnd.wap.multipart.mixed"),
    (0x26, "application/vnd.wap.multipart.alternative"),
    (0x27, "application/xml"),
    (0x28, "text/xml"),
    (0x33, "application/vnd.wap.multipart.related"),
    (0x3E, "application/vnd.wap.mms-message"),
];

const MULTIPART_RELATED: u8 = 0x33;

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum MmsError {
    /// Dati finiti prima del previsto.
    Truncated,
    /// Struttura non valida o tipo di PDU inatteso.
    Invalid(&'static str),
}

pub type Result<T> = std::result::Result<T, MmsError>;

/// Notifica di un MMS da scaricare.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct Notification {
    pub transaction_id: String,
    pub content_location: String,
    pub from: String,
    pub subject: String,
    pub size: u64,
    /// Scadenza: secondi assoluti (epoch) se `expiry_relative` è falso, altrimenti secondi da ora.
    pub expiry: u64,
    pub expiry_relative: bool,
}

/// Una parte del messaggio (testo, immagine, SMIL...).
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct Part {
    pub content_type: String,
    pub name: String,
    pub content_id: String,
    pub content_location: String,
    /// MIBenum del set di caratteri (0 = non indicato).
    pub charset: u32,
    pub data: Vec<u8>,
}

impl Part {
    #[cfg(test)]
    fn text_utf8(s: &str) -> Part {
        Part { content_type: "text/plain".into(), charset: CHARSET_UTF8, data: s.as_bytes().to_vec(), ..Default::default() }
    }
    pub fn is_text(&self) -> bool {
        self.content_type.eq_ignore_ascii_case("text/plain")
    }
    pub fn is_smil(&self) -> bool {
        self.content_type.eq_ignore_ascii_case("application/smil")
    }
    /// Testo della parte decodificato secondo il charset (UTF-8 se non indicato).
    pub fn text(&self) -> String {
        decode_charset(&self.data, self.charset)
    }
}

/// MMS scaricato (o da inviare).
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct Retrieved {
    pub transaction_id: String,
    pub message_id: String,
    pub from: String,
    pub to: Vec<String>,
    pub cc: Vec<String>,
    pub subject: String,
    /// Secondi dall'epoch (0 = non indicato).
    pub date: u64,
    pub parts: Vec<Part>,
}

impl Retrieved {
    /// Testo complessivo del messaggio (le parti di testo unite, senza SMIL).
    pub fn text(&self) -> String {
        let texts: Vec<String> = self
            .parts
            .iter()
            .filter(|p| p.is_text())
            .map(|p| p.text().trim().to_string())
            .filter(|t| !t.is_empty())
            .collect();
        texts.join("\n")
    }
}

/// Conferma di invio dal centro MMS.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct SendConf {
    pub response_status: u8,
    pub message_id: String,
}

impl SendConf {
    pub fn ok(&self) -> bool {
        self.response_status == RESPONSE_OK
    }
}

// ---------------------------------------------------------------- lettura

struct Rd<'a> {
    b: &'a [u8],
    p: usize,
}

impl<'a> Rd<'a> {
    fn new(b: &'a [u8]) -> Self {
        Rd { b, p: 0 }
    }
    fn done(&self) -> bool {
        self.p >= self.b.len()
    }
    fn peek(&self) -> Result<u8> {
        self.b.get(self.p).copied().ok_or(MmsError::Truncated)
    }
    fn byte(&mut self) -> Result<u8> {
        let v = self.peek()?;
        self.p += 1;
        Ok(v)
    }
    fn take(&mut self, n: usize) -> Result<&'a [u8]> {
        let end = self.p.checked_add(n).ok_or(MmsError::Truncated)?;
        let s = self.b.get(self.p..end).ok_or(MmsError::Truncated)?;
        self.p = end;
        Ok(s)
    }
    fn uintvar(&mut self) -> Result<u64> {
        let mut v: u64 = 0;
        for _ in 0..5 {
            let c = self.byte()?;
            v = (v << 7) | u64::from(c & 0x7F);
            if c & 0x80 == 0 {
                return Ok(v);
            }
        }
        Err(MmsError::Invalid("uintvar troppo lungo"))
    }
    /// Value-length: 0..=30 in un byte, oppure 31 seguito da uintvar.
    fn value_length(&mut self) -> Result<usize> {
        let c = self.byte()?;
        match c {
            0..=30 => Ok(c as usize),
            31 => Ok(self.uintvar()? as usize),
            _ => Err(MmsError::Invalid("value-length")),
        }
    }
    /// Text-string terminata da NUL (con eventuale quote 0x7F o 0x22 iniziale).
    fn text(&mut self) -> Result<&'a [u8]> {
        if matches!(self.peek()?, 0x7F | 0x22) {
            self.p += 1;
        }
        let rest = &self.b[self.p..];
        let n = rest.iter().position(|&c| c == 0).ok_or(MmsError::Truncated)?;
        self.p += n + 1;
        Ok(&rest[..n])
    }
    fn text_string(&mut self) -> Result<String> {
        Ok(String::from_utf8_lossy(self.text()?).into_owned())
    }
    /// Long-integer: short-length (≤30) + byte big-endian.
    fn long_int(&mut self) -> Result<u64> {
        let n = self.byte()? as usize;
        if n > 8 {
            return Err(MmsError::Invalid("long-integer"));
        }
        Ok(self.take(n)?.iter().fold(0u64, |a, &c| (a << 8) | u64::from(c)))
    }
    /// Integer-value: short-integer (bit alto) o long-integer.
    fn integer(&mut self) -> Result<u64> {
        let c = self.peek()?;
        if c & 0x80 != 0 {
            self.p += 1;
            Ok(u64::from(c & 0x7F))
        } else {
            self.long_int()
        }
    }
    /// Encoded-string-value: text-string, oppure value-length + charset + text-string.
    fn encoded_string(&mut self) -> Result<String> {
        let c = self.peek()?;
        if c <= 31 {
            let len = self.value_length()?;
            let end = self.p + len;
            let charset = self.integer()? as u32;
            let raw = self.text()?;
            self.p = self.p.max(end.min(self.b.len()));
            Ok(decode_charset(raw, charset))
        } else {
            Ok(String::from_utf8_lossy(self.text()?).into_owned())
        }
    }
    /// Salta il valore di un'intestazione qualsiasi.
    fn skip_value(&mut self) -> Result<()> {
        let c = self.peek()?;
        match c {
            0..=31 => {
                let n = self.value_length()?;
                self.take(n)?;
            }
            32..=127 => {
                self.text()?;
            }
            _ => self.p += 1,
        }
        Ok(())
    }
}

fn decode_charset(raw: &[u8], charset: u32) -> String {
    match charset {
        // UCS-2 / UTF-16 big-endian (con eventuale BOM)
        1000 | 1013 | 1015 => {
            let mut b = raw;
            let mut le = false;
            if b.len() >= 2 && b[0] == 0xFF && b[1] == 0xFE {
                le = true;
                b = &b[2..];
            } else if b.len() >= 2 && b[0] == 0xFE && b[1] == 0xFF {
                b = &b[2..];
            }
            let units: Vec<u16> = (0..b.len() / 2)
                .map(|i| {
                    let pair = [b[2 * i], b[2 * i + 1]];
                    if le { u16::from_le_bytes(pair) } else { u16::from_be_bytes(pair) }
                })
                .collect();
            String::from_utf16_lossy(&units)
        }
        // ISO-8859-1: ogni byte è il code point
        4 => raw.iter().map(|&c| c as char).collect(),
        _ => String::from_utf8_lossy(raw).into_owned(),
    }
}

/// Toglie il suffisso "/TYPE=PLMN" (o IPv4...) dagli indirizzi MMS.
pub fn clean_address(a: &str) -> String {
    let a = a.trim();
    match a.find("/TYPE=").or_else(|| a.find("/type=")) {
        Some(i) => a[..i].to_string(),
        None => a.to_string(),
    }
}

fn well_known_type(code: u8) -> String {
    WELL_KNOWN_TYPES
        .iter()
        .find(|(c, _)| *c == code)
        .map(|(_, t)| t.to_string())
        .unwrap_or_else(|| "application/octet-stream".into())
}

/// Content-Type con i parametri che ci interessano.
#[derive(Default)]
struct ContentType {
    media: String,
    code: Option<u8>,
    charset: u32,
    name: String,
}

fn read_content_type(r: &mut Rd) -> Result<ContentType> {
    let c = r.peek()?;
    if c & 0x80 != 0 {
        r.p += 1;
        let code = c & 0x7F;
        return Ok(ContentType { media: well_known_type(code), code: Some(code), ..Default::default() });
    }
    if c > 31 {
        return Ok(ContentType { media: r.text_string()?, ..Default::default() });
    }
    // forma generale: value-length, tipo, parametri
    let len = r.value_length()?;
    let end = r.p.checked_add(len).filter(|&e| e <= r.b.len()).ok_or(MmsError::Truncated)?;
    let mut ct = ContentType::default();
    let t = r.peek()?;
    if t & 0x80 != 0 {
        r.p += 1;
        ct.code = Some(t & 0x7F);
        ct.media = well_known_type(t & 0x7F);
    } else if t <= 31 {
        // integer lungo: tipo registrato non in tabella
        r.long_int()?;
        ct.media = "application/octet-stream".into();
    } else {
        ct.media = r.text_string()?;
    }
    while r.p < end {
        let k = r.peek()?;
        if k & 0x80 != 0 {
            r.p += 1;
            match k & 0x7F {
                // Charset
                0x01 => {
                    let v = r.peek()?;
                    if v > 31 && v < 0x80 {
                        r.text()?; // "*" o nome testuale: lasciamo UTF-8
                    } else {
                        ct.charset = r.integer()? as u32;
                    }
                }
                // Name (1.1) e Name (1.4), Filename (1.1) e (1.4)
                0x05 | 0x17 | 0x06 | 0x18 => {
                    let v = r.text_string()?;
                    if ct.name.is_empty() {
                        ct.name = v;
                    }
                }
                // Type (multipart related), Start, Start-info e simili: testo o intero
                _ => r.skip_value()?,
            }
        } else if k > 31 {
            // parametro testuale: nome = valore
            let key = r.text_string()?.to_ascii_lowercase();
            let v = r.text_string()?;
            if (key == "name" || key == "filename") && ct.name.is_empty() {
                ct.name = v;
            } else if key == "charset" && v.eq_ignore_ascii_case("utf-8") {
                ct.charset = CHARSET_UTF8;
            }
        } else {
            // intero lungo come parametro sconosciuto: si salta il resto
            break;
        }
    }
    r.p = end;
    Ok(ct)
}

/// Legge le intestazioni MMS e chiama `f` per ogni campo noto; si ferma dopo Content-Type
/// (che precede il corpo) e restituisce il Content-Type, se presente.
fn read_headers(r: &mut Rd, mut f: impl FnMut(u8, &mut Rd) -> Result<bool>) -> Result<Option<ContentType>> {
    while !r.done() {
        let h = r.peek()?;
        if h & 0x80 == 0 {
            // intestazione testuale: nome e valore
            r.text()?;
            r.text()?;
            continue;
        }
        r.p += 1;
        if h == H_CONTENT_TYPE {
            return Ok(Some(read_content_type(r)?));
        }
        if !f(h, r)? {
            r.skip_value()?;
        }
    }
    Ok(None)
}

fn read_from(r: &mut Rd) -> Result<String> {
    let len = r.value_length()?;
    let end = r.p + len;
    let token = r.byte()?;
    let v = if token == 0x80 { r.encoded_string()? } else { String::new() };
    r.p = end.min(r.b.len()).max(r.p);
    Ok(clean_address(&v))
}

/// Tipo della PDU (primo campo, sempre X-Mms-Message-Type).
pub fn message_type(pdu: &[u8]) -> Option<u8> {
    (pdu.len() >= 2 && pdu[0] == H_MESSAGE_TYPE).then(|| pdu[1])
}

pub fn parse_notification(pdu: &[u8]) -> Result<Notification> {
    if message_type(pdu) != Some(NOTIFICATION_IND) {
        return Err(MmsError::Invalid("non è una notifica MMS"));
    }
    let mut n = Notification::default();
    let mut r = Rd::new(pdu);
    read_headers(&mut r, |h, r| {
        match h {
            H_TRANSACTION_ID => n.transaction_id = r.text_string()?,
            H_CONTENT_LOCATION => n.content_location = r.text_string()?,
            H_FROM => n.from = read_from(r)?,
            H_SUBJECT => n.subject = r.encoded_string()?,
            H_MESSAGE_SIZE => n.size = r.long_int()?,
            H_EXPIRY => {
                let len = r.value_length()?;
                let end = r.p + len;
                let token = r.byte()?;
                n.expiry = r.long_int()?;
                n.expiry_relative = token == 0x81;
                r.p = end.min(r.b.len()).max(r.p);
            }
            _ => return Ok(false),
        }
        Ok(true)
    })?;
    if n.content_location.is_empty() {
        return Err(MmsError::Invalid("notifica senza indirizzo di scaricamento"));
    }
    Ok(n)
}

pub fn parse_retrieve(pdu: &[u8]) -> Result<Retrieved> {
    if !matches!(message_type(pdu), Some(RETRIEVE_CONF) | Some(SEND_REQ)) {
        return Err(MmsError::Invalid("non è un MMS scaricato"));
    }
    let mut m = Retrieved::default();
    let mut r = Rd::new(pdu);
    let ct = read_headers(&mut r, |h, r| {
        match h {
            H_TRANSACTION_ID => m.transaction_id = r.text_string()?,
            H_MESSAGE_ID => m.message_id = r.text_string()?,
            H_FROM => m.from = read_from(r)?,
            H_TO => m.to.push(clean_address(&r.encoded_string()?)),
            H_CC => m.cc.push(clean_address(&r.encoded_string()?)),
            H_SUBJECT => m.subject = r.encoded_string()?,
            H_DATE => m.date = r.long_int()?,
            _ => return Ok(false),
        }
        Ok(true)
    })?
    .ok_or(MmsError::Invalid("MMS senza contenuto"))?;

    let multipart = ct.media.starts_with("application/vnd.wap.multipart")
        || ct.code.is_some_and(|c| (0x22..=0x26).contains(&c) || c == MULTIPART_RELATED);
    if multipart {
        m.parts = read_multipart(&mut r)?;
    } else {
        // corpo singolo (raro): una sola parte
        m.parts.push(Part {
            content_type: ct.media,
            name: ct.name,
            charset: ct.charset,
            data: r.b[r.p..].to_vec(),
            ..Default::default()
        });
    }
    Ok(m)
}

fn read_multipart(r: &mut Rd) -> Result<Vec<Part>> {
    let n = r.uintvar()?;
    if n > 256 {
        return Err(MmsError::Invalid("troppe parti"));
    }
    let mut parts = Vec::with_capacity(n as usize);
    for _ in 0..n {
        let hlen = r.uintvar()? as usize;
        let dlen = r.uintvar()? as usize;
        let headers = r.take(hlen)?;
        let data = r.take(dlen)?;
        let mut h = Rd::new(headers);
        let ct = read_content_type(&mut h)?;
        let mut part = Part {
            content_type: ct.media.to_ascii_lowercase(),
            name: ct.name,
            charset: ct.charset,
            data: data.to_vec(),
            ..Default::default()
        };
        while !h.done() {
            let k = h.peek()?;
            if k & 0x80 != 0 {
                h.p += 1;
                match k {
                    // Content-Location (WSP 0x0E)
                    0x8E => part.content_location = h.text_string()?,
                    // Content-ID (WSP 0x40)
                    0xC0 => part.content_id = h.text_string()?,
                    _ => h.skip_value()?,
                }
            } else if k > 31 {
                let key = h.text_string()?.to_ascii_lowercase();
                let v = h.text_string()?;
                match key.as_str() {
                    "content-location" => part.content_location = v,
                    "content-id" => part.content_id = v,
                    _ => {}
                }
            } else {
                break;
            }
        }
        if part.name.is_empty() {
            part.name = part.content_location.clone();
        }
        parts.push(part);
    }
    Ok(parts)
}

pub fn parse_send_conf(pdu: &[u8]) -> Result<SendConf> {
    if message_type(pdu) != Some(SEND_CONF) {
        return Err(MmsError::Invalid("non è una conferma di invio"));
    }
    let mut c = SendConf { response_status: 0, message_id: String::new() };
    let mut r = Rd::new(pdu);
    read_headers(&mut r, |h, r| {
        match h {
            H_RESPONSE_STATUS => c.response_status = r.byte()?,
            H_MESSAGE_ID => c.message_id = r.text_string()?,
            _ => return Ok(false),
        }
        Ok(true)
    })?;
    Ok(c)
}

/// Partecipanti della conversazione di un MMS ricevuto: il mittente più gli altri
/// destinatari (To e Cc), escluso il nostro numero. Se il nostro numero non è noto e c'è
/// un solo destinatario, quello siamo noi: conversazione a due.
pub fn participants(m: &Retrieved, my_number: &str, cc: &str) -> Vec<String> {
    let me = (!my_number.trim().is_empty()).then(|| crate::phone::thread_key(my_number, cc));
    let from_key = crate::phone::thread_key(&m.from, cc);
    let others: Vec<&String> = m.to.iter().chain(m.cc.iter()).collect();
    let mut out = vec![m.from.clone()];
    let mut seen = vec![from_key];
    if me.is_none() && others.len() <= 1 {
        return out;
    }
    for a in others {
        let k = crate::phone::thread_key(a, cc);
        if Some(&k) == me.as_ref() || seen.contains(&k) || a.trim().is_empty() {
            continue;
        }
        seen.push(k);
        out.push(a.clone());
    }
    out
}

// ---------------------------------------------------------------- scrittura

struct Wr(Vec<u8>);

impl Wr {
    fn byte(&mut self, b: u8) -> &mut Self {
        self.0.push(b);
        self
    }
    fn bytes(&mut self, b: &[u8]) -> &mut Self {
        self.0.extend_from_slice(b);
        self
    }
    fn uintvar(&mut self, mut v: u64) -> &mut Self {
        let mut tmp = [0u8; 10];
        let mut i = tmp.len();
        loop {
            i -= 1;
            tmp[i] = (v & 0x7F) as u8 | if i == tmp.len() - 1 { 0 } else { 0x80 };
            v >>= 7;
            if v == 0 {
                break;
            }
        }
        self.bytes(&tmp[i..])
    }
    fn value_length(&mut self, n: usize) -> &mut Self {
        if n <= 30 {
            self.byte(n as u8)
        } else {
            self.byte(31).uintvar(n as u64)
        }
    }
    /// Text-string: senza NUL interni, con quote se inizia con un byte alto.
    fn text(&mut self, s: &str) -> &mut Self {
        let clean: Vec<u8> = s.bytes().filter(|&c| c != 0).collect();
        if clean.first().is_some_and(|&c| c >= 0x80) {
            self.byte(0x7F);
        }
        self.bytes(&clean).byte(0)
    }
    #[cfg(test)]
    fn long_int(&mut self, v: u64) -> &mut Self {
        let b = v.to_be_bytes();
        let skip = b.iter().position(|&c| c != 0).unwrap_or(7);
        self.byte((8 - skip) as u8).bytes(&b[skip..])
    }
    /// Encoded-string in UTF-8 (solo se serve: l'ASCII va come testo semplice).
    fn encoded_string(&mut self, s: &str) -> &mut Self {
        if s.is_ascii() {
            return self.text(s);
        }
        let mut inner = Wr(Vec::new());
        inner.byte(0x80 | CHARSET_UTF8 as u8).text(s);
        let inner = inner.0;
        self.value_length(inner.len()).bytes(&inner)
    }
}

/// Indirizzo nel formato MMS: i numeri hanno il suffisso "/TYPE=PLMN".
fn mms_address(a: &str) -> String {
    let a = clean_address(a);
    if a.contains('@') {
        a
    } else {
        let digits: String = a.chars().filter(|c| c.is_ascii_digit() || *c == '+').collect();
        format!("{digits}/TYPE=PLMN")
    }
}

/// Crea un m-send-req multipart/related con presentazione SMIL generata.
/// `parts` contiene testo e allegati; content-id e nomi mancanti vengono assegnati.
pub fn encode_send_req(
    transaction_id: &str,
    to: &[String],
    subject: &str,
    delivery_report: bool,
    parts: &[Part],
) -> Vec<u8> {
    let mut w = Wr(Vec::with_capacity(parts.iter().map(|p| p.data.len()).sum::<usize>() + 512));
    w.byte(H_MESSAGE_TYPE).byte(SEND_REQ);
    w.byte(H_TRANSACTION_ID).text(transaction_id);
    w.byte(H_MMS_VERSION).byte(MMS_VERSION_1_2);
    // From: lo inserisce il centro MMS (insert-address-token)
    w.byte(H_FROM).byte(1).byte(0x81);
    for a in to {
        w.byte(H_TO).encoded_string(&mms_address(a));
    }
    if !subject.is_empty() {
        w.byte(H_SUBJECT).encoded_string(subject);
    }
    w.byte(H_MESSAGE_CLASS).byte(0x80); // personal
    w.byte(H_DELIVERY_REPORT).byte(if delivery_report { YES } else { NO });
    w.byte(H_READ_REPORT).byte(NO);

    // nomi e id univoci per le parti
    let mut named: Vec<Part> = Vec::with_capacity(parts.len());
    for (i, p) in parts.iter().enumerate() {
        let mut p = p.clone();
        if p.name.is_empty() {
            p.name = default_name(&p.content_type, i);
        }
        p.name = p.name.replace(['"', '<', '>', '/', '\\'], "_");
        if p.content_id.is_empty() {
            p.content_id = format!("<{}>", p.name);
        }
        if p.content_location.is_empty() {
            p.content_location = p.name.clone();
        }
        named.push(p);
    }
    let smil = Part {
        content_type: "application/smil".into(),
        name: "smil.xml".into(),
        content_id: "<smil>".into(),
        content_location: "smil.xml".into(),
        charset: CHARSET_UTF8,
        data: build_smil(&named).into_bytes(),
    };

    // Content-Type: multipart/related; type="application/smil"; start="<smil>"
    let mut ct = Wr(Vec::new());
    ct.byte(0x80 | MULTIPART_RELATED);
    ct.byte(0x8A).text("<smil>"); // Start
    ct.byte(0x89).text("application/smil"); // Type
    w.byte(H_CONTENT_TYPE).value_length(ct.0.len()).bytes(&ct.0);

    w.uintvar(named.len() as u64 + 1);
    for p in std::iter::once(&smil).chain(named.iter()) {
        let mut h = Wr(Vec::new());
        let mut ctp = Wr(Vec::new());
        match WELL_KNOWN_TYPES.iter().find(|(_, t)| t.eq_ignore_ascii_case(&p.content_type)) {
            Some((code, _)) => ctp.byte(0x80 | code),
            None => ctp.text(&p.content_type),
        };
        if p.content_type.starts_with("text/") || p.is_smil() {
            ctp.byte(0x81).byte(0x80 | CHARSET_UTF8 as u8);
        }
        ctp.byte(0x85).text(&p.name); // Name
        h.value_length(ctp.0.len()).bytes(&ctp.0);
        h.byte(0xC0).byte(0x22).bytes(p.content_id.as_bytes()).byte(0); // Content-ID (quoted)
        h.byte(0x8E).text(&p.content_location); // Content-Location
        w.uintvar(h.0.len() as u64).uintvar(p.data.len() as u64).bytes(&h.0).bytes(&p.data);
    }
    w.0
}

fn default_name(mime: &str, i: usize) -> String {
    let ext = match mime {
        "text/plain" => "txt",
        "image/jpeg" => "jpg",
        "image/png" => "png",
        "image/gif" => "gif",
        "image/webp" => "webp",
        "video/mp4" => "mp4",
        "video/3gpp" => "3gp",
        "video/webm" => "webm",
        "audio/amr" => "amr",
        "audio/mp4" | "audio/aac" | "audio/x-m4a" => "m4a",
        "audio/mpeg" => "mp3",
        "audio/ogg" => "ogg",
        "audio/3gpp" => "3gp",
        "text/x-vcard" => "vcf",
        _ => "bin",
    };
    let kind = match mime.split('/').next().unwrap_or("") {
        "text" => "text",
        "image" => "image",
        "video" => "video",
        "audio" => "audio",
        _ => "part",
    };
    format!("{kind}_{i}.{ext}")
}

fn build_smil(parts: &[Part]) -> String {
    let mut body = String::new();
    for p in parts {
        let src = xml_escape(&p.content_location);
        let el = if p.content_type.starts_with("image/") {
            format!("<img src=\"{src}\" region=\"Image\"/>")
        } else if p.content_type.starts_with("text/") {
            format!("<text src=\"{src}\" region=\"Text\"/>")
        } else if p.content_type.starts_with("video/") {
            format!("<video src=\"{src}\" region=\"Image\"/>")
        } else if p.content_type.starts_with("audio/") {
            format!("<audio src=\"{src}\"/>")
        } else {
            format!("<ref src=\"{src}\"/>")
        };
        body.push_str("<par dur=\"5000ms\">");
        body.push_str(&el);
        body.push_str("</par>");
    }
    format!(
        "<smil><head><layout><root-layout/>\
         <region id=\"Image\" fit=\"meet\" top=\"0\" left=\"0\" height=\"80%\" width=\"100%\"/>\
         <region id=\"Text\" top=\"80%\" left=\"0\" height=\"20%\" width=\"100%\"/>\
         </layout></head><body>{body}</body></smil>"
    )
}

fn xml_escape(s: &str) -> String {
    s.replace('&', "&amp;").replace('<', "&lt;").replace('>', "&gt;").replace('"', "&quot;")
}

/// Risposta alla notifica (dopo lo scaricamento o per rimandarlo).
pub fn encode_notify_resp(transaction_id: &str, status: u8) -> Vec<u8> {
    let mut w = Wr(Vec::with_capacity(64));
    w.byte(H_MESSAGE_TYPE).byte(NOTIFYRESP_IND);
    w.byte(H_TRANSACTION_ID).text(transaction_id);
    w.byte(H_MMS_VERSION).byte(MMS_VERSION_1_2);
    w.byte(H_STATUS).byte(status);
    w.byte(H_REPORT_ALLOWED).byte(NO);
    w.0
}

/// Conferma di ricezione di un m-retrieve-conf.
pub fn encode_acknowledge(transaction_id: &str) -> Vec<u8> {
    let mut w = Wr(Vec::with_capacity(64));
    w.byte(H_MESSAGE_TYPE).byte(ACKNOWLEDGE_IND);
    w.byte(H_TRANSACTION_ID).text(transaction_id);
    w.byte(H_MMS_VERSION).byte(MMS_VERSION_1_2);
    w.byte(H_REPORT_ALLOWED).byte(NO);
    w.0
}

#[cfg(test)]
mod tests {
    use super::*;

    fn notification_pdu() -> Vec<u8> {
        let mut w = Wr(Vec::new());
        w.byte(H_MESSAGE_TYPE).byte(NOTIFICATION_IND);
        w.byte(H_TRANSACTION_ID).text("T123");
        w.byte(H_MMS_VERSION).byte(0x92);
        // From: value-length, address-present, testo
        let addr = b"+393331234567/TYPE=PLMN\0";
        w.byte(H_FROM).byte((addr.len() + 1) as u8).byte(0x80).bytes(addr);
        w.byte(H_SUBJECT).encoded_string("Città");
        w.byte(H_MESSAGE_CLASS).byte(0x80);
        w.byte(H_MESSAGE_SIZE).long_int(54321);
        w.byte(H_EXPIRY).byte(4).byte(0x81).long_int(604800);
        w.byte(H_CONTENT_LOCATION).text("http://mms.example/abc?x=1");
        w.0
    }

    #[test]
    fn legge_notifica() {
        let n = parse_notification(&notification_pdu()).unwrap();
        assert_eq!(n.transaction_id, "T123");
        assert_eq!(n.from, "+393331234567");
        assert_eq!(n.subject, "Città");
        assert_eq!(n.size, 54321);
        assert_eq!(n.expiry, 604800);
        assert!(n.expiry_relative);
        assert_eq!(n.content_location, "http://mms.example/abc?x=1");
    }

    #[test]
    fn invio_e_rilettura() {
        let parts = vec![
            Part { content_type: "image/jpeg".into(), data: vec![0xFF, 0xD8, 1, 2, 3, 0, 0xFF, 0xD9], ..Default::default() },
            Part { content_type: "text/plain".into(), charset: CHARSET_UTF8, data: "Ciao è così".as_bytes().to_vec(), ..Default::default() },
        ];
        let to = vec!["+39 333 1234567".to_string(), "+393401112222".to_string()];
        let pdu = encode_send_req("tx1", &to, "Oggetto è", false, &parts);
        assert_eq!(message_type(&pdu), Some(SEND_REQ));
        let m = parse_retrieve(&pdu).unwrap();
        assert_eq!(m.transaction_id, "tx1");
        assert_eq!(m.to, vec!["+393331234567", "+393401112222"]);
        assert_eq!(m.subject, "Oggetto è");
        assert_eq!(m.parts.len(), 3);
        assert!(m.parts[0].is_smil());
        assert_eq!(m.parts[1].content_type, "image/jpeg");
        assert_eq!(m.parts[1].data, parts[0].data);
        assert_eq!(m.parts[1].name, "image_0.jpg");
        assert_eq!(m.parts[1].content_id, "<image_0.jpg>");
        assert_eq!(m.text(), "Ciao è così");
        let smil = m.parts[0].text();
        assert!(smil.contains("src=\"image_0.jpg\"") && smil.contains("src=\"text_1.txt\""));
    }

    #[test]
    fn piu_foto_video_e_audio() {
        let parts = vec![
            Part { content_type: "image/jpeg".into(), data: vec![1; 300], ..Default::default() },
            Part { content_type: "image/jpeg".into(), data: vec![2; 300], ..Default::default() },
            Part { content_type: "video/mp4".into(), data: vec![3; 5000], ..Default::default() },
            Part { content_type: "audio/mp4".into(), name: "voce.m4a".into(), data: vec![4; 2000], ..Default::default() },
            Part { content_type: "text/plain".into(), charset: CHARSET_UTF8, data: b"ok".to_vec(), ..Default::default() },
        ];
        let pdu = encode_send_req("t", &["+391".into(), "+392".into()], "", false, &parts);
        let m = parse_retrieve(&pdu).unwrap();
        assert_eq!(m.parts.len(), 6);
        let types: Vec<&str> = m.parts[1..].iter().map(|p| p.content_type.as_str()).collect();
        assert_eq!(types, ["image/jpeg", "image/jpeg", "video/mp4", "audio/mp4", "text/plain"]);
        assert_eq!(m.parts[3].name, "video_2.mp4");
        assert_eq!(m.parts[4].name, "voce.m4a");
        for (a, b) in m.parts[1..].iter().zip(&parts) {
            assert_eq!(a.data, b.data);
        }
        let smil = m.parts[0].text();
        assert!(smil.contains("<video src=\"video_2.mp4\"") && smil.contains("<audio src=\"voce.m4a\""));
    }

    #[test]
    fn parti_grandi_e_uintvar() {
        let big = vec![7u8; 300_000];
        let pdu = encode_send_req("t", &["123".into()], "", true, &[Part {
            content_type: "image/png".into(),
            name: "foto.png".into(),
            data: big.clone(),
            ..Default::default()
        }]);
        let m = parse_retrieve(&pdu).unwrap();
        assert_eq!(m.parts[1].data.len(), big.len());
        assert_eq!(m.parts[1].name, "foto.png");
        let mut w = Wr(Vec::new());
        w.uintvar(0).uintvar(127).uintvar(128).uintvar(300_000);
        let mut r = Rd::new(&w.0);
        assert_eq!([r.uintvar().unwrap(), r.uintvar().unwrap(), r.uintvar().unwrap(), r.uintvar().unwrap()], [0, 127, 128, 300_000]);
    }

    #[test]
    fn partecipanti() {
        let m = Retrieved {
            from: "+393331111111".into(),
            to: vec!["+393402222222".into(), "+393503333333".into()],
            ..Default::default()
        };
        assert_eq!(participants(&m, "340 2222222", "39"), vec!["+393331111111", "+393503333333"]);
        assert_eq!(participants(&m, "", "39").len(), 3);
        let solo = Retrieved { from: "+393331111111".into(), to: vec!["+393402222222".into()], ..Default::default() };
        assert_eq!(participants(&solo, "", "39"), vec!["+393331111111"]);
    }

    /// MMS come lo manda un centro MMS reale: intestazioni in ordine tipico, campi
    /// sconosciuti, Content-Type con parametri, SMIL, parti con charset numerico.
    #[test]
    fn mms_reale_di_un_gestore() {
        let mut p: Vec<u8> = vec![0x8C, 0x84, 0x98];
        p.extend_from_slice(b"0123456789ab\0");
        p.extend_from_slice(&[0x8D, 0x90]); // versione 1.0
        p.extend_from_slice(&[0x85, 0x04, 0x67, 0x5A, 0x1B, 0x20]); // Date
        p.extend_from_slice(&[0x89, 0x18, 0x80]);
        p.extend_from_slice(b"+393331234567/TYPE=PLMN\0");
        p.push(0x97);
        p.extend_from_slice(b"+393409876543/TYPE=PLMN\0");
        p.push(0x82); // Cc
        p.extend_from_slice(b"+393501112222/TYPE=PLMN\0");
        // Subject in UTF-8: value-length, charset 0xEA, testo
        let subj = "Città 🎉".as_bytes();
        p.push(0x96);
        p.push((subj.len() + 2) as u8);
        p.push(0xEA);
        p.extend_from_slice(subj);
        p.push(0);
        p.extend_from_slice(&[0x8A, 0x80, 0x8F, 0x81, 0x86, 0x81, 0x90, 0x81]);
        p.extend_from_slice(&[0xA1, 0x81]); // intestazione ignota a un byte
        p.extend_from_slice(b"X-Carrier-Info\0abc\0"); // intestazione testuale
        // Content-Type: multipart.related; type="application/smil"; start="<0000>"
        let mut ct = vec![0xB3, 0x89];
        ct.extend_from_slice(b"application/smil\0");
        ct.push(0x8A);
        ct.extend_from_slice(b"<0000>\0");
        p.push(0x84);
        p.push(ct.len() as u8);
        p.extend_from_slice(&ct);
        p.push(3); // tre parti
        let smil = b"<smil><body><par><img src=\"IMG_1.jpg\"/><text src=\"text_0.txt\"/></par></body></smil>";
        let part = |p: &mut Vec<u8>, headers: &[u8], data: &[u8]| {
            p.push(headers.len() as u8);
            let mut w = Wr(Vec::new());
            w.uintvar(data.len() as u64);
            p.extend_from_slice(&w.0);
            p.extend_from_slice(headers);
            p.extend_from_slice(data);
        };
        // tipo testuale con charset: value-length, testo, parametro
        let mut ctv = b"application/smil\0".to_vec();
        ctv.extend_from_slice(&[0x81, 0xEA]);
        let mut h = vec![ctv.len() as u8];
        h.extend_from_slice(&ctv);
        h.extend_from_slice(&[0xC0, 0x22]);
        h.extend_from_slice(b"<0000>\0");
        h.push(0x8E);
        h.extend_from_slice(b"smil.xml\0");
        part(&mut p, &h, smil);
        // immagine con tipo ben noto e nome
        let mut h = vec![0x0C, 0x9E, 0x85];
        h.extend_from_slice(b"IMG_1.jpg\0");
        h.extend_from_slice(&[0xC0, 0x22]);
        h.extend_from_slice(b"<IMG_1>\0");
        let jpeg: Vec<u8> = (0..200u8).collect();
        part(&mut p, &h, &jpeg);
        // testo in ISO-8859-1 (charset 4): "perché"
        let mut h = vec![0x03, 0x83, 0x81, 0x84];
        h.push(0x8E);
        h.extend_from_slice(b"text_0.txt\0");
        part(&mut p, &h, b"perch\xE9");

        let m = parse_retrieve(&p).unwrap();
        assert_eq!(m.transaction_id, "0123456789ab");
        assert_eq!(m.date, 0x675A1B20);
        assert_eq!(m.from, "+393331234567");
        assert_eq!(m.to, vec!["+393409876543"]);
        assert_eq!(m.cc, vec!["+393501112222"]);
        assert_eq!(m.subject, "Città 🎉");
        assert_eq!(m.parts.len(), 3);
        assert!(m.parts[0].is_smil());
        assert_eq!(m.parts[0].content_id, "<0000>");
        assert_eq!(m.parts[1].content_type, "image/jpeg");
        assert_eq!(m.parts[1].name, "IMG_1.jpg");
        assert_eq!(m.parts[1].content_id, "<IMG_1>");
        assert_eq!(m.parts[1].data, jpeg);
        assert_eq!(m.parts[2].content_location, "text_0.txt");
        assert_eq!(m.text(), "perché");
        assert_eq!(participants(&m, "+393409876543", "39"), vec!["+393331234567", "+393501112222"]);
    }

    /// Byte casuali e PDU alterate: mai un panico, al massimo un errore.
    #[test]
    fn dati_casuali_non_fanno_panico() {
        let mut seed: u64 = 0x9E37_79B9_7F4A_7C15;
        let mut rnd = || {
            seed ^= seed << 13;
            seed ^= seed >> 7;
            seed ^= seed << 17;
            seed
        };
        let base = encode_send_req("t", &["+391234567".into()], "x", false, &[
            Part { content_type: "image/jpeg".into(), data: vec![9; 64], ..Default::default() },
            Part::text_utf8("ciao"),
        ]);
        for i in 0..20_000 {
            let mut b = if i % 2 == 0 { base.clone() } else { (0..(rnd() % 300) as usize).map(|_| rnd() as u8).collect() };
            if i % 2 == 0 {
                for _ in 0..(1 + rnd() % 4) {
                    let at = (rnd() as usize) % b.len();
                    b[at] = rnd() as u8;
                }
            }
            let _ = parse_retrieve(&b);
            let _ = parse_notification(&b);
            let _ = parse_send_conf(&b);
        }
    }

    #[test]
    fn testo_ucs2() {
        let p = Part { content_type: "text/plain".into(), charset: 1000, data: vec![0, b'h', 0, b'i', 0x20, 0xAC], ..Default::default() };
        assert_eq!(p.text(), "hi€");
    }

    #[test]
    fn risposte() {
        let r = encode_notify_resp("T123", STATUS_RETRIEVED);
        assert_eq!(message_type(&r), Some(NOTIFYRESP_IND));
        assert!(r.windows(2).any(|w| w == [H_REPORT_ALLOWED, NO]));
        let a = encode_acknowledge("T9");
        assert_eq!(message_type(&a), Some(ACKNOWLEDGE_IND));
        let conf = [H_MESSAGE_TYPE, SEND_CONF, H_TRANSACTION_ID, b'x', 0, H_MMS_VERSION, 0x92, H_RESPONSE_STATUS, 0x80, H_MESSAGE_ID, b'i', b'd', 0];
        let c = parse_send_conf(&conf).unwrap();
        assert!(c.ok());
        assert_eq!(c.message_id, "id");
    }

    #[test]
    fn dati_troncati_non_fanno_panico() {
        let pdu = encode_send_req("t", &["1".into()], "s", false, &[Part {
            content_type: "image/gif".into(),
            data: vec![1; 50],
            ..Default::default()
        }]);
        for n in 0..pdu.len() {
            let _ = parse_retrieve(&pdu[..n]);
            let _ = parse_notification(&pdu[..n]);
            let _ = parse_send_conf(&pdu[..n]);
        }
        assert_eq!(clean_address("+391/TYPE=PLMN"), "+391");
    }
}
