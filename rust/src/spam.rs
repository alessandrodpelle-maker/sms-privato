//! Filtro chiamate spam, tutto in locale: nessun database online.
//! Le regole arrivano da Kotlin; qui si decide se una chiamata va bloccata.

use crate::phone::{normalize, same_number, strip_trunk, to_e164};
use std::collections::HashMap;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(i32)]
pub enum Verdict {
    Allow = 0,
    Hidden = 1,
    Unknown = 2,
    Listed = 3,
    Foreign = 4,
    /// Call center: prefissi italiani 0843 (statistiche e sondaggi) e 0844 (telemarketing).
    Telemarketing = 5,
}

/// Prefissi dei call center italiani (delibera AGCOM 156/18/CIR).
pub const TELEMARKETING: [&str; 2] = ["+390843*", "+390844*"];

#[derive(Debug, Default, Clone)]
pub struct Rules {
    pub block_hidden: bool,
    pub block_unknown: bool,
    pub block_foreign: bool,
    /// Blocca i call center (0843 e 0844).
    pub block_telemarketing: bool,
    /// Prefisso internazionale di casa, senza `+` (es. "39").
    pub home_cc: String,
    /// Schemi bloccati, uno per riga: numero esatto, `+3989*` (prefisso), `?` = una cifra.
    pub block_list: Vec<String>,
    /// Schemi sempre consentiti (hanno la precedenza).
    pub allow_list: Vec<String>,
}

impl Rules {
    /// Una voce per riga. Accetta anche CSV/TSV: conta solo il primo campo
    /// (separatori `,` `;` tab), virgolette tolte. `#` inizia un commento.
    /// Righe senza almeno 3 cifre (intestazioni, testo) sono ignorate.
    pub fn parse_list(text: &str) -> Vec<String> {
        text.lines()
            .filter_map(|l| {
                let l = l.split('#').next().unwrap_or("");
                let first = l.split([',', ';', '\t']).next().unwrap_or("");
                let entry = first.trim().trim_matches(|c| c == '"' || c == '\'').trim();
                let digits = entry.chars().filter(|c| c.is_ascii_digit()).count();
                let valid = digits >= 3
                    && entry.chars().all(|c| c.is_ascii_digit() || " +*?-()./".contains(c));
                valid.then(|| entry.to_string())
            })
            .collect()
    }
}

/// `true` se `number` corrisponde allo schema (senza prefisso di casa: confronto letterale).
pub fn matches(pattern: &str, number: &str) -> bool {
    matches_cc(pattern, number, "")
}

/// `true` se `number` corrisponde allo schema. Con il prefisso di casa `cc` (es. "39")
/// schema e numero si confrontano in formato internazionale: "+39899*" vale anche per
/// "899123456" e "0212*" anche per "+39 02 12…".
pub fn matches_cc(pattern: &str, number: &str, cc: &str) -> bool {
    let p = pattern.trim();
    let wildcard = p.ends_with('*') || p.contains('?');
    if !wildcard {
        return same_number(p, number);
    }
    let prefix_mode = p.ends_with('*');
    let core: String = p.trim_end_matches('*').chars().filter(|c| c.is_ascii_digit() || *c == '?' || *c == '+').collect();
    let cc = cc.trim_start_matches('+');
    let canon = canonical_pattern(&core, cc);
    // schemi troppo corti ("*", "+*", "3*", "00*") bloccherebbero quasi tutto: ignorati.
    // Si contano le cifre dello schema originale e di quello canonico ("00*" -> "+").
    let digits = |s: &str| s.chars().filter(char::is_ascii_digit).count();
    if digits(&core) < 2 || digits(&canon) < 2 {
        return false;
    }
    let pc: Vec<char> = canon.chars().collect();
    let nc: Vec<char> = if cc.is_empty() { normalize(number) } else { to_e164(number, cc) }.chars().collect();
    if prefix_mode {
        if nc.len() < pc.len() {
            return false;
        }
    } else if nc.len() != pc.len() {
        return false;
    }
    pc.iter().zip(&nc).all(|(p, n)| *p == '?' || p == n)
}

fn canonical_pattern(p: &str, cc: &str) -> String {
    if let Some(rest) = p.strip_prefix("00") {
        format!("+{rest}")
    } else if p.starts_with('+') || cc.is_empty() {
        // un '+' in mezzo allo schema non ha senso: resta solo quello iniziale
        let mut out = String::with_capacity(p.len());
        for (i, c) in p.chars().enumerate() {
            if c != '+' || i == 0 {
                out.push(c);
            }
        }
        out
    } else {
        format!("+{cc}{}", strip_trunk(p, cc))
    }
}

pub fn verdict(number: &str, in_contacts: bool, hidden: bool, rules: &Rules) -> Verdict {
    if hidden || normalize(number).is_empty() {
        return if rules.block_hidden { Verdict::Hidden } else { Verdict::Allow };
    }
    let cc = rules.home_cc.as_str();
    if rules.allow_list.iter().any(|p| matches_cc(p, number, cc)) {
        return Verdict::Allow;
    }
    if rules.block_list.iter().any(|p| matches_cc(p, number, cc)) {
        return Verdict::Listed;
    }
    if in_contacts {
        return Verdict::Allow;
    }
    if rules.block_telemarketing && TELEMARKETING.iter().any(|p| matches_cc(p, number, cc)) {
        return Verdict::Telemarketing;
    }
    if rules.block_foreign && !rules.home_cc.is_empty() {
        let n = normalize(number);
        if n.starts_with('+') && !n[1..].starts_with(rules.home_cc.trim_start_matches('+')) {
            return Verdict::Foreign;
        }
    }
    if rules.block_unknown {
        return Verdict::Unknown;
    }
    Verdict::Allow
}

/// Numeri da mostrare come "Sospetto spam" nei Recenti: in elenco spam o call center
/// (non in elenco consentiti). Le liste si leggono una volta sola per tutti i numeri.
pub fn suspects(numbers: &[&str], rules: &Rules) -> Vec<bool> {
    let cc = rules.home_cc.as_str();
    // liste importate grandi: i numeri esatti (la maggior parte) si cercano per ultime cifre,
    // gli schemi con * o ? si provano uno per uno
    let mut exact: HashMap<String, Vec<&str>> = HashMap::new();
    let mut wild: Vec<&str> = Vec::new();
    for p in &rules.block_list {
        let p = p.trim();
        if p.ends_with('*') || p.contains('?') {
            wild.push(p);
        } else if let Some(k) = bucket(p) {
            exact.entry(k).or_default().push(p);
        }
    }
    numbers
        .iter()
        .map(|n| {
            if normalize(n).is_empty() || rules.allow_list.iter().any(|p| matches_cc(p, n, cc)) {
                return false;
            }
            bucket(n).and_then(|k| exact.get(&k)).is_some_and(|v| v.iter().any(|p| same_number(p, n)))
                || wild.iter().any(|p| matches_cc(p, n, cc))
                || (rules.block_telemarketing && TELEMARKETING.iter().any(|p| matches_cc(p, n, cc)))
        })
        .collect()
}

/// Ultime 7 cifre (i numeri brevi per intero): due numeri uguali per `same_number` hanno la stessa.
fn bucket(n: &str) -> Option<String> {
    let d: Vec<char> = normalize(n).chars().filter(char::is_ascii_digit).collect();
    if d.is_empty() {
        return None;
    }
    Some(d[d.len().saturating_sub(7)..].iter().collect::<String>() + if d.len() < 7 { "s" } else { "" })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn rules() -> Rules {
        Rules {
            home_cc: "39".into(),
            block_list: Rules::parse_list("+39899*  # numeri a pagamento\n0039 02 1234567\n+3933?1234567"),
            allow_list: Rules::parse_list("+39800*"),
            ..Default::default()
        }
    }

    #[test]
    fn schemi() {
        assert!(matches("+39899*", "+39 899 123456"));
        assert!(matches("0039899*", "+39899000"));
        assert!(!matches("+39899*", "+39 333 1234567"));
        assert!(matches("+3933?1234567", "+393351234567"));
        assert!(!matches("+3933?1234567", "+3933512345678"));
        assert!(matches("3331234567", "+39 333 1234567"));
    }

    #[test]
    fn schemi_con_prefisso_di_casa() {
        // numero arrivato in formato nazionale
        assert!(matches_cc("+39899*", "899123456", "39"));
        assert!(matches_cc("0212*", "+39 02 1234567", "39"));
        assert!(matches_cc("0039899*", "899000111", "39"));
        assert!(!matches_cc("+39899*", "3331234567", "39"));
        // Germania: lo 0 iniziale sparisce
        assert!(matches_cc("030*", "+49 30 1234567", "49"));
        assert!(matches_cc("+4930*", "030 1234567", "49"));
        assert!(!matches_cc("+4930*", "+39 030 1234567", "49"));
    }

    #[test]
    fn schemi_strani() {
        for p in ["*", "+*", "3*", "?", "??*", "", "   ", "+", "00*", "#*", "0*", "000*"] {
            assert!(!matches_cc(p, "+393331234567", "39"), "schema {p:?}");
        }
        for n in ["", "+", "abc", "+++", "0000000000000000000000000000000000", "*#06#", "١٢٣٤٥٦٧"] {
            let _ = matches_cc("+39899*", n, "39");
            let _ = matches_cc("+3933?1234567", n, "");
            let _ = verdict(n, false, false, &rules());
        }
        assert!(matches_cc("++39899*", "+39899123", "39"));
    }

    #[test]
    fn formati_liste() {
        let l = Rules::parse_list(
            "numero,descrizione\n\"+39 02 1234567\",call center\n0039899*;sovrapprezzo\n+393331112222\tspam\nciao\n12\n# commento\n",
        );
        assert_eq!(l, vec!["+39 02 1234567", "0039899*", "+393331112222"]);
    }

    #[test]
    fn verdetti() {
        let mut r = rules();
        assert_eq!(verdict("+39899123", false, false, &r), Verdict::Listed);
        assert_eq!(verdict("021234567", true, false, &r), Verdict::Listed); // lista vince sulla rubrica
        assert_eq!(verdict("+39800123", false, false, &r), Verdict::Allow);
        assert_eq!(verdict("", false, true, &r), Verdict::Allow);
        r.block_hidden = true;
        assert_eq!(verdict("", false, true, &r), Verdict::Hidden);
        r.block_foreign = true;
        assert_eq!(verdict("+44 20 7946 0000", false, false, &r), Verdict::Foreign);
        assert_eq!(verdict("+44 20 7946 0000", true, false, &r), Verdict::Allow);
        r.block_unknown = true;
        assert_eq!(verdict("+39 333 7654321", false, false, &r), Verdict::Unknown);
        assert_eq!(verdict("+39 333 7654321", true, false, &r), Verdict::Allow);
    }

    #[test]
    fn call_center() {
        let mut r = rules();
        r.block_telemarketing = true;
        for n in ["0843 123456", "08441234567", "+39 0844 123 4567", "00390844999888", "+390843555"] {
            assert_eq!(verdict(n, false, false, &r), Verdict::Telemarketing, "{n}");
        }
        // in rubrica o in elenco consentiti: passano
        assert_eq!(verdict("08441234567", true, false, &r), Verdict::Allow);
        r.allow_list = Rules::parse_list("08441234567");
        assert_eq!(verdict("+39 0844 1234567", false, false, &r), Verdict::Allow);
        // numeri simili che non sono call center
        for n in ["0845 123456", "3488431234", "+44 844 1234567", "02 0843 1234"] {
            assert_eq!(verdict(n, false, false, &r), Verdict::Allow, "{n}");
        }
        // spento: passano
        r.block_telemarketing = false;
        assert_eq!(verdict("08441234567", false, false, &r), Verdict::Allow);
        // con una SIM estera il numero italiano arriva con +39
        let mut de = Rules { home_cc: "49".into(), block_telemarketing: true, ..Default::default() };
        assert_eq!(verdict("+39 0844 1234567", false, false, &de), Verdict::Telemarketing);
        de.block_telemarketing = false;
        assert_eq!(verdict("+39 0844 1234567", false, false, &de), Verdict::Allow);
    }

    #[test]
    fn prefisso_personalizzato() {
        let r = Rules { home_cc: "39".into(), block_list: Rules::parse_list("0571*   # prefisso"), ..Default::default() };
        assert_eq!(verdict("0571 123456", false, false, &r), Verdict::Listed);
        assert_eq!(verdict("+39 0571 123456", false, false, &r), Verdict::Listed);
        assert_eq!(verdict("0572 123456", false, false, &r), Verdict::Allow);
    }

    #[test]
    fn sospetti_nei_recenti() {
        let mut r = rules();
        r.block_telemarketing = true;
        let n = ["+39899123", "08441234567", "+39800123", "3201234567", "", "+39 320 1234567"];
        assert_eq!(suspects(&n, &r), vec![true, true, false, false, false, false]);
        r.block_list.push("3201234567".into());
        assert_eq!(suspects(&n, &r), vec![true, true, false, true, false, true]);
        // numeri brevi: per intero
        r.block_list.push("4567".into());
        assert_eq!(suspects(&["4567", "7654321"], &r), vec![true, false]);
        // lista grande: stesso esito, in fretta
        let big: Vec<String> = (0..200_000).map(|i| format!("+39 3{:09}", i * 7)).collect();
        let r2 = Rules { home_cc: "39".into(), block_list: big, block_telemarketing: true, ..Default::default() };
        let nums: Vec<String> = (0..300).map(|i| format!("3{:09}", i * 5)).collect();
        let refs: Vec<&str> = nums.iter().map(String::as_str).collect();
        let t = std::time::Instant::now();
        let got = suspects(&refs, &r2);
        assert!(t.elapsed().as_secs() < 2, "troppo lento: {:?}", t.elapsed());
        for (i, g) in got.iter().enumerate() {
            assert_eq!(*g, (i * 5) % 7 == 0, "{}", refs[i]);
        }
    }
}
