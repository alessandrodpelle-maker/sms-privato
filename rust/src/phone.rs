//! Normalizzazione e confronto dei numeri di telefono, senza librerie esterne
//! né database remoti.

/// Tiene solo cifre, `*`, `#` e un `+` iniziale. Converte `00` iniziale in `+`.
pub fn normalize(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    for (i, c) in raw.trim().chars().enumerate() {
        match c {
            '0'..='9' | '*' | '#' => out.push(c),
            '+' if i == 0 => out.push('+'),
            _ => {}
        }
    }
    if let Some(rest) = out.strip_prefix("00") {
        if !rest.is_empty() {
            return format!("+{rest}");
        }
    }
    out
}

/// Aggiunge il prefisso internazionale ai numeri nazionali (es. `+39`).
pub fn to_e164(raw: &str, default_cc: &str) -> String {
    let n = normalize(raw);
    if n.starts_with('+') || n.contains(['*', '#']) || n.len() < 6 {
        return n;
    }
    let cc = default_cc.trim_start_matches('+');
    // prefisso di casa non valido (vuoto o non numerico): numero lasciato com'è
    if cc.is_empty() || cc.len() > 3 || !cc.bytes().all(|b| b.is_ascii_digit()) {
        return n;
    }
    format!("+{cc}{}", strip_trunk(&n, cc))
}

/// Toglie il prefisso nazionale ("trunk") prima di aggiungere quello internazionale:
/// in quasi tutti i paesi lo 0 iniziale sparisce (030… in Germania → +49 30…), ma non in
/// Italia, San Marino e Vaticano (02… → +39 02…). Alcuni paesi usano altre cifre.
pub fn strip_trunk<'a>(n: &'a str, cc: &str) -> &'a str {
    match cc {
        // lo 0 fa parte del numero
        "39" | "378" | "379" => n,
        // Nord America: "1" iniziale prima di 10 cifre
        "1" if n.len() == 11 => n.strip_prefix('1').unwrap_or(n),
        // Russia e Kazakistan: "8" iniziale prima di 10 cifre
        "7" if n.len() == 11 => n.strip_prefix('8').unwrap_or(n),
        // Ungheria: "06"
        "36" => n.strip_prefix("06").unwrap_or(n),
        _ => n.strip_prefix('0').unwrap_or(n),
    }
}

/// Confronta due numeri ignorando formattazione e prefisso internazionale:
/// coincidono se le ultime `min(len, 9)` cifre sono uguali. I numeri brevi (meno di 7 cifre:
/// emergenze, servizi, codici) devono coincidere per intero: "112" non è "333 123 4112".
pub fn same_number(a: &str, b: &str) -> bool {
    let da: Vec<char> = normalize(a).chars().filter(char::is_ascii_digit).collect();
    let db: Vec<char> = normalize(b).chars().filter(char::is_ascii_digit).collect();
    if da.is_empty() || db.is_empty() {
        return false;
    }
    if da.len() < 7 || db.len() < 7 {
        return da == db;
    }
    let k = da.len().min(db.len()).min(9);
    da[da.len() - k..] == db[db.len() - k..]
}

/// Chiave stabile di una conversazione per un indirizzo: numero in formato E.164 se è un
/// numero, altrimenti il mittente alfanumerico in minuscolo (es. "INFO-BANCA" → "info-banca").
pub fn thread_key(address: &str, default_cc: &str) -> String {
    let digits = address.chars().filter(|c| c.is_ascii_digit()).count();
    let letters = address.chars().any(|c| c.is_alphabetic());
    if letters || digits == 0 {
        return address.trim().to_lowercase();
    }
    to_e164(address, default_cc)
}

/// Chiave di una conversazione di gruppo: le chiavi dei partecipanti, ordinate e senza
/// doppioni, unite da virgole. Con un solo partecipante è la normale `thread_key`.
pub fn group_key(addresses: &[String], default_cc: &str) -> String {
    let mut keys: Vec<String> = addresses
        .iter()
        .filter(|a| !a.trim().is_empty())
        .map(|a| thread_key(a, default_cc))
        .collect();
    keys.sort();
    keys.dedup();
    keys.join(",")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn gruppi() {
        let a = vec!["+39 333 1234567".to_string(), "340 7654321".to_string(), "+393331234567".to_string()];
        assert_eq!(group_key(&a, "39"), "+393331234567,+393407654321");
        assert_eq!(group_key(&["333 1234567".to_string()], "39"), "+393331234567");
    }

    #[test]
    fn normalizza() {
        assert_eq!(normalize(" +39 (333) 123-4567 "), "+393331234567");
        assert_eq!(normalize("0039 333 1234567"), "+393331234567");
        assert_eq!(normalize("*#06#"), "*#06#");
        assert_eq!(normalize("12+3"), "123");
    }

    #[test]
    fn e164() {
        assert_eq!(to_e164("333 1234567", "+39"), "+393331234567");
        assert_eq!(to_e164("+41 79 1234567", "39"), "+41791234567");
        assert_eq!(to_e164("112", "39"), "112");
        // prefisso nazionale per paese
        assert_eq!(to_e164("02 1234567", "39"), "+39021234567");
        assert_eq!(to_e164("030 1234567", "49"), "+49301234567");
        assert_eq!(to_e164("01 23 45 67 89", "33"), "+33123456789");
        assert_eq!(to_e164("07700 900123", "44"), "+447700900123");
        assert_eq!(to_e164("1 212 555 0100", "1"), "+12125550100");
        assert_eq!(to_e164("212 555 0100", "1"), "+12125550100");
        assert_eq!(to_e164("8 495 123 4567", "7"), "+74951234567");
        assert_eq!(to_e164("06 1 234 5678", "36"), "+3612345678");
        assert_eq!(to_e164("0549 123456", "378"), "+3780549123456");
    }

    #[test]
    fn confronto() {
        assert!(same_number("+39 333 1234567", "3331234567"));
        assert!(!same_number("3331234567", "3331234568"));
        assert!(!same_number("", "123"));
        // numeri brevi: solo se identici
        assert!(same_number("112", "112"));
        assert!(!same_number("112", "+39 333 123 4112"));
        assert!(!same_number("12", "3331234512"));
        assert!(same_number("4916", "4916"));
        assert!(same_number("02 1234567", "+39 02 1234567"));
    }

    #[test]
    fn numeri_strani() {
        let strani = [
            "", " ", "+", "++", "00", "0000", "+00", "*", "#", "*#06#", "+-+-", "()", "abc",
            "١٢٣٤٥٦٧٨٩", "３３３１２３４５６７", "📞333", "+39\u{0}333", "\n\t+39 333\r\n",
            "+393331234567890123456789012345678901234567890", "-1", "1e10", "0x1F",
        ];
        let lungo = "9".repeat(10_000);
        for a in strani.iter().copied().chain([lungo.as_str()]) {
            for cc in ["", "39", "+39", "1", "7", "36", "378", "999", "abc"] {
                let n = normalize(a);
                assert!(n.chars().all(|c| c.is_ascii_digit() || "*#+".contains(c)), "{a:?}");
                assert!(n.find('+').is_none_or(|i| i == 0), "{a:?}");
                let e = to_e164(a, cc);
                assert!(e.chars().all(|c| c.is_ascii_digit() || "*#+".contains(c)), "{a:?} {cc}");
                let _ = strip_trunk(&n, cc);
                for b in strani {
                    assert_eq!(same_number(a, b), same_number(b, a), "{a:?} {b:?}");
                }
                let _ = thread_key(a, cc);
            }
        }
        // cifre non latine ignorate, nessun panico
        assert_eq!(normalize("١٢٣"), "");
    }

    #[test]
    fn chiave_conversazione() {
        assert_eq!(thread_key("333 1234567", "39"), "+393331234567");
        assert_eq!(thread_key("+39 333 1234567", "39"), "+393331234567");
        assert_eq!(thread_key("INFO-Banca", "39"), "info-banca");
        assert_eq!(thread_key("TIM", "39"), "tim");
    }
}
