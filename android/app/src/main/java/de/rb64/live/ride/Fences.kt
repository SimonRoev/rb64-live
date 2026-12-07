package de.rb64.live.ride

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Log
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofencingEvent
import com.google.android.gms.location.GeofencingRequest
import com.google.android.gms.location.LocationServices
import de.rb64.live.Notifier
import de.rb64.live.R
import de.rb64.live.Repo
import de.rb64.live.Settings
import de.rb64.live.statusShort
import java.util.Calendar

/**
 * Geofences um Haeger (100 m), Muenster Hbf (250 m) und Burgsteinfurt (150 m).
 * Bist du ~1 min dort, schlaegt eine leise Benachrichtigung "Ich fahre mit" fuer den
 * naechsten Zug vor. Es wird nichts aufgezeichnet, bevor du tippst; der Standort wird nicht gespeichert.
 */
object Fences {
    private const val TAG = "RB64"

    /** Welche Richtungen meiner Strecken an diesem Bahnhof beginnen: erst Hinfahrten, dann Rueckfahrten. */
    private fun relsAt(ctx: Context, station: String): Pair<List<String>, List<String>> {
        val seq = de.rb64.live.Line.seqOf(station) ?: return emptyList<String>() to emptyList()
        val favs = Repo.favs(ctx)
        return favs.filter { it.a == seq }.map { it.hinId } to favs.filter { it.b == seq }.map { it.backId }
    }

    /** Bahnhoefe mit Geofence: beide Enden jeder Strecke. */
    private fun fenceStations(ctx: Context) = Repo.favs(ctx).flatMap { listOf(it.a, it.b) }.toSet()
        .mapNotNull { Stations.byName(de.rb64.live.Line.name(it)) }

    fun enabled(ctx: Context) = Repo.prefs(ctx).getBoolean("fence_enabled", false)

    /** Angehefteten Zug am Bahnhof automatisch aufzeichnen (freiwillig, standardmaessig aus). */
    fun autoRide(ctx: Context) = Repo.prefs(ctx).getBoolean("auto_ride", false)
    fun setAutoRide(ctx: Context, on: Boolean) = Repo.prefs(ctx).edit().putBoolean("auto_ride", on).apply()

    /** Automatisch nur kurz vor der Abfahrt starten, damit GPS beim Warten nicht lange laeuft. */
    private const val AUTO_BEFORE_MS = 20 * 60_000L

    fun hasPermissions(ctx: Context) =
        ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED &&
            ctx.checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun pending(ctx: Context): PendingIntent = PendingIntent.getBroadcast(
        ctx, 0, Intent(ctx, FenceReceiver::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,   // Geofence-Intents muessen veraenderbar sein
    )

    /** Geofences (neu) anlegen bzw. entfernen, je nach Einstellung und Berechtigung. */
    fun sync(ctx: Context) {
        val client = LocationServices.getGeofencingClient(ctx)
        if (!enabled(ctx) || !hasPermissions(ctx)) { client.removeGeofences(pending(ctx)); return }
        val fences = fenceStations(ctx).filter { it.fenceM > 0f }.map {
            Geofence.Builder().setRequestId(it.name)
                .setCircularRegion(it.lat, it.lon, it.fenceM)
                .setExpirationDuration(Geofence.NEVER_EXPIRE)
                // ENTER: angehefteten Zug sofort automatisch aufzeichnen (wer kurz vor dem Zug kommt, ist nach 60 s
                // schon eingestiegen); DWELL (60 s da): Vorschlag "Ich fahre mit"
                .setTransitionTypes(Geofence.GEOFENCE_TRANSITION_ENTER or Geofence.GEOFENCE_TRANSITION_DWELL)
                .setLoiteringDelay(60_000)
                .build()
        }
        val req = GeofencingRequest.Builder().setInitialTrigger(0).addGeofences(fences).build()
        val names = fences.joinToString(", ") { it.requestId }
        try {
            client.addGeofences(req, pending(ctx))
                .addOnSuccessListener {
                    Log.i(TAG, "Geofences aktiv: ${fences.size}")
                    // ins Fahrtprotokoll nur, wenn sich die Bahnhoefe aendern (sync laeuft bei jedem App-Start)
                    val p = Repo.prefs(ctx)
                    if (p.getString("fence_log", null) != names) {
                        p.edit().putString("fence_log", names).apply()
                        de.rb64.live.RideLog.add(ctx, "Geofences aktiv: $names")
                    }
                }
                .addOnFailureListener {
                    Log.w(TAG, "Geofences nicht gesetzt", it)
                    Repo.prefs(ctx).edit().remove("fence_log").apply()
                    de.rb64.live.RideLog.add(ctx, "Geofences nicht gesetzt: ${it.message?.take(80)}")
                }
        } catch (e: SecurityException) { Log.w(TAG, "Keine Standortberechtigung", e) }
    }

    /**
     * Zweiter Weg zum Autostart, unabhaengig vom Geofence: Android meldet "am Bahnhof" oft erst Minuten spaeter oder gar
     * nicht (kurz vor dem Zug angekommen, schon losgefahren, bevor es gemerkt wurde). Mit angeheftetem Zug kommt alle paar
     * Minuten ein Datenpaket mit hoher Prioritaet; faehrt der Zug in den naechsten 20 min an einem deiner Strecken-Enden ab,
     * wird einmal der Standort abgefragt. Bist du an dem Bahnhof, startet die Aufzeichnung wie beim Betreten.
     * Der Standort wird nur verglichen, nicht gespeichert.
     */
    fun checkPinned(ctx: Context, snap: de.rb64.live.Snapshot?) {
        if (snap == null || !enabled(ctx) || !autoRide(ctx) || !hasPermissions(ctx)) return
        val pin = Repo.pinnedTrain(ctx) ?: return
        RideStore.init(ctx)
        if (RideStore.state.value != null) return
        val now = System.currentTimeMillis()
        val p = Repo.prefs(ctx)
        if (now - p.getLong("pin_loc_check", 0) < 2 * 60_000L) return
        // Bahnhoefe, an denen der angeheftete Zug gleich abfaehrt (bis 2 min nach der erwarteten Abfahrt: steht evtl. noch)
        val cands = fenceStations(ctx).filter { it.fenceM > 0f }.mapNotNull { st ->
            val (hin, back) = relsAt(ctx, st.name)
            val row = (hin + back).firstNotNullOfOrNull { id ->
                Repo.relById(snap, id)?.rows?.firstOrNull { it.train == pin && !it.cancelled && !it.bus }
            } ?: return@mapNotNull null
            st.takeIf { row.depEpoch - now in -2 * 60_000L..AUTO_BEFORE_MS }
        }
        if (cands.isEmpty()) return
        p.edit().putLong("pin_loc_check", now).apply()
        val req = com.google.android.gms.location.CurrentLocationRequest.Builder()
            .setPriority(com.google.android.gms.location.Priority.PRIORITY_BALANCED_POWER_ACCURACY)
            .setMaxUpdateAgeMillis(60_000)          // frischer Wert, der schon da ist, reicht
            .setDurationMillis(8_000)               // schnell: der Start aus dem Hintergrund ist nur kurz erlaubt
            .build()
        val app = ctx.applicationContext
        fun judge(loc: android.location.Location?, src: String) {
            if (loc == null) { de.rb64.live.RideLog.add(app, "Standortprüfung $pin: kein Standort ($src)"); return }
            // Ungenauigkeit (WLAN-Ortung) zugunsten des Starts: steigst du nicht ein, wird ohnehin verworfen
            val st = cands.firstOrNull { it.distanceTo(loc.latitude, loc.longitude) <= it.fenceM + minOf(loc.accuracy, 150f) }
            if (st == null) { de.rb64.live.RideLog.add(app, "Standortprüfung $pin: nicht am Bahnhof ($src)"); return }
            onDwell(app, st.name, enter = true, how = "Standortprüfung, $src")
        }
        // Hintergrund-Apps bekommen von Android nur selten einen frischen Standort; der zuletzt bekannte (von Google bzw.
        // anderen Apps laufend aktualisiert) ist dagegen sofort da und meist nur Sekunden alt -> zuerst der, dann fragen
        try {
            val client = LocationServices.getFusedLocationProviderClient(app)
            fun ask(r: com.google.android.gms.location.CurrentLocationRequest, src: String, next: (() -> Unit)?) {
                client.getCurrentLocation(r, null)
                    .addOnSuccessListener { if (it != null || next == null) judge(it, src) else next() }
                    .addOnFailureListener { if (next != null) next() else judge(null, "$src: ${it.message?.take(60)}") }
            }
            val gps = com.google.android.gms.location.CurrentLocationRequest.Builder()
                .setPriority(com.google.android.gms.location.Priority.PRIORITY_HIGH_ACCURACY).setDurationMillis(15_000).build()
            client.lastLocation
                .addOnSuccessListener { last ->
                    val fresh = last?.takeIf { System.currentTimeMillis() - it.time < 3 * 60_000L }
                    if (fresh != null) judge(fresh, "zuletzt bekannt") else ask(req, "aktuell") { ask(gps, "GPS", null) }
                }
                .addOnFailureListener { ask(req, "aktuell") { ask(gps, "GPS", null) } }
        } catch (e: SecurityException) { Log.w(TAG, "Keine Standortberechtigung", e) }
    }

    /** So lange nach der erwarteten Abfahrt gilt ein Zug im Vorschlag noch als "steht vielleicht noch da". */
    private const val GRACE_MS = 6 * 60_000L

    /**
     * Am Bahnhof angekommen: ggf. Vorschlag zeigen. [enter] = gerade erst hineingekommen (noch keine 60 s da):
     * dann nur den angehefteten Zug automatisch starten, falls eingeschaltet - der Vorschlag kommt erst beim Verweilen.
     */
    fun onDwell(ctx: Context, station: String, enter: Boolean = false, how: String? = null) {
        // warum kein Autostart? ins Fahrtprotokoll, aber nur wenn einer haette kommen koennen
        fun skip(why: String) {
            if (enter && autoRide(ctx) && Repo.pinnedTrain(ctx) != null) de.rb64.live.RideLog.add(ctx, "Kein Autostart in $station: $why")
        }
        if (!enabled(ctx) || !Notifier.permitted(ctx)) return skip("Bahnhof-Erkennung oder Mitteilungen aus")
        RideStore.init(ctx)
        if (RideStore.state.value != null) return                                   // faehrt schon
        val p = Repo.prefs(ctx)
        val now = System.currentTimeMillis()
        if (now - p.getLong("ride_ended", 0) < 15 * 60_000) return skip("gerade angekommen")
        // schon vorgeschlagen: nur den Vorschlag nicht wiederholen - der Autostart darf trotzdem (kam man frueh
        // zum Bahnhof, wurde vorgeschlagen, bevor der angeheftete Zug in den 20 min vor Abfahrt war)
        if (!enter && now - p.getLong("prompt_$station", 0) < 45 * 60_000) return
        // gerade "Nicht mitfahren" gedrueckt oder ohne Einstieg verworfen: diesen Zug nicht gleich wieder starten
        val skip = p.getString("auto_skip", null)?.split("|")
        val skipTrain = skip?.getOrNull(0)?.takeIf { (skip.getOrNull(1)?.toLongOrNull() ?: 0L) > now }
        val rules = de.rb64.live.Rules.load(ctx).filter { !it.isTrain }
        val cal = Calendar.getInstance()
        val dow = cal.get(Calendar.DAY_OF_WEEK)
        val minute = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)

        val snap = Repo.load(ctx) ?: return skip("keine Fahrplandaten")
        val (hin, back) = relsAt(ctx, station)
        val ids = if (cal.get(Calendar.HOUR_OF_DAY) >= Repo.switchHour(ctx)) back + hin else hin + back
        if (ids.isEmpty()) return skip("keine deiner Strecken beginnt hier")
        // Ein verspaeteter Zug kann noch am Bahnsteig stehen, obwohl die letzten Daten seine Abfahrt schon vorbei
        // sehen (die Verspaetung waechst schneller, als Daten kommen) -> erst einige Minuten danach als weg werten.
        fun stillHere(r: de.rb64.live.Row) = !r.cancelled && !r.bus && r.depEpoch > now - GRACE_MS

        // angehefteter Zug faehrt hier ab -> nur ihn vorschlagen (keine Auswahl verschiedener Zuege)
        val pin = Repo.pinnedTrain(ctx)
        if (pin != null && pin == skipTrain) return skip("„Nicht mitfahren“ für $pin")
        val pinned = pin?.let { t ->
            ids.firstNotNullOfOrNull { id ->
                Repo.relById(snap, id)?.let { rel -> rel.rows.firstOrNull { it.train == t && stillHere(it) }?.let { rel to it } }
            }
        }
        // sonst: naechster Zug je Strecke, nur Strecken mit passendem Zeitfenster (+/- 30 min Spielraum)
        val options = if (pinned != null) listOf(pinned) else ids.mapNotNull { id ->
            // gibt es Regeln fuer diese Richtung, muss eine davon heute passen (Zeitfenster +/- 30 min)
            val forRel = rules.filter { it.relId == id }
            if (forRel.isNotEmpty() && forRel.none { it.on && dow in it.days && minute in (it.window.from - 30)..(it.window.to + 30) })
                return@mapNotNull null
            val rel = Repo.relById(snap, id) ?: return@mapNotNull null
            val row = rel.rows.firstOrNull { stillHere(it) } ?: return@mapNotNull null
            rel to row
        }
        if (enter && pinned == null) return skip("$pin fährt hier nicht (mehr) ab")
        if (options.isEmpty()) return
        if (enter && !autoRide(ctx)) return                                         // beim Betreten nur Autostart
        if (!enter) p.edit().putLong("prompt_$station", now).apply()

        // angehefteter Zug faehrt gleich ab und "automatisch aufzeichnen" ist an: direkt starten statt fragen.
        // Steigst du nicht ein, verwirft der Fahrt-Dienst die Aufzeichnung von selbst (siehe RideService).
        var refused = false
        if (pinned != null && autoRide(ctx) && pinned.second.depEpoch - now <= AUTO_BEFORE_MS) {
            val info = RideService.infoFrom(pinned.first, pinned.second)
            p.edit().putString("ride_auto", info.id).apply()
            de.rb64.live.RideLog.add(ctx, "Autostart ${info.train} in $station (${how ?: if (enter) "betreten" else "verweilt"}), " +
                "Abfahrt in ${(pinned.second.depEpoch - now) / 60_000} min")
            if (runCatching { RideService.start(ctx, info) }.isSuccess) return
            de.rb64.live.RideLog.add(ctx, "Autostart abgelehnt (Android) - stattdessen „Los“ anbieten")
            p.edit().remove("ride_auto").apply()
            refused = true                    // Android liess den Start aus dem Hintergrund nicht zu: dann wenigstens fragen
        }
        if (enter && !refused) return skip("$pin fährt erst in ${(pinned!!.second.depEpoch - now) / 60_000} min")

        // angehefteter Zug faehrt hier ab und steht ohnehin als Live Update da: keine zweite Meldung,
        // sondern das Live Update einmal hervorheben und "Los, ich fahre mit" sofort anbieten
        if (pinned != null && Repo.pinLock(ctx)) {
            ctx.getSystemService(NotificationManager::class.java).cancel(RideService.PROMPT_NOTIF_ID)
            de.rb64.live.Notifier.onPinned(ctx, snap, atStation = true)
            return
        }

        val (rel0, row0) = options.first()
        val b = Notification.Builder(ctx, RideService.CH_PROMPT)
            .setSmallIcon(R.drawable.ic_notify)
            // Zeit und Status vorn: auf Sperrbildschirm/Always-on wird das Ende des Titels abgeschnitten
            .setContentTitle(if (pinned != null) "Dein Zug ${row0.depExpected} (${row0.statusShort()}) → ${rel0.to}" +
                    (row0.platform?.let { " · Gleis $it" } ?: "")
                else "${row0.depExpected} (${row0.statusShort()}) → ${rel0.to} · ab $station")
            .setContentText("Mitfahren und Fahrt aufzeichnen? „Los“ geht auch ohne Entsperren.")
            .setAutoCancel(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setCategory(Notification.CATEGORY_RECOMMENDATION)
            .setTimeoutAfter(maxOf(5 * 60_000L, row0.depEpoch - now + 5 * 60_000L))
        options.take(3).forEachIndexed { k, (rel, row) ->
            val info = RideService.infoFrom(rel, row)
            val pi = PendingIntent.getForegroundService(ctx, 100 + k, RideService.startIntent(ctx, info),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val label = if (options.size == 1) "▶ Los, ich fahre mit" else "▶ Los: ${row.depExpected} → ${rel.to}"
            b.addAction(Notification.Action.Builder(null, label, pi).setAuthenticationRequired(false).build())
        }
        ctx.getSystemService(NotificationManager::class.java).notify(RideService.PROMPT_NOTIF_ID, b.build())
    }
}

class FenceReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val ev = GeofencingEvent.fromIntent(intent) ?: return
        if (ev.hasError()) {
            de.rb64.live.RideLog.add(ctx, "Geofence-Fehler ${ev.errorCode}")
            // 1000 = Standortdienst aus/zurueckgesetzt: Geofences sind weg -> beim naechsten Mal neu anlegen
            if (ev.errorCode == 1000) Repo.prefs(ctx).edit().remove("fence_log").apply()
            return
        }
        val enter = when (ev.geofenceTransition) {
            Geofence.GEOFENCE_TRANSITION_ENTER -> true
            Geofence.GEOFENCE_TRANSITION_DWELL -> false
            else -> return
        }
        val station = ev.triggeringGeofences?.firstOrNull()?.requestId ?: return
        de.rb64.live.RideLog.add(ctx, "Geofence ${if (enter) "betreten" else "verweilt"}: $station")
        Fences.onDwell(ctx, station, enter)
    }
}

/** Geofences ueberleben keinen Neustart -> danach neu anlegen. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) Fences.sync(ctx)
    }
}
