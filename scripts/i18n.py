#!/usr/bin/env python3
"""Traduzioni dell'interfaccia.

Il testo italiano dentro tr("...") / trKey("...") nel codice Kotlin è la chiave.
android/app/src/main/assets/i18n/it.txt assegna a ogni chiave un id ("id<TAB>testo");
gli altri file (en.txt, de.txt, ...) danno il testo tradotto per id.

  python3 scripts/i18n.py sync    aggiunge a it.txt le chiavi nuove e toglie quelle non più usate
  python3 scripts/i18n.py check   controllo per la CI: ogni chiave ha un id e una traduzione in ogni lingua
  python3 scripts/i18n.py missing <lingua>   elenca le chiavi senza traduzione
"""
import glob, os, re, sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SRC = os.path.join(ROOT, "android/app/src/main/java/org/smsprivato")
DIR = os.path.join(ROOT, "android/app/src/main/assets/i18n")
LANGS = ["en", "de", "fr", "es", "pt", "ru", "zh", "ja"]
ESC = {"n": "\n", "t": "\t", '"': '"', "\\": "\\", "$": "$", "'": "'", "r": "\r", "b": "\b"}


def literal_at(src, i):
    """Letterale Kotlin "..." che inizia in i: (testo con ${...} lasciati come sono, fine)."""
    j = i + 1
    out = ""
    while True:
        c = src[j]
        if c == "\\":
            d = src[j + 1]
            if d == "u":
                out += chr(int(src[j + 2:j + 6], 16)); j += 6; continue
            out += ESC[d]; j += 2; continue
        if c == '"':
            return out, j + 1
        if c == "$" and src[j + 1] == "{":
            k = j + 2; depth = 1
            while depth:
                if src[k] == '"':
                    _, k = literal_at(src, k); continue
                depth += {"{": 1, "}": -1}.get(src[k], 0); k += 1
            out += src[j:k]; j = k; continue
        out += c; j += 1


def keys():
    found = {}
    for f in sorted(glob.glob(os.path.join(SRC, "*.kt"))):
        src = open(f, encoding="utf-8").read()
        for m in re.finditer(r'\btr(?:Key)?\(\s*"', src):
            text, _ = literal_at(src, m.end() - 1)
            if "${" in text or re.search(r"\$[A-Za-z_]", text):
                sys.exit(f"{os.path.basename(f)}: template Kotlin dentro tr(): usa {{0}} e gli argomenti: {text!r}")
            found.setdefault(text, os.path.basename(f))
    return found


def esc(s):
    return s.replace("\\", "\\\\").replace("\n", "\\n").replace("\t", "\\t")


def unesc(s):
    out = ""; i = 0
    while i < len(s):
        if s[i] == "\\" and i + 1 < len(s):
            out += {"n": "\n", "t": "\t"}.get(s[i + 1], s[i + 1]); i += 2
        else:
            out += s[i]; i += 1
    return out


def read(code):
    path = os.path.join(DIR, f"{code}.txt")
    out = {}
    if not os.path.exists(path):
        return out
    for n, line in enumerate(open(path, encoding="utf-8").read().split("\n"), 1):
        if not line or line.startswith("#"):
            continue
        if "\t" not in line:
            sys.exit(f"{code}.txt:{n}: manca il TAB")
        k, v = line.split("\t", 1)
        if k in out:
            sys.exit(f"{code}.txt:{n}: id ripetuto {k}")
        out[k] = unesc(v)
    return out


def write(code, table, header):
    with open(os.path.join(DIR, f"{code}.txt"), "w", encoding="utf-8") as f:
        f.write(header)
        for k in sorted(table, key=int):
            f.write(f"{k}\t{esc(table[k])}\n")


def placeholders(s):
    return sorted(re.findall(r"\{\d\}|%[.0-9]*[a-z]", s))


def main():
    cmd = sys.argv[1] if len(sys.argv) > 1 else "check"
    src = keys()
    it = read("it")
    by_text = {v: k for k, v in it.items()}
    if cmd == "sync":
        os.makedirs(DIR, exist_ok=True)
        nxt = max([int(k) for k in it] + [0]) + 1
        table = {k: v for k, v in it.items() if v in src}
        for text in src:
            if text not in by_text:
                table[str(nxt)] = text; nxt += 1
        write("it", table, "# Chiavi: id<TAB>testo italiano (generato da scripts/i18n.py sync)\n")
        print(f"{len(table)} chiavi ({len(table) - len(set(it) & set(table))} nuove, {len(set(it) - set(table))} tolte)")
        return
    if cmd == "missing":
        tr = read(sys.argv[2])
        for k, v in sorted(it.items(), key=lambda x: int(x[0])):
            if k not in tr:
                print(f"{k}\t{esc(v)}")
        return
    errors = []
    for text, f in src.items():
        if text not in by_text:
            errors.append(f"{f}: chiave senza id (esegui scripts/i18n.py sync): {text!r}")
    for code in LANGS:
        tr = read(code)
        for k, v in it.items():
            if k not in tr:
                errors.append(f"{code}: manca la traduzione {k}: {v[:60]!r}")
            elif placeholders(tr[k]) != placeholders(v):
                errors.append(f"{code}: segnaposto diversi in {k}: {v[:40]!r} -> {tr[k][:40]!r}")
        for k in tr:
            if k not in it:
                errors.append(f"{code}: id {k} non esiste in it.txt")
    for e in errors[:50]:
        print(e)
    if errors:
        sys.exit(f"{len(errors)} problemi di traduzione")
    print(f"traduzioni complete: {len(it)} testi in {len(LANGS)} lingue")


main()
