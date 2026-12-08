package org.smsprivato

import android.content.Context
import android.telephony.TelephonyManager
import java.util.Locale

/**
 * Paese di utilizzo e prefisso internazionale. Predefinito: il paese della SIM
 * (non quello della rete, così in roaming non cambia nulla). Nessun permesso richiesto.
 */
object Country {
    /** Codice ISO → prefisso internazionale (senza +). */
    private val CODES: Map<String, String> by lazy {
        ("ad376 ae971 af93 ag1 ai1 al355 am374 ao244 ar54 as1 at43 au61 aw297 ax358 az994 ba387 bb1 bd880 be32 bf226 " +
            "bg359 bh973 bi257 bj229 bm1 bn673 bo591 br55 bs1 bt975 bw267 by375 bz501 ca1 cd243 cf236 cg242 ch41 ci225 " +
            "cl56 cm237 cn86 co57 cr506 cu53 cv238 cw599 cy357 cz420 de49 dj253 dk45 dm1 do1 dz213 ec593 ee372 eg20 er291 " +
            "es34 et251 fi358 fj679 fo298 fr33 ga241 gb44 gd1 ge995 gf594 gg44 gh233 gi350 gl299 gm220 gn224 gp590 gq240 " +
            "gr30 gt502 gu1 gw245 gy592 hk852 hn504 hr385 ht509 hu36 id62 ie353 il972 im44 in91 iq964 ir98 is354 it39 je44 " +
            "jm1 jo962 jp81 ke254 kg996 kh855 km269 kn1 kp850 kr82 kw965 ky1 kz7 la856 lb961 lc1 li423 lk94 lr231 ls266 " +
            "lt370 lu352 lv371 ly218 ma212 mc377 md373 me382 mg261 mk389 ml223 mm95 mn976 mo853 mq596 mr222 ms1 mt356 mu230 " +
            "mv960 mw265 mx52 my60 mz258 na264 nc687 ne227 ng234 ni505 nl31 no47 np977 nz64 om968 pa507 pe51 pf689 pg675 " +
            "ph63 pk92 pl48 pm508 pr1 ps970 pt351 py595 qa974 re262 ro40 rs381 ru7 rw250 sa966 sc248 sd249 se46 sg65 si386 " +
            "sk421 sl232 sm378 sn221 so252 sr597 ss211 sv503 sx1 sy963 sz268 tc1 td235 tg228 th66 tj992 tm993 tn216 to676 " +
            "tr90 tt1 tw886 tz255 ua380 ug256 us1 uy598 uz998 va39 vc1 ve58 vg1 vi1 vn84 ye967 yt262 za27 zm260 zw263")
            .split(' ').associate { it.substring(0, 2) to it.substring(2) }
    }

    /** Paese della SIM, o null se non c'è SIM. */
    fun simIso(ctx: Context): String? = runCatching {
        ctx.getSystemService(TelephonyManager::class.java)?.simCountryIso?.lowercase()?.takeIf { it.length == 2 }
    }.getOrNull()

    fun codeOf(iso: String): String? = CODES[iso.lowercase()]

    /** Nome del paese nella lingua del telefono. */
    fun name(iso: String): String = Locale("", iso.uppercase()).displayCountry.ifEmpty { iso.uppercase() }

    /** Tutti i paesi, ordinati per nome: (iso, nome, prefisso). */
    fun all(): List<Triple<String, String, String>> =
        CODES.map { (iso, cc) -> Triple(iso, name(iso), cc) }.sortedBy { it.second }

    /** Paese in uso: quello scelto a mano, altrimenti quello della SIM, altrimenti l'Italia. */
    fun currentIso(ctx: Context): String {
        val p = Prefs(ctx)
        return p.country.ifEmpty { simIso(ctx)?.takeIf { CODES.containsKey(it) } ?: p.lastAutoCountry }
    }

    /** Prefisso in uso (senza +). Ricorda l'ultimo paese rilevato per quando manca la SIM. */
    fun code(ctx: Context): String {
        val p = Prefs(ctx)
        if (p.country.isEmpty()) {
            simIso(ctx)?.takeIf { CODES.containsKey(it) && it != p.lastAutoCountry }?.let { p.lastAutoCountry = it }
        }
        return codeOf(currentIso(ctx)) ?: "39"
    }
}
