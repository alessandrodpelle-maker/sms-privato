//! Riconoscimento dei codici di verifica (OTP) nei messaggi, tutto in locale:
//! serve per il pulsante "Copia codice" nella notifica e per eliminarli dopo un giorno.

use crate::store::fold;

/// Parole che accompagnano un codice, in minuscolo e senza accenti (varie lingue).
const KEYWORDS: [&str; 18] = [
    "codice", "code", "otp", "verifica", "verification", "password", "passcode", "pin", "token",
    "codigo", "conferma", "confirm", "autenticazione", "authentication", "accesso", "login", "код", "验证码",
];

/// Il codice di verifica contenuto nel testo, se il messaggio sembra un OTP.
/// Accetta 4-8 cifre, anche divise da uno spazio o un trattino ("123 456", "123-456").
pub fn code(body: &str) -> Option<String> {
    let low = fold(body);
    if !KEYWORDS.iter().any(|k| low.contains(k)) {
        return None;
    }
    let chars: Vec<char> = body.chars().collect();
    let mut best: Option<String> = None;
    let mut i = 0;
    while i < chars.len() {
        if !chars[i].is_ascii_digit() || (i > 0 && (chars[i - 1].is_alphanumeric() || "+/:.,€$".contains(chars[i - 1]))) {
            i += 1;
            continue;
        }
        let mut digits = String::new();
        let mut j = i;
        while j < chars.len() {
            let c = chars[j];
            if c.is_ascii_digit() {
                digits.push(c);
                j += 1;
            } else if (c == ' ' || c == '-')
                && j + 1 < chars.len()
                && chars[j + 1].is_ascii_digit()
                && !digits.is_empty()
                && digits.len() <= 4
            {
                j += 1;
            } else {
                break;
            }
        }
        let next_ok = j >= chars.len() || !(chars[j].is_alphanumeric() || chars[j] == ',' && chars.get(j + 1).is_some_and(|c| c.is_ascii_digit()));
        // date, orari e importi ("12/05", "10:30", "15,50 €") non sono codici
        let date_like = chars.get(j).is_some_and(|&c| c == '/' || c == ':' || c == '.' && chars.get(j + 1).is_some_and(|c| c.is_ascii_digit()));
        if next_ok && !date_like && (4..=8).contains(&digits.len()) && best.is_none() {
            best = Some(digits);
        }
        i = j.max(i + 1);
    }
    best
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn riconosce() {
        assert_eq!(code("Il tuo codice di verifica è 482913").as_deref(), Some("482913"));
        assert_eq!(code("Your verification code: 123-456").as_deref(), Some("123456"));
        assert_eq!(code("583920 is your code").as_deref(), Some("583920"));
        assert_eq!(code("Codice OTP 7731 valido 5 minuti").as_deref(), Some("7731"));
        assert_eq!(code("PIN: 0042").as_deref(), Some("0042"));
    }

    #[test]
    fn ignora() {
        assert_eq!(code("Ci vediamo alle 18:30 da Marco"), None);
        assert_eq!(code("Ricarica di 10 euro effettuata"), None);
        assert_eq!(code("Il codice cliente scade il 12/05/2027"), None);
        assert_eq!(code("Chiamami al +393331234567 per il codice"), None);
        assert_eq!(code(""), None);
    }
}
