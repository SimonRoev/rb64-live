package de.rb64.live

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Kurzes Protokoll der Fahrtaufzeichnung auf dem Handy (Start, Korrekturen, Einstieg, Ende, Verwerfen mit Grund).
 * Nur Zugnummern, Bahnhofsnamen und Uhrzeiten - keine Koordinaten. Bleibt auf dem Handy; mitgeschickt wird es nur
 * zusammen mit einem Absturzbericht, den du selbst absendest. Damit laesst sich nachvollziehen, warum eine Fahrt fehlt.
 */
object RideLog {
    private const val MAX_BYTES = 64_000L
    private const val KEEP_LINES = 300
    private val fmt = SimpleDateFormat("dd.MM. HH:mm:ss", Locale.GERMANY)

    private fun file(ctx: Context) = File(ctx.applicationContext.filesDir, "ride_log.txt")

    @Synchronized
    fun add(ctx: Context, msg: String) {
        Log.i("RideLog", msg)
        runCatching {
            val f = file(ctx)
            f.appendText("${fmt.format(Date())} $msg\n")
            if (f.length() > MAX_BYTES) f.writeText(f.readLines().takeLast(KEEP_LINES).joinToString("\n", postfix = "\n"))
            // Kopie im app-eigenen Ordner (Android/data/de.rb64.live/files): andere Apps kommen nicht heran, aber per
            // USB-Kabel (adb) laesst sie sich lesen, ohne die App zu debuggen
            ctx.applicationContext.getExternalFilesDir(null)?.let { f.copyTo(File(it, "ride_log.txt"), overwrite = true) }
        }
    }

    /** Die letzten [n] Eintraege (aelteste zuerst). */
    @Synchronized
    fun tail(ctx: Context, n: Int): String =
        runCatching { file(ctx).readLines().takeLast(n).joinToString("\n") }.getOrDefault("")
}
