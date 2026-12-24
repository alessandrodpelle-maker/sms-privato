package org.smsprivato

import android.app.Application
import android.app.role.RoleManager
import android.content.Context

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashReporter.install(this)
        Anim.level = Prefs(this).animations
        AppLock.install(this)
        I18n.ensure(this)
        // i canali si ricreano solo al primo avvio o se è cambiata la lingua
        val prefs = getSharedPreferences("startup", MODE_PRIVATE)
        if (prefs.getString("channels_lang", null) != I18n.lang) {
            Notifier.createChannels(this)
            prefs.edit().putString("channels_lang", I18n.lang).apply()
        }
        // libreria Rust e archivio si preparano in parallelo alla prima schermata
        MsgStore.run(this, { true })
        MsgStore.applyRetention(this)
        // allegati orfani e file di scambio MMS rimasti da sessioni interrotte
        MsgStore.run(this, { NativeCore.storeCleanAttachments(); Mms.cleanup(this); true })
        // invii pianificati scaduti mentre l'app era chiusa (o sveglia persa)
        Thread({ Scheduler.sendDue(this) }, "sms-scheduled").start()
        Thread({ Notifier.removeHiddenChannels(this) }, "canali").start()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            Avatars.clear()
            Contacts.clearCache()
        }
    }

    companion object {
        fun isDefaultSmsApp(ctx: Context): Boolean =
            ctx.getSystemService(RoleManager::class.java)?.isRoleHeld(RoleManager.ROLE_SMS) == true
    }
}
