#!/usr/bin/env python3
"""Prova funzionale di SMS Privato su emulatore (CI): SMS simulati con la console dell'emulatore e
tocchi sull'interfaccia con uiautomator. Nessun dato reale, nessuna rete.

  python3 scripts/emu_test.py <apk> <cartella risultati>

I testi si cercano in italiano o nella lingua del telefono (traduzione presa da assets/i18n).
Esce con 1 se almeno una prova fallisce; il resoconto è in <cartella>/resoconto.md.
"""
import os, re, subprocess, sys, time, traceback
import xml.etree.ElementTree as ET

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
I18N = os.path.join(ROOT, "android/app/src/main/assets/i18n")
PKG = "org.smsprivato"
APK, OUT = sys.argv[1], sys.argv[2]
os.makedirs(OUT, exist_ok=True)


def load(lang):
    d = {}
    p = os.path.join(I18N, lang + ".txt")
    if not os.path.exists(p):
        return d
    for line in open(p, encoding="utf-8"):
        if "\t" in line and not line.startswith("#"):
            i, t = line.rstrip("\n").split("\t", 1)
            d[i] = t.replace("\\n", "\n")
    return d


IT = {v: k for k, v in load("it").items()}
LANG = {}
# righe dei testi su più righe (es. le risposte rapide predefinite): riga italiana -> riga tradotta
LINES = {}


def T(s):
    """Testo italiano -> testi accettati (italiano e lingua del telefono)."""
    out = [s]
    i = IT.get(s)
    if i and i in LANG:
        out.append(LANG[i])
    elif s in LINES:
        out.append(LINES[s])
    return out


def sh(*args, check=False, timeout=60):
    r = subprocess.run(["adb", *args], capture_output=True, text=True, timeout=timeout)
    if check and r.returncode != 0:
        raise RuntimeError(f"adb {' '.join(args)}: {r.stderr.strip()}")
    return r.stdout


def shell(cmd, **kw):
    return sh("shell", cmd, **kw)


# ---------- interfaccia ----------

def dump():
    for _ in range(4):
        shell("uiautomator dump /sdcard/ui.xml >/dev/null 2>&1")
        x = sh("exec-out", "cat /sdcard/ui.xml")
        if x.strip().startswith("<?xml"):
            try:
                return ET.fromstring(x)
            except ET.ParseError:
                pass
        time.sleep(0.7)
    raise RuntimeError("uiautomator dump non riuscito")


def nodes(root=None):
    root = root if root is not None else dump()
    out = []
    for n in root.iter("node"):
        b = re.findall(r"\d+", n.get("bounds", "[0,0][0,0]"))
        x1, y1, x2, y2 = map(int, b)
        out.append({"text": n.get("text", ""), "desc": n.get("content-desc", ""), "cls": n.get("class", ""),
                    "pkg": n.get("package", ""), "checked": n.get("checked") == "true", "x": (x1 + x2) // 2, "y": (y1 + y2) // 2, "h": y2 - y1})
    return out


def match(n, text=None, desc=None, contains=False):
    def ok(val, wanted):
        for w in T(wanted):
            if (w in val) if contains else (val == w):
                return True
        return False
    if text is not None and not ok(n["text"], text):
        return False
    if desc is not None and not ok(n["desc"], desc):
        return False
    return True


ANR = []


def find_all(text=None, desc=None, contains=False):
    ns = nodes()
    # finestra "L'app non risponde" di un'altra app (es. il launcher dell'emulatore, lento sulla CI): si chiude
    # con "Attendi"; se fosse SMS Privato resta segnata e la prova sui crash fallisce
    anr = [n for n in ns if n["pkg"] == "android" and ("isn't responding" in n["text"] or "non risponde" in n["text"])]
    if anr:
        ANR.append(anr[0]["text"])
        w = next((n for n in ns if n["text"] in ("Wait", "Attendi")), None)
        if w:
            shell(f"input tap {w['x']} {w['y']}")
            time.sleep(1)
            ns = nodes()
    return [n for n in ns if match(n, text, desc, contains)]


def find(text=None, desc=None, contains=False, timeout=8.0, pick=None):
    end = time.time() + timeout
    while True:
        found = find_all(text, desc, contains)
        if found:
            return pick(found) if pick else found[0]
        if time.time() > end:
            return None
        time.sleep(0.6)


def need(text=None, desc=None, contains=False, timeout=8.0, pick=None):
    n = find(text, desc, contains, timeout, pick)
    if n is None:
        raise AssertionError(f"non trovato: text={text!r} desc={desc!r}")
    return n


def gone(text=None, desc=None, contains=False, timeout=8.0):
    end = time.time() + timeout
    while time.time() < end:
        if not find_all(text, desc, contains):
            return True
        time.sleep(0.6)
    return False


def tap(text=None, desc=None, contains=False, timeout=8.0, pick=None):
    n = need(text, desc, contains, timeout, pick)
    shell(f"input tap {n['x']} {n['y']}")
    time.sleep(0.8)
    return n


def long_press(n):
    shell(f"input swipe {n['x']} {n['y']} {n['x']} {n['y']} 900")
    time.sleep(0.9)


def type_text(s):
    shell("input text " + s.replace(" ", "%s").replace("'", "\\'"))
    time.sleep(0.5)


def back():
    shell("input keyevent KEYCODE_BACK")
    time.sleep(0.8)


def lowest(ns):
    return max(ns, key=lambda n: n["y"])


def highest(ns):
    return min(ns, key=lambda n: n["y"])


def scroll_to(text=None, desc=None, contains=False, tries=8):
    for _ in range(tries):
        n = find(text, desc, contains, timeout=1.0)
        if n:
            return n
        shell("input swipe 540 1700 540 700 400")
        time.sleep(0.6)
    raise AssertionError(f"non trovato scorrendo: {text or desc!r}")


def edit_text():
    """Testo del campo di scrittura della chat (l'EditText più in basso)."""
    eds = [n for n in nodes() if n["cls"].endswith("EditText")]
    return lowest(eds)["text"] if eds else None


def sms_in(number, body):
    sh("emu", "sms", "send", number, body, check=True)
    time.sleep(3)


def top_activity():
    out = shell("dumpsys activity activities | grep -E 'topResumedActivity|mResumedActivity' | head -2")
    return out.strip()


def launch_main():
    shell(f"am start -W -n {PKG}/.MainActivity")
    time.sleep(2)


def to_main():
    for _ in range(6):
        if find(desc="Avvia chat", timeout=1.0) or find(text="Avvia chat", timeout=0.5):
            return
        back()
    launch_main()


def ensure_chat(name="Mario Rossi"):
    """Si riparte dalla chat anche se la prova precedente ha lasciato aperto un menu."""
    if find(desc="Invia", timeout=1.5) and not find(text="Risposte rapide", timeout=0.5):
        return
    open_chat(name)


def open_chat(name):
    to_main()
    tap(text=name, contains=True)
    need(desc="Invia", timeout=8)


# ---------- risultati ----------

RESULTS = []


def test(name):
    def deco(fn):
        def run():
            t0 = time.time()
            try:
                fn()
                RESULTS.append((name, "OK", ""))
                print(f"[OK]   {name}", flush=True)
            except Exception as e:
                msg = f"{type(e).__name__}: {e}"
                RESULTS.append((name, "FALLITO", msg))
                FAILED_ONCE.append(name)
                print(f"[FAIL] {name}: {msg}", flush=True)
                traceback.print_exc()
                safe = re.sub(r"[^a-z0-9]+", "-", name.lower())[:40]
                try:
                    # schermata al momento dell'errore, nel log (gli artefatti non sempre si possono scaricare)
                    print("       schermata:", top_activity().replace("\n", " "), flush=True)
                    for n in nodes():
                        if n["text"] or n["desc"]:
                            print(f"         {n['pkg'].split('.')[-1]} | {n['text'][:60]!r} | {n['desc'][:40]!r} | y={n['y']}", flush=True)
                    open(os.path.join(OUT, f"fallito-{safe}.xml"), "w").write(sh("exec-out", "cat /sdcard/ui.xml"))
                except Exception:
                    pass
                subprocess.run(f"adb exec-out screencap -p > '{os.path.join(OUT, f'fallito-{safe}.png')}'", shell=True)
            print(f"       ({time.time() - t0:.1f} s)", flush=True)
        run.__name__ = fn.__name__
        TESTS.append(run)
        return run
    return deco


TESTS = []
FAILED_ONCE = []
A = "5551234"   # contatto in rubrica: Mario Rossi
B = "5559876"   # numero sconosciuto


# ---------- prove ----------

@test("Installazione, ruolo di app SMS e avvio senza errori")
def t_install():
    sh("install", "-r", "-g", APK, check=True, timeout=180)
    for p in ["READ_CONTACTS", "READ_PHONE_STATE", "POST_NOTIFICATIONS", "SEND_SMS", "RECEIVE_SMS", "READ_SMS"]:
        shell(f"pm grant {PKG} android.permission.{p}")
    roles = ""
    for _ in range(5):
        out = shell(f"cmd role add-role-holder --user 0 android.app.role.SMS {PKG}") + shell(f"cmd role add-role-holder android.app.role.SMS {PKG} 0")
        time.sleep(2)
        roles = shell("cmd role get-role-holders --user 0 android.app.role.SMS")
        if PKG in roles:
            break
        print("ruolo SMS:", out.strip(), roles.strip(), flush=True)
    if PKG not in roles:
        # come farebbe l'utente: l'app chiede il ruolo all'avvio, si sceglie SMS Privato
        launch_main()
        tap(text="SMS Privato", timeout=8, pick=lowest)
        for b in ["Set as default", "SET AS DEFAULT", "Imposta come predefinita", "OK"]:
            if find(text=b, timeout=1):
                tap(text=b)
                break
        time.sleep(2)
        roles = shell("cmd role get-role-holders --user 0 android.app.role.SMS")
    assert PKG in roles, f"ruolo SMS non assegnato: {roles!r}"
    # contatto di prova per la risposta automatica e i nomi
    shell("content insert --uri content://com.android.contacts/raw_contacts --bind account_type:n: --bind account_name:n:")
    raw = shell("content query --uri content://com.android.contacts/raw_contacts --projection _id")
    rid = re.findall(r"_id=(\d+)", raw)[-1]
    shell(f"content insert --uri content://com.android.contacts/data --bind raw_contact_id:i:{rid} "
          "--bind mimetype:s:vnd.android.cursor.item/name --bind data1:s:'Mario Rossi'")
    shell(f"content insert --uri content://com.android.contacts/data --bind raw_contact_id:i:{rid} "
          f"--bind mimetype:s:vnd.android.cursor.item/phone_v2 --bind data1:s:{A} --bind data2:i:2")
    shell("logcat -c")
    launch_main()
    need(desc="Avvia chat", timeout=15)


@test("Togli il blocco degli screenshot (solo per le schermate del test)")
def t_screens():
    tap(desc="Altre opzioni", pick=highest)
    tap(text="Impostazioni")
    tap(text="Sicurezza e privacy")
    scroll_to(text="Blocca gli screenshot")
    tap(text="Blocca gli screenshot")
    to_main()


@test("SMS in arrivo: elenco con il nome del contatto e notifica")
def t_sms_in():
    sms_in(A, "Messaggio di prova alfa")
    sms_in(B, "Ciao sono uno sconosciuto")
    need(text="Mario Rossi", timeout=10)
    need(text="Messaggio di prova alfa", contains=True)
    notes = shell("dumpsys notification --noredact | grep -c 'pkg=org.smsprivato'")
    assert int(notes.strip() or "0") > 0, "nessuna notifica dell'app"


@test("Risposte rapide nel menu + della chat")
def t_quick():
    open_chat("Mario Rossi")
    need(text="Messaggio di prova alfa", timeout=8)
    tap(desc="Altre opzioni", pick=lowest)
    tap(text="Risposte rapide")
    tap(text="Sto arrivando")
    assert "Sto arrivando" in (edit_text() or "") or any(s in (edit_text() or "") for s in T("Sto arrivando")), f"campo: {edit_text()!r}"


@test("Annulla invio: Annulla rimette il testo nel campo")
def t_undo():
    ensure_chat()
    tap(desc="Invia", pick=lowest)
    tap(text="Annulla", timeout=4)
    time.sleep(1.5)
    txt = edit_text() or ""
    assert any(s in txt for s in T("Sto arrivando")), f"testo non ripristinato: {txt!r}"
    assert not find(text="In invio…", timeout=1), "il messaggio annullato è ancora nella chat"


@test("Invio dopo i 5 secondi di Annulla")
def t_send():
    ensure_chat()
    tap(desc="Invia", pick=lowest)
    need(text="Annulla", timeout=4)
    time.sleep(8)
    assert gone(text="Annulla", timeout=4), "la barra Annulla non sparisce"
    assert (edit_text() or "") in ("", *T("Messaggio")), f"campo non vuoto: {edit_text()!r}"
    bubbles = [n for n in nodes() if n["text"] in T("Sto arrivando")]
    assert bubbles, "messaggio inviato non visibile"
    assert not find(text="Non inviato", contains=True, timeout=1), "invio fallito"


@test("Selezione di un messaggio e stella")
def t_star():
    ensure_chat()
    m = need(text="Messaggio di prova alfa")
    long_press(m)
    need(desc="Annulla la selezione", timeout=4)
    tap(desc="Messaggio speciale")
    assert gone(desc="Annulla la selezione", timeout=4), "la selezione non si chiude"
    assert find(text="★", contains=True, timeout=4), "nessuna ★ sul messaggio"


@test("Cerca nella chat con conteggio dei risultati")
def t_search():
    ensure_chat()
    tap(desc="Altre opzioni", pick=highest)
    tap(text="Cerca nella conversazione")
    # si aspetta la tastiera: le lettere scritte mentre si apre arrivano in disordine
    time.sleep(2.5)
    # una lettera alla volta: scritte insieme sull'emulatore lento sono arrivate come "lafa"
    for c in "alfa":
        type_text(c)
    n = need(text="1", contains=True, timeout=5, pick=lambda ns: next((x for x in ns if re.fullmatch(r"1\D+1", x["text"])), ns[0]))
    assert re.fullmatch(r"1\D+1", n["text"]), f"conteggio inatteso: {n['text']!r}"
    back()   # chiude la tastiera
    if find(desc="Chiudi la ricerca", timeout=1):
        tap(desc="Chiudi la ricerca")


@test("Selezione multipla di messaggi ed eliminazione")
def t_multi_delete():
    ensure_chat()
    m = need(text="Sto arrivando")
    long_press(m)
    need(desc="Annulla la selezione", timeout=4)
    tap(desc="Elimina", pick=highest)
    tap(text="Elimina", pick=lowest)
    assert gone(text="Sto arrivando", timeout=6), "messaggio non eliminato"


@test("Dettagli: suono e vibrazione propri della chat")
def t_sound():
    ensure_chat()
    tap(text="Mario Rossi", pick=highest)
    tap(text="Suono e vibrazione")
    time.sleep(2)
    chans = shell("dumpsys notification | grep -c 'chat_'")
    for _ in range(3):
        if find(text="Suono e vibrazione", timeout=1):
            break
        back()
    assert int(chans.strip() or "0") > 0, "canale di notifica della chat non creato"
    need(text="Personalizzati per questa chat", timeout=4)


@test("Esporta la chat in testo")
def t_export():
    tap(text="Esporta la chat")
    tap(text="Testo (.txt)")
    tap(text="Scegli dove salvare")
    time.sleep(3)
    save = find(text="SAVE", timeout=6) or find(text="Save", timeout=1) or find(text="SALVA", timeout=1) or find(text="Salva", timeout=1)
    assert save, "selettore dei file non aperto"
    shell(f"input tap {save['x']} {save['y']}")
    time.sleep(3)
    files = shell("ls -1 /sdcard/Download/ 2>/dev/null")
    found = [f.strip() for f in files.splitlines() if f.strip().startswith("chat-") and f.strip().endswith(".txt")]
    assert found, f"file esportato non trovato: {files!r}"
    content = shell(f"cat '/sdcard/Download/{found[0]}'")
    print("       file esportato:", found[0], "|", content[:200].replace("\n", " / "), flush=True)
    assert "Messaggio di prova alfa" in content, "testo della chat mancante nel file"


@test("Messaggi speciali: pagina con il messaggio con la stella")
def t_starred_page():
    to_main()
    tap(desc="Altre opzioni", pick=highest)
    tap(text="Messaggi speciali")
    need(text="Messaggio di prova alfa", contains=True, timeout=6)
    back()


@test("Selezione di più chat, archivia e Annulla")
def t_multi_archive():
    to_main()
    a = need(text="Mario Rossi")
    long_press(a)
    need(desc="Annulla la selezione", timeout=4)
    tap(text=B, contains=True)
    need(text="2", timeout=3)
    tap(desc="Archivia")
    assert gone(text="Mario Rossi", timeout=4), "chat non archiviate"
    tap(text="Annulla", timeout=4)
    need(text="Mario Rossi", timeout=6)


@test("Chat nascoste: nascondi, riapri con sblocco, mostra di nuovo")
def t_hidden():
    to_main()
    long_press(need(text=B, contains=True))
    tap(desc="Altre opzioni", pick=highest)
    tap(text="Nascondi la chat")
    assert gone(text=B, contains=True, timeout=5), "chat ancora nell'elenco"
    tap(desc="Altre opzioni", pick=highest)
    tap(text="Chat nascoste")
    # emulatore senza blocco schermo: l'app avvisa e apre lo stesso
    if find(text="Apri", timeout=3):
        tap(text="Apri")
    need(text=B, contains=True, timeout=6)
    long_press(need(text=B, contains=True))
    tap(desc="Altre opzioni", pick=highest)
    tap(text="Mostra la chat nell'elenco")
    back()
    need(text=B, contains=True, timeout=6)


def open_sms_link():
    shell(f"am start -a android.intent.action.SENDTO -d sms:{B}")
    time.sleep(3)


def dismiss_prompt():
    """Annulla la richiesta di sistema: resta la schermata di sblocco dell'app. Il primo Indietro può
    chiudere solo la tastiera del PIN."""
    for _ in range(3):
        back()
        if find(text="Sblocca", timeout=3):
            return
    raise AssertionError("schermata di sblocco assente dopo aver annullato la richiesta")


def enter_pin():
    type_text("1234")
    shell("input keyevent KEYCODE_ENTER")
    time.sleep(3)


@test("Chat nascosta aperta da un link sms: chiede lo sblocco, anche tornando all'app")
def t_hidden_lock():
    secret = "Ciao sono uno sconosciuto"
    to_main()
    long_press(need(text=B, contains=True))
    tap(desc="Altre opzioni", pick=highest)
    tap(text="Nascondi la chat")
    assert gone(text=B, contains=True, timeout=5), "chat ancora nell'elenco"
    shell("input keyevent KEYCODE_HOME")
    shell("locksettings set-pin 1234")
    try:
        time.sleep(1)
        open_sms_link()
        assert not find(text=secret, timeout=2), "messaggi visibili senza sblocco"
        dismiss_prompt()
        assert not find(text=secret, timeout=1), "messaggi visibili dopo aver annullato"
        tap(text="Sblocca")
        time.sleep(2)
        enter_pin()
        need(text=secret, timeout=8)
        # in secondo piano si richiude, anche se Android non ha ancora fermato la schermata di prima
        shell("input keyevent KEYCODE_HOME")
        time.sleep(2)
        open_sms_link()
        assert not find(text=secret, timeout=1), "messaggi visibili tornando all'app"
        dismiss_prompt()
    finally:
        shell("locksettings clear --old 1234")
    launch_main()
    to_main()
    tap(desc="Altre opzioni", pick=highest)
    tap(text="Chat nascoste")
    if find(text="Apri", timeout=3):
        tap(text="Apri")
    long_press(need(text=B, contains=True, timeout=6))
    tap(desc="Altre opzioni", pick=highest)
    tap(text="Mostra la chat nell'elenco")
    back()
    need(text=B, contains=True, timeout=6)


def chat_channels():
    """Canali di notifica propri delle chat ancora attivi (visibili nelle impostazioni di Android)."""
    out = shell("dumpsys notification | grep \"mId='chat_\"")
    return [l for l in out.splitlines() if "mDeleted=false" in l]


@test("Chat nascosta con suono proprio: via il canale con il nome, torna quando si mostra")
def t_hidden_channel():
    to_main()
    assert chat_channels(), "serve una chat con suono proprio"
    long_press(need(text="Mario Rossi"))
    tap(desc="Altre opzioni", pick=highest)
    tap(text="Nascondi la chat")
    assert gone(text="Mario Rossi", timeout=5), "chat ancora nell'elenco"
    assert not chat_channels(), f"canale ancora presente: {chat_channels()}"
    sms_in(A, "Messaggio da nascosta")
    assert not chat_channels(), "canale ricreato da un messaggio in arrivo"
    time.sleep(8)  # la notifica a comparsa copre il menu ⋮ in alto: si aspetta che sparisca
    tap(desc="Altre opzioni", pick=highest)
    tap(text="Chat nascoste")
    if find(text="Apri", timeout=3):
        tap(text="Apri")
    long_press(need(text="Mario Rossi", timeout=6))
    tap(desc="Altre opzioni", pick=highest)
    tap(text="Mostra la chat nell'elenco")
    back()
    need(text="Mario Rossi", timeout=6)
    sms_in(A, "Messaggio di nuovo visibile")
    assert chat_channels(), "canale non ricreato dopo aver mostrato la chat"
    time.sleep(8)  # la notifica a comparsa copre il menu ⋮ in alto: si aspetta che sparisca


def pattern(s):
    """Testo con {0} -> espressioni regolari (italiano e lingua del telefono)."""
    return [re.escape(w).replace(re.escape("{0}"), r"(\d+)") for w in T(s)]


def need_number(s, timeout=15):
    end = time.time() + timeout
    while time.time() < end:
        for n in nodes():
            for p in pattern(s):
                m = re.search(p, n["text"])
                if m:
                    return int(m.group(1))
        time.sleep(0.6)
    raise AssertionError(f"non trovato: {s!r}")


def fill_passwords():
    for i in range(len([n for n in nodes() if n["cls"].endswith("EditText")])):
        f = sorted([n for n in nodes() if n["cls"].endswith("EditText")], key=lambda n: n["y"])[i]
        shell(f"input tap {f['x']} {f['y']}")
        time.sleep(1)
        type_text("password123")


@test("Backup con messaggi nel cestino: si esporta e si reimporta")
def t_backup_trash():
    to_main()
    tap(desc="Altre opzioni", pick=highest)
    tap(text="Cestino")
    assert not find(text="Il cestino è vuoto.", timeout=2), "serve almeno un messaggio nel cestino"
    to_main()
    tap(desc="Altre opzioni", pick=highest)
    tap(text="Impostazioni")
    tap(text="Backup cifrato")
    tap(text="Esporta backup")
    fill_passwords()
    tap(text="Scegli dove salvare")
    time.sleep(3)
    save = next((n for n in nodes() if n["text"].lower() in ("save", "salva")), None)
    assert save, "selettore dei file non aperto"
    shell(f"input tap {save['x']} {save['y']}")
    saved = need_number("Backup salvato: {0} messaggi.")
    assert saved > 0, "backup vuoto"
    tap(text="OK")
    tap(text="Importa backup")
    time.sleep(3)
    f = need(text=".spbk", contains=True, timeout=8)
    shell(f"input tap {f['x']} {f['y']}")
    time.sleep(2)
    fill_passwords()
    tap(text="Apri")
    listed = need_number("{0} messaggi. Quelli già presenti non vengono duplicati.")
    assert listed == saved, f"messaggi nel file: {listed}, salvati: {saved}"
    tap(text="Importa")
    # stesso telefono: tutti doppioni, ma l'importazione riesce (prima falliva con il cestino non vuoto)
    assert need_number("{0} messaggi importati") == 0
    tap(text="OK")
    to_main()


@test("Fissa in alto e scorciatoia dell'icona")
def t_shortcut():
    to_main()
    long_press(need(text="Mario Rossi"))
    tap(desc="Altre opzioni", pick=highest)
    tap(text="Fissa in alto")
    time.sleep(2)
    out = shell(f"dumpsys shortcut | grep -A2 'Package: {PKG}' ; dumpsys shortcut | grep -c 'id=t_'")
    assert re.search(r"^\s*[1-9]\d*\s*$", out.strip().splitlines()[-1]), f"scorciatoia della chat assente: {out[-300:]!r}"


@test("Risposta automatica: accesa dalle impostazioni, risponde al contatto")
def t_autoreply():
    to_main()
    tap(desc="Altre opzioni", pick=highest)
    tap(text="Impostazioni")
    tap(text="Messaggi")
    rows = None
    for _ in range(8):
        rows = find_all(text="Risposta automatica")
        if len(rows) >= 2:
            break
        shell("input swipe 540 1700 540 900 400")
        time.sleep(0.6)
    assert rows and len(rows) >= 2, "riga Risposta automatica non trovata"
    r = rows[-1]
    shell(f"input tap {r['x']} {r['y']}")
    time.sleep(1)
    tap(text="1 ora")
    to_main()
    need(text="Risposta automatica attiva", timeout=5)
    sms_in(A, "Ci sei")
    time.sleep(6)
    open_chat("Mario Rossi")
    need(text="Sto guidando, ti rispondo appena posso.", timeout=10)
    # un secondo SMS nelle 6 ore non riceve un'altra risposta
    sms_in(A, "Ci sei ancora")
    time.sleep(6)
    n = len(find_all(text="Sto guidando, ti rispondo appena posso."))
    assert n == 1, f"risposte automatiche inviate: {n}"
    to_main()
    tap(text="Risposta automatica attiva")
    assert gone(text="Risposta automatica attiva", timeout=4)


@test("Backup automatico: pagina e selettore della cartella")
def t_backup_page():
    to_main()
    tap(desc="Altre opzioni", pick=highest)
    tap(text="Impostazioni")
    tap(text="Backup cifrato")
    n = scroll_to(text="Scegli una cartella e una password")
    shell(f"input tap {n['x']} {n['y']}")
    time.sleep(3)
    top = top_activity()
    assert "documentsui" in top or "DocumentsUI" in top, f"selettore cartella non aperto: {top!r}"
    back()
    to_main()


def in_blocked_page(number):
    """Impostazioni › Numeri bloccati (l'elenco di Android si legge solo dall'app SMS, non da adb)."""
    to_main()
    tap(desc="Altre opzioni", pick=highest)
    tap(text="Impostazioni")
    tap(text="Sicurezza e privacy")
    n = scroll_to(text="Numeri bloccati")
    shell(f"input tap {n['x']} {n['y']}")
    need(text="Aggiungi un numero", timeout=6)
    found = find(text=number, timeout=2) is not None
    to_main()
    return found


def row_menu(name):
    long_press(need(text=name, contains=True, timeout=6))
    tap(desc="Altre opzioni", pick=highest)


@test("Sposta nello spam: chiede se bloccare il numero, poi Non è spam lo sblocca")
def t_spam_block():
    to_main()
    row_menu(B)
    tap(text="Sposta nello spam")
    need(text="Spostare la conversazione nello spam?", timeout=4)
    box = next((n for n in nodes() if n["cls"].endswith("CheckBox")), None)
    assert box and B in box["text"], f"casella del blocco assente: {box!r}"
    shell(f"input tap {box['x']} {box['y']}")
    time.sleep(0.5)
    assert any(n["checked"] and B in n["text"] for n in nodes()), "casella del blocco non selezionata"
    tap(text="Sposta nello spam")
    assert gone(text=B, contains=True, timeout=6), "chat ancora nell'elenco"
    assert in_blocked_page(B), "numero non bloccato"
    sms_in(B, "Messaggio da bloccato")
    tap(desc="Altre opzioni", pick=highest)
    tap(text="Spam")
    need(text=B, contains=True, timeout=6)
    assert not find(text="Messaggio da bloccato", contains=True, timeout=1), "messaggio arrivato da un numero bloccato"
    row_menu(B)
    need(text="Sblocca numero", timeout=4)
    tap(text="Non è spam")
    need(text="Togliere la conversazione dallo spam?", timeout=4)
    # la casella "Sblocca anche" è già selezionata
    tap(text="Non è spam")
    time.sleep(1.5)
    assert not in_blocked_page(B), "numero ancora bloccato"
    need(text=B, contains=True, timeout=6)
    sms_in(B, "Messaggio dopo lo sblocco")
    need(text="Messaggio dopo lo sblocco", contains=True, timeout=10)
    time.sleep(8)  # la notifica a comparsa copre il menu ⋮ in alto: si aspetta che sparisca


@test("Spam senza blocco: con la casella vuota il numero non si blocca")
def t_spam_only():
    to_main()
    row_menu(B)
    tap(text="Sposta nello spam")
    need(text="Spostare la conversazione nello spam?", timeout=4)
    tap(text="Sposta nello spam")
    assert gone(text=B, contains=True, timeout=6), "chat ancora nell'elenco"
    assert not in_blocked_page(B), "numero bloccato senza averlo scelto"
    tap(desc="Altre opzioni", pick=highest)
    tap(text="Spam")
    row_menu(B)
    tap(text="Non è spam")
    to_main()
    need(text=B, contains=True, timeout=6)


@test("Dettagli della chat: Blocca numero e Sblocca numero")
def t_block_details():
    open_chat(B)
    tap(text=B, contains=True, pick=highest)
    scroll_to(text="Blocca numero")
    tap(text="Blocca numero")
    need(text="Sblocca numero", timeout=4)
    tap(text="Sblocca numero")
    need(text="Blocca numero", timeout=4)
    assert not in_blocked_page(B), "numero ancora bloccato"


@test("Nessun arresto anomalo dell'app nel log")
def t_crash():
    log = shell("logcat -d -b crash")
    log += shell("logcat -d | grep -A20 'FATAL EXCEPTION' | head -80")
    bad = [l for l in log.splitlines() if PKG in l or "smsprivato" in l]
    bad += [f"non risponde: {t}" for t in ANR if "SMS Privato" in t]
    if ANR:
        print("finestre 'non risponde' chiuse durante la prova:", ANR, flush=True)
    assert not bad, "\n".join(bad[:20])


def main():
    global LANG
    loc = (shell("getprop persist.sys.locale").strip() or shell("getprop ro.product.locale").strip() or "en").split("-")[0]
    LANG = load(loc) if loc != "it" else {}
    for it_text, i in IT.items():
        if "\n" in it_text and i in LANG:
            for a, b in zip(it_text.split("\n"), LANG[i].split("\n")):
                LINES.setdefault(a, b)
    print("Lingua del telefono:", loc, "| Android", shell("getprop ro.build.version.release").strip())
    shell("settings put global window_animation_scale 0")
    shell("settings put global transition_animation_scale 0")
    shell("settings put global animator_duration_scale 0")
    for i, t in enumerate(TESTS):
        t()
        if i == 0 and RESULTS[0][1] != "OK":
            print("Installazione non riuscita: prove successive saltate", flush=True)
            break
    ver = shell("getprop ro.build.version.release").strip()
    ok = sum(1 for r in RESULTS if r[1] == "OK")
    lines = [f"## Prova su Android {ver}: {ok}/{len(RESULTS)} OK", "", "| Prova | Esito | Dettaglio |", "|---|---|---|"]
    for n, s, d in RESULTS:
        lines.append(f"| {n} | {s} | {d.replace('|', '/').replace(chr(10), ' ')[:300]} |")
    rep = "\n".join(lines) + "\n"
    open(os.path.join(OUT, "resoconto.md"), "w").write(rep)
    if os.environ.get("GITHUB_STEP_SUMMARY"):
        open(os.environ["GITHUB_STEP_SUMMARY"], "a").write(rep)
    print(rep)
    sys.exit(0 if ok == len(RESULTS) else 1)


if __name__ == "__main__":
    main()
