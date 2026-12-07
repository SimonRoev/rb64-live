package de.rb64.live

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Absturzbericht: Bei einem Absturz wird der Fehler (Stacktrace, App-Version, ob gerade eine Fahrt lief, die letzten
 * Fahrt-Ereignisse) auf dem Handy gespeichert. Beim naechsten Oeffnen fragt die App, ob du ihn senden moechtest -
 * gesendet wird nur auf Antippen, ueber denselben anonymen Weg wie Feedback (keine Koordinaten, kein Name).
 */
object CrashReport {
    private const val MAX_TEXT = 4000            // Grenze der Firestore-Regel fuer Feedback
    private fun file(ctx: Context) = File(ctx.applicationContext.filesDir, "crash_last.json")

    data class Report(val time: Long, val version: String, val text: String)

    /** Einmal in Application.onCreate: eigenen Handler vor den bisherigen (Android-Standard: App beenden) haengen. */
    fun install(ctx: Context) {
        val app = ctx.applicationContext
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            // laufende Fahrt zuerst sichern: Android startet die Aufzeichnung danach neu und setzt dort fort
            runCatching { de.rb64.live.ride.RideStore.saveNow(app) }
            runCatching { save(app, t, e) }
            prev?.uncaughtException(t, e)
        }
    }

    private fun save(ctx: Context, t: Thread, e: Throwable) {
        val sw = StringWriter()
        e.printStackTrace(PrintWriter(sw))
        val riding = runCatching { de.rb64.live.ride.RideStore.state.value != null }.getOrDefault(false)
        RideLog.add(ctx, "Absturz: ${e.javaClass.name}: ${e.message?.take(120)}")
        val o = JSONObject()
            .put("t", System.currentTimeMillis())
            .put("v", "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            .put("thread", t.name)
            .put("riding", riding)
            .put("trace", sw.toString().take(20_000))
            .put("log", RideLog.tail(ctx, 25))
        file(ctx).writeText(o.toString())          // synchron: der Prozess endet gleich danach
    }

    /** Noch nicht gesendeter oder verworfener Bericht. */
    fun pending(ctx: Context): Report? = runCatching {
        val o = JSONObject(file(ctx).readText())
        Report(o.getLong("t"), o.optString("v"), text(o))
    }.getOrNull()

    fun clear(ctx: Context) { file(ctx).delete() }

    /** Lesbarer Bericht, gekuerzt auf die Feedback-Grenze: Kopf, wichtige Stacktrace-Zeilen, Fahrtprotokoll. */
    private fun text(o: JSONObject): String {
        val time = SimpleDateFormat("dd.MM.yyyy HH:mm:ss", Locale.GERMANY).format(Date(o.getLong("t")))
        val head = "Absturz ${o.optString("v")} · $time · Thread ${o.optString("thread")} · " +
            "Fahrt lief: ${if (o.optBoolean("riding")) "ja" else "nein"}"
        // Compose-Ansichtskette ("Composition stack", im Release nur Gruppenschluessel) kurz schreiben, damit
        // moeglichst viel davon in die Grenze passt; tools/retrace.py liest auch die Kurzform
        val compose = Regex("""^\s*at [$][$]compose\.m[$](-?\d+)\(SourceFile:\d+\)""")
        val lines = o.optString("trace").lines().map { l ->
            compose.find(l)?.let { "\tat \$\$compose.m\$" + it.groupValues[1] + "()" } ?: l
        }
        // erste Zeilen vollstaendig, danach nur die Ursachen ("Caused by") mit ihren ersten Zeilen
        val keep = mutableListOf<String>()
        // dazu Ursachen ("Caused by") und Zusatzspuren ("Suppressed", z. B. Compose: welche Ansicht) mit ihren ersten Zeilen
        fun isHead(l: String) = l.trimStart().startsWith("Caused by") || l.trimStart().startsWith("Suppressed:")
        lines.forEachIndexed { i, l ->
            val causeStart = lines.subList(0, i + 1).indexOfLast { isHead(it) }
            val more = if (causeStart >= 0 && "Composition stack" in lines[causeStart]) 40 else 14
            if (i < 18 || isHead(l) || (causeStart >= 0 && i - causeStart <= more)) keep += l.trimEnd()
        }
        val log = o.optString("log").takeLast(900)
        val trace = keep.joinToString("\n").take(MAX_TEXT - head.length - log.length - 60)
        return (head + "\n\n" + trace + if (log.isNotBlank()) "\n\n--- Fahrtprotokoll ---\n$log" else "").take(MAX_TEXT)
    }

    fun send(ctx: Context, r: Report, onDone: (Boolean) -> Unit) =
        Cloud.sendFeedback(ctx, r.text, true, "crash ${r.version}".take(300)) { ok ->
            if (ok) clear(ctx)
            onDone(ok)
        }
}
