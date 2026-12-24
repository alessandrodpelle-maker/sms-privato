//! Messaggi del backup: scrittura e lettura del blocco che Kotlin cifra con la password dell'utente.

use crate::store::{Message, Store, MIME_MMS_PENDING, R, W};
use zeroize::Zeroizing;

/// Tutti i messaggi fuori dal cestino, con il contenuto degli allegati.
/// Formato 3: u32::MAX, versione, u32 numero di messaggi, poi i messaggi.
pub(crate) fn export(s: &Store) -> Zeroizing<Vec<u8>> {
    let mut w = W(Vec::with_capacity(64 + s.len() * 96));
    // si contano gli stessi messaggi che si scrivono: `len()` comprende anche il cestino
    w.u32(u32::MAX).u8(3).u32(s.all().count() as u32);
    for m in s.all() {
        w.msg(m).atts(&m.attachments).u8(m.flags);
        for a in &m.attachments {
            let data = if a.mime == MIME_MMS_PENDING { Default::default() } else { s.load_attachment(&a.file).unwrap_or_default() };
            w.u32(data.len() as u32);
            w.0.extend_from_slice(&data);
        }
    }
    Zeroizing::new(w.0)
}

/// Legge un'esportazione di `storeExport` (formati 1, 2 e 3) messaggio per messaggio; il
/// contenuto degli allegati resta nel buffer (nessuna copia).
///
/// Le versioni 0.5.2 e 0.6.0 dichiaravano anche i messaggi nel cestino senza scriverli: nel formato 3
/// i dati possono quindi finire prima del numero dichiarato, purché esattamente tra un messaggio e
/// l'altro. Un file troncato non può arrivare qui: il backup è autenticato per intero (AES-GCM).
pub(crate) fn read_export<'a>(data: &'a [u8], mut f: impl FnMut(Message, Vec<&'a [u8]>) -> Option<()>) -> Option<()> {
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
        if with_flags && r.0.is_empty() {
            break;
        }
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

#[cfg(test)]
mod tests {
    use super::*;
    use crate::store::{Attachment, Folder};

    fn store(name: &str) -> (Store, Vec<u64>) {
        let dir = std::env::temp_dir().join(format!("sms_backup_{name}_{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let mut s = Store::open(dir.join("m.store"), &[7; 32]).unwrap();
        let file = s.save_attachment(b"foto").unwrap();
        let ids = (0..3)
            .map(|i| {
                let attachments = if i == 2 {
                    vec![Attachment { mime: "image/jpeg".into(), name: "f.jpg".into(), file: file.clone(), size: 4 }]
                } else {
                    Vec::new()
                };
                s.insert(Message {
                    id: 0,
                    thread: "a".into(),
                    address: "a".into(),
                    body: format!("testo {i}"),
                    date_ms: i,
                    folder: Folder::Inbox,
                    read: true,
                    sub_id: -1,
                    status: -1,
                    attachments,
                    flags: 0,
                    raw: String::new(),
                })
                .unwrap()
            })
            .collect();
        (s, ids)
    }

    fn read(data: &[u8]) -> Option<Vec<(String, Vec<Vec<u8>>)>> {
        let mut v = Vec::new();
        read_export(data, |m, d| {
            v.push((m.body, d.iter().map(|x| x.to_vec()).collect()));
            Some(())
        })?;
        Some(v)
    }

    #[test]
    fn backup_con_messaggi_nel_cestino() {
        let (mut s, ids) = store("cestino");
        assert_eq!(read(&export(&s)).unwrap().len(), 3);
        s.trash(&[ids[0]], 5).unwrap();
        let data = export(&s);
        assert_eq!(data[5..9], 2u32.to_le_bytes());
        let got = read(&data).unwrap();
        assert_eq!(got.iter().map(|g| g.0.as_str()).collect::<Vec<_>>(), ["testo 1", "testo 2"]);
        assert_eq!(got[1].1, [b"foto".to_vec()]);
        // tutto nel cestino: backup vuoto ma valido
        s.trash(&ids, 6).unwrap();
        assert!(read(&export(&s)).unwrap().is_empty());
    }

    #[test]
    fn recupera_i_backup_della_0_6_0() {
        let (mut s, ids) = store("vecchi");
        s.trash(&[ids[0]], 5).unwrap();
        let mut old = export(&s).to_vec();
        // la 0.5.2 e la 0.6.0 scrivevano il totale con il cestino
        old[5..9].copy_from_slice(&3u32.to_le_bytes());
        assert_eq!(read(&old).unwrap().len(), 2);
        // interrotto a metà di un messaggio: sempre rifiutato
        for cut in 1..old.len() - 9 {
            let part = &old[..old.len() - cut];
            if let Some(v) = read(part) {
                assert!(v.len() < 2);
                assert!(part.len() == 9 || read(part).unwrap().len() == 1);
            }
        }
        assert!(read(&old[..old.len() - 1]).is_none());
    }
}
