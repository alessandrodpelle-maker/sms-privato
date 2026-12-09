package org.smsprivato

import android.app.Dialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar

/**
 * Foto, video e audio degli MMS. Il contenuto si decifra solo in memoria: anteprime e riproduzione
 * leggono dai byte (MediaDataSource), senza file in chiaro e senza app esterne.
 */
object Media {
    fun isVideo(mime: String) = mime.startsWith("video/")
    fun isAudio(mime: String) = mime.startsWith("audio/")
    fun isVisual(a: Attachment) = a.isImage || isVideo(a.mime)
    fun isPlayable(a: Attachment) = isVideo(a.mime) || isAudio(a.mime)

    /** Allegati che si aprono a schermo intero (non il testo né il segnaposto da scaricare). */
    fun viewable(list: List<Attachment>) = list.filter { it.isImage || isPlayable(it) }

    /** I byte di un allegato come sorgente per MediaPlayer e MediaMetadataRetriever. */
    class Bytes(private val b: ByteArray) : MediaDataSource() {
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (position >= b.size) return -1
            val n = minOf(size.toLong(), b.size - position).toInt()
            System.arraycopy(b, position.toInt(), buffer, offset, n)
            return n
        }
        override fun getSize() = b.size.toLong()
        override fun close() {}
    }

    /** Primo fotogramma di un video, ridotto a circa [max] pixel sul lato lungo. */
    fun videoFrame(bytes: ByteArray, max: Int): Bitmap? {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(Bytes(bytes))
            val f = r.getFrameAtTime(0) ?: return null
            val scale = max.toFloat() / maxOf(f.width, f.height)
            if (scale >= 1f) f else Bitmap.createScaledBitmap(f, (f.width * scale).toInt().coerceAtLeast(1), (f.height * scale).toInt().coerceAtLeast(1), true).also { f.recycle() }
        } catch (e: Exception) {
            null
        } finally {
            runCatching { r.release() }
        }
    }

    /** Durata in millisecondi di un audio o video, 0 se non leggibile. */
    fun durationMs(bytes: ByteArray): Long {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(Bytes(bytes))
            r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } catch (e: Exception) {
            0L
        } finally {
            runCatching { r.release() }
        }
    }

    fun clock(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0)
        return "%d:%02d".format(s / 60, s % 60)
    }

    /** Il file è più grande dello spazio rimasto nell'MMS. */
    class TooBig : Exception()

    /** Legge al massimo [max] byte; oltre lancia [TooBig] (senza tenere in memoria il resto). */
    fun readLimited(ctx: Context, uri: Uri, max: Int): ByteArray {
        val input = ctx.contentResolver.openInputStream(uri) ?: throw java.io.IOException("non leggibile")
        input.use { s ->
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = s.read(buf)
                if (n < 0) break
                if (out.size() + n > max) { buf.fill(0); throw TooBig() }
                out.write(buf, 0, n)
            }
            buf.fill(0)
            return out.toByteArray()
        }
    }

    /** Nome del file scelto, per il destinatario (senza percorso). */
    fun displayName(ctx: Context, uri: Uri): String = runCatching {
        ctx.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull().orEmpty().substringAfterLast('/').take(60)
}

/**
 * Foto, video e audio di un messaggio a schermo intero, uno alla volta con le frecce.
 * La finestra è sempre protetta dagli screenshot; alla chiusura i byte decifrati si azzerano.
 */
fun BaseActivity.openMedia(items: List<Attachment>, start: Int) {
    if (items.isEmpty()) return
    val white = 0xFFFFFFFF.toInt()
    val stage = FrameLayout(this)
    val counter = text("", 14f, white, medium = true)
    fun navButton(res: Int, desc: String, rotate: Float = 0f) = icon(res, white).apply {
        contentDescription = desc
        rotation = rotate
        setPadding(dp(12), dp(12), dp(12), dp(12))
        layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
        background = ripple(0x33FFFFFF, null, oval(white))
    }
    val close = navButton(R.drawable.ic_close, tr("Chiudi"))
    val prev = navButton(R.drawable.ic_arrow_back, tr("Precedente"))
    val next = navButton(R.drawable.ic_arrow_back, tr("Successivo"), 180f)
    val top = hbox(close, counter).apply {
        setPadding(dp(4), dp(8), dp(16), dp(8))
        counter.setPadding(dp(8), 0, 0, 0)
        setBackgroundColor(0x66000000)
    }
    val nav = hbox(prev, View(this).apply { layoutParams = lp(0, 1, 1f) }, next).apply { setPadding(dp(8), dp(8), dp(8), dp(24)) }
    val root = FrameLayout(this).apply {
        setBackgroundColor(0xFF000000.toInt())
        addView(stage, FrameLayout.LayoutParams(MATCH, MATCH))
        addView(top, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.TOP))
        addView(nav, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM))
    }
    val d = Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
    d.setContentView(root)

    val ui = Handler(Looper.getMainLooper())
    var player: MediaPlayer? = null
    var data: ByteArray? = null
    var tick: Runnable? = null
    var idx = start.coerceIn(0, items.size - 1)

    fun release() {
        tick?.let { ui.removeCallbacks(it) }
        tick = null
        player?.let { runCatching { it.release() } }
        player = null
        data?.fill(0)
        data = null
        stage.removeAllViews()
    }

    /** Lettore per video (su una TextureView) o audio (pulsante e barra di avanzamento). */
    fun play(a: Attachment, b: ByteArray) {
        val mp = MediaPlayer()
        player = mp
        data = b
        val toggle = icon(R.drawable.ic_play, white, 40).apply {
            contentDescription = tr("Riproduci")
            setPadding(dp(16), dp(16), dp(16), dp(16))
            background = oval(0x66000000)
            layoutParams = LinearLayout.LayoutParams(dp(72), dp(72))
        }
        val bar = SeekBar(this).apply { isEnabled = false }
        val time = text("0:00", 13f, white)
        fun sync() {
            val playing = runCatching { mp.isPlaying }.getOrDefault(false)
            toggle.setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
            toggle.contentDescription = if (playing) tr("Pausa") else tr("Riproduci")
        }
        toggle.setOnClickListener {
            runCatching { if (mp.isPlaying) mp.pause() else mp.start() }
            sync()
        }
        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) { if (fromUser) runCatching { mp.seekTo(p) } }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })
        val controls = hbox(toggle, bar, time).apply {
            bar.layoutParams = lp(0, WRAP, 1f)
            time.setPadding(dp(8), 0, 0, 0)
            setPadding(dp(16), 0, dp(24), dp(88))
        }
        val video = Media.isVideo(a.mime)
        if (video) {
            val tv = TextureView(this)
            stage.addView(tv, FrameLayout.LayoutParams(MATCH, MATCH, Gravity.CENTER))
            tv.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) { runCatching { mp.setSurface(Surface(st)) } }
                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
                override fun onSurfaceTextureDestroyed(st: SurfaceTexture) = true
                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
            }
            mp.setOnVideoSizeChangedListener { _, vw, vh ->
                if (vw <= 0 || vh <= 0) return@setOnVideoSizeChangedListener
                val sw = stage.width.toFloat(); val sh = stage.height.toFloat()
                val k = minOf(sw / vw, sh / vh)
                tv.layoutParams = FrameLayout.LayoutParams((vw * k).toInt(), (vh * k).toInt(), Gravity.CENTER)
            }
            tv.setOnClickListener { toggle.performClick() }
        } else {
            val art = icon(R.drawable.ic_audio, white, 96)
            stage.addView(art, FrameLayout.LayoutParams(dp(96), dp(96), Gravity.CENTER))
            art.contentDescription = a.name.ifBlank { tr("Audio") }
        }
        stage.addView(controls, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM))
        mp.setOnErrorListener { _, _, _ -> toast(tr("Impossibile riprodurre questo file")); true }
        mp.setOnPreparedListener {
            bar.max = it.duration.coerceAtLeast(1)
            bar.isEnabled = true
            it.start()
            sync()
        }
        mp.setOnCompletionListener { sync() }
        val t = object : Runnable {
            override fun run() {
                if (player !== mp) return
                runCatching {
                    bar.progress = mp.currentPosition
                    time.text = Media.clock(mp.currentPosition.toLong()) + " / " + Media.clock(mp.duration.toLong())
                }
                ui.postDelayed(this, 250)
            }
        }
        tick = t
        ui.post(t)
        runCatching {
            mp.setDataSource(Media.Bytes(b))
            mp.prepareAsync()
        }.onFailure { toast(tr("Impossibile riprodurre questo file")) }
    }

    fun show(i: Int) {
        release()
        idx = i
        counter.text = if (items.size > 1) "${i + 1} / ${items.size}" else ""
        prev.visibility = if (i > 0) View.VISIBLE else View.INVISIBLE
        next.visibility = if (i < items.size - 1) View.VISIBLE else View.INVISIBLE
        val a = items[i]
        val max = maxOf(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels)
        MsgStore.run(this, { MsgStore.attachment(a.file) ?: ByteArray(0) }) { b ->
            if (!d.isShowing || idx != i) { b.fill(0); return@run }
            if (b.isEmpty()) { toast(tr("Allegato non leggibile")); return@run }
            if (a.isImage) {
                val bmp = ConversationActivity.decodeSampled(b, max)
                b.fill(0)
                stage.addView(ImageView(this).apply {
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    setImageBitmap(bmp)
                    contentDescription = tr("Foto")
                }, FrameLayout.LayoutParams(MATCH, MATCH))
            } else {
                play(a, b)
            }
        }
    }

    close.setOnClickListener { d.dismiss() }
    prev.setOnClickListener { if (idx > 0) show(idx - 1) }
    next.setOnClickListener { if (idx < items.size - 1) show(idx + 1) }
    d.setOnDismissListener { release() }
    d.showSafe(true)
    show(idx)
}
