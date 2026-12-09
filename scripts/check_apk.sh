#!/usr/bin/env bash
# Controlli di sicurezza sull'APK finale: la build fallisce se qualcosa cambia di nascosto.
set -euo pipefail
APK="$1"
AAPT2=$(ls "$ANDROID_HOME"/build-tools/*/aapt2 | sort -V | tail -1)
perms=$("$AAPT2" dump permissions "$APK")
echo "$perms"
fail=0

# 1. mai accesso alla rete
for p in android.permission.INTERNET android.permission.ACCESS_NETWORK_STATE android.permission.ACCESS_WIFI_STATE; do
  if grep -q "name='$p'" <<<"$perms"; then echo "::error::permesso vietato nell'APK: $p"; fail=1; fi
done

# 2. solo i permessi previsti (un permesso nuovo va approvato aggiungendolo qui)
allowed="SEND_SMS RECEIVE_SMS READ_SMS RECEIVE_MMS RECEIVE_WAP_PUSH READ_CONTACTS READ_PHONE_STATE POST_NOTIFICATIONS
USE_BIOMETRIC SCHEDULE_EXACT_ALARM RECEIVE_BOOT_COMPLETED DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"
while read -r name; do
  short=${name##*.}
  if ! grep -qw "$short" <<<"$allowed"; then echo "::error::permesso non previsto: $name"; fail=1; fi
done < <(grep -o "uses-permission: name='[^']*'" <<<"$perms" | cut -d"'" -f2)

# 3. componenti esportati: solo quelli protetti da un permesso di sistema, più le activity
#    che il ruolo di app SMS richiede (apertura da link sms:/smsto: e condivisione di testo)
tree=$("$AAPT2" dump xmltree --file AndroidManifest.xml "$APK")
python3 - "$tree" <<'PY' || fail=1
import re, sys
tree = sys.argv[1]
PROTECTED = {"android.intent.action.BOOT_COMPLETED", "android.intent.action.MY_PACKAGE_REPLACED", "android.intent.action.LOCKED_BOOT_COMPLETED"}
blocks = re.split(r"\n(?=\s*E: (?:activity|service|receiver|provider|activity-alias) )", tree)
bad = []
for b in blocks:
    m = re.match(r"\s*E: (activity|service|receiver|provider|activity-alias) ", b)
    if not m:
        continue
    name = re.search(r'android:name\([^)]*\)="([^"]+)"', b)
    name = name.group(1) if name else "?"
    exported = re.search(r'android:exported\([^)]*\)=(true|\(type 0x12\)0xffffffff)', b) is not None
    perm = re.search(r'android:permission\([^)]*\)="android\.permission\.(BIND_[A-Z_]+|BROADCAST_SMS|BROADCAST_WAP_PUSH|SEND_RESPOND_VIA_MESSAGE)"', b) is not None
    # RECEIVE_BOOT_COMPLETED non protegge (lo può avere qualsiasi app). Un ricevitore senza permesso è
    # ammesso solo se ascolta esclusivamente azioni protette, che solo il sistema può inviare.
    actions = re.findall(r'E: action[^\n]*\n\s*A: [^\n]*?android:name\([^)]*\)="([^"]+)"', b)
    system_only = m.group(1) == "receiver" and actions and set(actions) <= PROTECTED
    public_ui = m.group(1) == "activity" and name.endswith((".MainActivity", ".ConversationActivity", ".NewMessageActivity"))
    if exported and not perm and not public_ui and not system_only:
        bad.append(f"{m.group(1)} {name}")
for x in bad:
    print(f"::error::componente esportato senza protezione: {x}")
sys.exit(1 if bad else 0)
PY

# 4. niente backup dei dati e nessuna modalità di debug
grep -Eq 'android:debuggable\(0x0101000f\)=(true|\(type 0x12\)0xffffffff)' <<<"$tree" && { echo "::error::APK debuggable"; fail=1; }
grep -Eq 'android:allowBackup\(0x01010280\)=(true|\(type 0x12\)0xffffffff)' <<<"$tree" && { echo "::error::backup consentito"; fail=1; }
grep -q 'android:dataExtractionRules' <<<"$tree" || { echo "::error::manca il blocco del trasferimento dati tra telefoni (dataExtractionRules)"; fail=1; }

[ $fail -eq 0 ] && echo "Controlli APK superati"
exit $fail
