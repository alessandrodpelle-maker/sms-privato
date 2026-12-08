//! Conteggio di caratteri e parti di un SMS, come fa la rete: alfabeto GSM 7 bit
//! (160 caratteri, 153 per parte nei messaggi lunghi) oppure UCS-2 (70, 67 per parte)
//! appena compare un carattere fuori dall'alfabeto GSM (emoji, accenti non italiani...).

/// Alfabeto GSM 03.38 di base (1 settetto).
const BASIC: &str = "@£$¥èéùìòÇ\nØø\rÅåΔ_ΦΓΛΩΠΨΣΘΞÆæßÉ !\"#¤%&'()*+,-./0123456789:;<=>?¡ABCDEFGHIJKLMNOPQRSTUVWXYZÄÖÑÜ§¿abcdefghijklmnopqrstuvwxyzäöñüà";
/// Tabella di estensione (2 settetti: escape + carattere).
const EXT: &str = "\u{c}^{}\\[~]|€";

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Count {
    /// Numero di parti (SMS) che verranno inviate.
    pub parts: u32,
    /// Unità rimaste nell'ultima parte prima di passarne a una nuova.
    pub remaining: u32,
    /// `true` se il messaggio va in UCS-2 (meno caratteri per parte).
    pub unicode: bool,
}

fn gsm_len(c: char) -> Option<u32> {
    if BASIC.contains(c) {
        Some(1)
    } else if EXT.contains(c) {
        Some(2)
    } else {
        None
    }
}

/// Conta parti e caratteri rimasti. Un testo vuoto vale una parte da 160.
pub fn count(text: &str) -> Count {
    let gsm: Option<Vec<u32>> = text.chars().map(gsm_len).collect();
    let (units, single, multi, unicode): (Vec<u32>, u32, u32, bool) = match gsm {
        Some(u) => (u, 160, 153, false),
        None => (text.chars().map(|c| c.len_utf16() as u32).collect(), 70, 67, true),
    };
    let total: u32 = units.iter().sum();
    if total <= single {
        return Count { parts: 1, remaining: single - total, unicode };
    }
    // Nei messaggi lunghi un carattere (escape GSM o coppia surrogata) non si spezza tra due parti.
    let mut parts = 1;
    let mut used = 0;
    for u in units {
        if used + u > multi {
            parts += 1;
            used = 0;
        }
        used += u;
    }
    Count { parts, remaining: multi - used, unicode }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn gsm() {
        assert_eq!(count(""), Count { parts: 1, remaining: 160, unicode: false });
        assert_eq!(count(&"a".repeat(160)).parts, 1);
        assert_eq!(count(&"a".repeat(161)), Count { parts: 2, remaining: 145, unicode: false });
        assert!(!count("perché è già così").unicode);
        assert!(count("être").unicode);
                assert_eq!(count("€").remaining, 158);
    }

    #[test]
    fn unicode() {
        assert_eq!(count("ciao 😀"), Count { parts: 1, remaining: 63, unicode: true });
        assert_eq!(count(&"ж".repeat(71)).parts, 2);
        // una coppia surrogata non si spezza
        let t = format!("{}😀{}", "ж".repeat(66), "ж".repeat(10));
        assert_eq!(count(&t), Count { parts: 2, remaining: 55, unicode: true });
        assert_eq!(count(&"ж".repeat(134)).parts, 2);
        assert_eq!(count(&"ж".repeat(135)).parts, 3);
    }
}
