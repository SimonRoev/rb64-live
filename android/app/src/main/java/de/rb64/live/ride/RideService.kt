package de.rb64.live.ride

import de.rb64.live.whereText
import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.Looper
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import de.rb64.live.Cloud
import de.rb64.live.MainActivity
import de.rb64.live.R
import de.rb64.live.Rel
import de.rb64.live.Row
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Zeichnet eine Fahrt auf (Vordergrunddienst mit sichtbarer Benachrichtigung):
 * GPS alle ~5 s, nur Punkte im Bahnkorridor; Markierungen aus App oder Benachrichtigung;
 * endet am Ziel von selbst (Zug steht dort >= 30 s) oder per "Stopp".
 */
class RideService : Service() {

    private val loc by lazy { LocationServices.getFusedLocationProviderClient(this) }
    private var liveWasOn = false
    private val cb = object : LocationCallback() {
        override fun onLocationResult(r: LocationResult) {
            val cur = RideStore.state.value ?: return
            val now = System.currentTimeMillis()
            // Sicherheitsnetz zuerst: nach 3 h keine Punkte mehr anhaengen (z. B. liegengebliebene Fahrt)
            if (now - cur.started > 3 * 3600_000L) { finishRide(); return }
            val pts = r.locations.filter { Stations.inCorridor(it.latitude, it.longitude) }
                .map { Pt(it.time, it.latitude, it.longitude, if (it.hasSpeed()) it.speed else -1f, it.accuracy) }
            // Punkte und Halte in einem Schritt; auf die Platte hoechstens alle 10 s (spart Akku und Speicher)
            val persist = now - lastSave >= 10_000L          // alle 10 s sichern (Absturz, Neustart)
            if (persist) lastSave = now
            RideStore.update(this@RideService, persist) { s ->
                val all = s.points + pts
                s.copy(points = all, events = Analyzer.events(all))
            }
            val s0 = RideStore.state.value ?: return
            val ev = s0.events
            // sobald die Abfahrt gemessen ist: war es wirklich der gewaehlte Zug?
            // falsche Richtung gewaehlt (z. B. "Burgsteinfurt -> Muenster" angetippt, aber Richtung Burgsteinfurt
            // eingestiegen): auf die passende Strecke und den Zug zur gemessenen Abfahrt umstellen
            // am gewaehlten Ziel gestartet (z. B. "Burgsteinfurt -> Muenster" angetippt, aber in Muenster am Bahnsteig):
            // gleich den naechsten Zug in die Gegenrichtung nehmen, nicht erst nach dem ersten Halt
            if (!dirChecked && now - s0.started < 3 * 60_000L) {
                val swapped = correctAtStart(this@RideService, s0)
                if (swapped !== s0) {
                    trainChecked = false; exitTicked = false
                    de.rb64.live.Repo.prefs(this@RideService).edit().remove("ride_boarded").apply()
                    RideStore.update(this@RideService) { swapped }
                    de.rb64.live.RideLog.add(this@RideService, "Am Ziel gestartet: ${s0.info.train} ${s0.info.from}->${s0.info.to} => ${swapped.info.train} ${swapped.info.from}->${swapped.info.to}")
                    return
                }
            }
            if (!dirChecked) {
                val fixed = correctDirection(this@RideService, s0)
                if (fixed !== s0) {
                    dirChecked = true; trainChecked = true; exitTicked = false
                    de.rb64.live.Repo.prefs(this@RideService).edit().remove("ride_boarded").apply()
                    RideStore.update(this@RideService) { fixed }
                    de.rb64.live.RideLog.add(this@RideService, "Richtung korrigiert: ${s0.info.train} ${s0.info.from}->${s0.info.to} => ${fixed.info.train} ${fixed.info.from}->${fixed.info.to}")
                } else if (s0.points.filter { it.acc <= 60f }.mapNotNull { de.rb64.live.LiveGps.seqAt(it.lat, it.lon) }.let { q ->
                        q.size >= 10 && progress(s0, q.last()) - progress(s0, q.first()) >= 0.8 }) dirChecked = true
            }
            if (!trainChecked && Analyzer.departures(ev).containsKey(s0.info.from)) {
                trainChecked = true
                val before = s0.info.train
                RideStore.update(this@RideService) { correctTrain(this@RideService, it) }
                RideStore.state.value?.info?.train?.takeIf { it != before }?.let { de.rb64.live.RideLog.add(this@RideService, "Zug korrigiert: $before => $it") }
            }
            val s = RideStore.state.value ?: return
            // nicht eingestiegen (automatisch gestartet und weggegangen, oder Zug laengst weg): still verwerfen
            if (notBoarded(s, r.lastLocation)) { de.rb64.live.RideLog.add(this@RideService, "Nicht eingestiegen erkannt (${s.info.train})"); finishRide(); return }
            shareLive(s, r.lastLocation)
            val beforeLast = s.info.stops.getOrNull(s.info.stops.size - 2)
            val lastSt = ev.lastOrNull { it.station != null }
            if (!exitTicked && beforeLast != null && lastSt?.station == beforeLast && lastSt.dep != null) {
                exitTicked = true
                exitTick()
            }
            // am Ziel angekommen und steht dort >= 30 s -> fertig (nur nach echtem Einstieg, nicht: am Ziel gestartet)
            val last = ev.lastOrNull()
            if (last != null && last.station == s.info.to && last.dep == null &&
                System.currentTimeMillis() - last.arr >= 30_000 && isBoarded(s)) { de.rb64.live.RideLog.add(this@RideService, "Am Ziel ${s.info.to} angekommen"); finishRide(); return }
            // kurzer Halt am Ziel und schon weitergegangen (Rad, zuegig zu Fuss): am Ziel gehalten und > 400 m weg -> fertig
            val loc0 = r.lastLocation
            val dest = Stations.byName(s.info.to)
            if (ev.any { it.station == s.info.to } && dest != null && loc0 != null && loc0.accuracy < 100f &&
                dest.distanceTo(loc0.latitude, loc0.longitude) > 400f && isBoarded(s)) { de.rb64.live.RideLog.add(this@RideService, "Am Ziel ${s.info.to} gehalten und weitergegangen"); finishRide(); return }
            // Sicherheitsnetz: nach 3 h beenden
            if (System.currentTimeMillis() - s.started > 3 * 3600_000L) { de.rb64.live.RideLog.add(this@RideService, "3 h erreicht, beenden"); finishRide(); return }
            notifyOngoing()
        }
    }

    /**
     * Ohne Einstieg verwerfen (nichts gespeichert, nichts gesendet):
     * - Automatisch gestartet und du bist seit 4 min weg vom Bahnhof, nicht entlang der Strecke (zu Fuss, Rad, Auto).
     * - Automatisch gestartet und der Zug ist laut Daten seit 15 min weg.
     * - Von Hand gestartet und der Zug ist seit 30 min weg (z. B. "Ich fahre mit" gedrueckt, dann doch nicht).
     * Eingestiegen heisst [boarded] - strenger als die Anzeige "abgefahren".
     */
    private var awaySince = 0L
    private fun notBoarded(s: RideState, l: android.location.Location?): Boolean {
        if (isBoarded(s)) { awaySince = 0L; return false }
        val auto = de.rb64.live.Repo.prefs(this).getString("ride_auto", null) == s.info.id
        val now = System.currentTimeMillis()
        val dep = liveRow(this, s.info)?.depEpoch ?: s.info.depEpochPlanned
        if (now > dep + (if (auto) 15 else 30) * 60_000L) {
            discardWhy = if (liveRow(this, s.info)?.cancelled == true) "Der Zug ist ausgefallen" else "Der Zug ist ohne dich abgefahren"
            return true
        }
        if (!auto) return false
        // ohne neuen Standort (Minuten-Takt): nur den laufenden "weg vom Bahnhof"-Zaehler auswerten, nicht zuruecksetzen
        if (l == null) return (awaySince > 0L && now - awaySince >= 4 * 60_000L).also { if (it) discardWhy = "Du hast den Bahnhof verlassen" }
        val st = Stations.byName(s.info.from)
        // weg vom Bahnhof, aber nicht ein Stueck die Strecke entlang (ein Zug, der vor einem Signal steht, bleibt)
        val ahead = l?.let { de.rb64.live.LiveGps.seqAt(it.latitude, it.longitude) }?.let { q -> progress(s, q) >= 0.25 } ?: false
        val away = st != null && l != null && l.accuracy < 100f && st.distanceTo(l.latitude, l.longitude) > 500f && !ahead
        if (!away) { awaySince = 0L; return false }
        if (awaySince == 0L) awaySince = now
        return (now - awaySince >= 4 * 60_000L).also { if (it) discardWhy = "Du hast den Bahnhof verlassen" }
    }

    /** Warum zuletzt ohne Einstieg verworfen wurde (fuer den Hinweis); null = von Hand beendet. */
    private var discardWhy: String? = null
    private var cancelAlerted = false

    /**
     * Live-Position teilen (falls eingeschaltet): erst nach der Abfahrt am Einstieg (Warten am Bahnsteig ist keine
     * Zugposition) und bis der Zug am Ziel einfaehrt - der Weg danach wird nie gesendet. Mit den erkannten Halten und
     * zusaetzlich hart nach der Position: wurde die Ankunft am Ziel nicht erkannt, endet das Teilen trotzdem dort.
     * (Spaeter vielleicht: Ende/Start zufaellig ein paar Halte frueher/spaeter, solange es wenige Teilende gibt.)
     */
    private fun shareLive(s: RideState, l: android.location.Location?) {
        val deps = Analyzer.departures(s.events)
        val here = l?.let { de.rb64.live.LiveGps.seqAt(it.latitude, it.longitude) }
        val limit = de.rb64.live.LiveCard.seqOf(s.info.to).toDouble()
        val pastLimit = here != null && limit > 0 && progress(s, here) >= progress(s, limit) - 0.05
        val arrived = s.events.any { it.station == s.info.to }
        // im Zug: entweder schon sicher eingestiegen oder gerade mit Zugtempo unterwegs (gleich nach der Abfahrt)
        val now = System.currentTimeMillis()
        // eingestiegen UND gerade wie ein Zug unterwegs (in den letzten 2 min >= 15 km/h oder am Bahnhof) -
        // wer frueher aussteigt und weitergeht, sendet nicht weiter
        val trainLike = s.points.any { now - it.t < 120_000L && it.speed * 3.6f >= 15f } ||
            (l != null && Stations.near(l.latitude, l.longitude) != null)
        val moving = (isBoarded(s) && trainLike) || ((Analyzer.speedKmh(s.points) ?: 0) >= 25 && depAtTrainTime(this, s))
        // abgefahren: gemessen am Einstieg - oder sicher im Zug (Abfahrt nicht erkannt, z. B. nach Richtungskorrektur)
        val sharing = (deps.containsKey(s.info.from) || isBoarded(s)) && s.info.to != s.info.from && !arrived && !pastLimit && moving
        if (sharing && l != null && Stations.inCorridor(l.latitude, l.longitude))
            de.rb64.live.LiveGps.onLocation(this, s.info.train, l.latitude, l.longitude)
        else if (!sharing && liveWasOn) de.rb64.live.LiveGps.stop()
        liveWasOn = sharing
    }

    private var lastSave = 0L
    private var dirChecked = false

    /** Eingestiegen merken: einmal sicher erkannt, bleibt es so (auch wenn spaeter Daten fehlen). */
    private fun isBoarded(s: RideState): Boolean {
        val p = de.rb64.live.Repo.prefs(this)
        if (p.getString("ride_boarded", null) == s.info.id) return true
        if (!boarded(this, s)) return false
        p.edit().putString("ride_boarded", s.info.id).apply()
        de.rb64.live.RideLog.add(this, "Eingestiegen erkannt (${s.info.train})")
        de.rb64.live.Notifier.mute(this, s.info.relId)          // im Zug: keine Meldungen mehr zu dieser Strecke
        return true
    }

    /** Einmal je Fahrt: kurzer, leiser Haptik-Tick "naechster Halt ist dein Ausstieg". */
    private var exitTicked = false
    private var trainChecked = false

    private fun exitTick() {
        runCatching {
            val vm = getSystemService(android.os.VibratorManager::class.java)
            vm.defaultVibrator.vibrate(android.os.VibrationEffect.createPredefined(android.os.VibrationEffect.EFFECT_HEAVY_CLICK))
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        RideStore.init(this)
        createChannel(this)
        when (intent?.action) {
            ACTION_START -> {
                val info = intent.getStringExtra("info")?.let { infoFromJson(it) }
                val fresh = info != null && RideStore.state.value == null
                if (fresh) {
                    RideStore.start(this, info!!)
                    discardWhy = null; cancelAlerted = false
                    de.rb64.live.RideLog.add(this, "Start ${info.train} ${info.from}->${info.to} (ab ${info.depPlanned})" +
                        if (de.rb64.live.Repo.prefs(this).getString("ride_auto", null) == info.id) " automatisch" else "")
                    exitTicked = false; trainChecked = false; awaySince = 0L; dirChecked = false   // Merker gelten je Fahrt
                }
                if (RideStore.state.value == null) { bail(); return START_NOT_STICKY }
                if (!goForeground()) {
                    // Android laesst den Dienst nicht starten (z. B. aus dem Hintergrund): keine halbe Fahrt zuruecklassen
                    val auto = RideStore.state.value?.let { isAuto(this, it) } == true
                    if (fresh) RideStore.discard(this)
                    de.rb64.live.Repo.prefs(this).edit().remove("ride_auto").apply()
                    if (!auto) android.widget.Toast.makeText(this, "Die Aufzeichnung konnte nicht starten.", android.widget.Toast.LENGTH_LONG).show()
                    bail(); return START_NOT_STICKY
                }
                requestUpdates()
                getSystemService(NotificationManager::class.java).cancel(PROMPT_NOTIF_ID)
                // stumm geschaltet wird erst beim Einstieg: faellt der Zug vorher aus, soll die Meldung noch kommen
                de.rb64.live.Notifier.cancelTrainNotifications(this)
                RideStore.state.value?.takeIf { fresh && isAuto(this, it) }?.let { noticeAutoStart(it) }
                de.rb64.live.Notifier.onPinned(this, de.rb64.live.Repo.load(this))
            }
            ACTION_TAG -> {
                // alte Benachrichtigung von vor der Abfahrt: dort gab es die Knoepfe noch, Markierung dann verwerfen
                if (RideStore.state.value?.let { isDeparted(it) } != true) { notifyOngoing(); return START_STICKY }
                val kind = intent.getStringExtra("kind") ?: "signal"
                val p = RideStore.state.value?.points?.lastOrNull()
                RideStore.update(this) { it.copy(tags = it.tags + Tag(System.currentTimeMillis(), kind, p?.lat, p?.lon)) }
                notifyOngoing()
            }
            ACTION_STOP -> finishRide()
            ACTION_NEXT -> { switchToNext(); notifyOngoing() }
            ACTION_REFRESH -> notifyOngoing()
            else -> {   // Neustart durch das System oder die App: laufende Fahrt fortsetzen
                val s = RideStore.state.value
                if (s == null) { bail(); return START_NOT_STICKY }
                if (!goForeground()) {
                    de.rb64.live.RideLog.add(this, "Neustart ${s.info.train}: Vordergrund abgelehnt, Fahrt bleibt gespeichert")
                    bail(); return START_NOT_STICKY
                }
                // liegengebliebene Fahrt (z. B. App-Update mitten in der Fahrt, lange her): ohne neues GPS abschliessen,
                // damit kein Punkt von woanders (etwa zu Hause) an die alte Fahrt gehaengt wird
                val lastT = s.points.lastOrNull()?.t ?: s.started
                val now = System.currentTimeMillis()
                if (now - s.started > 3 * 3600_000L || now - lastT > 20 * 60_000L) {
                    de.rb64.live.RideLog.add(this, "Neustart ${s.info.train}: liegengeblieben (letzter Punkt vor ${(now - lastT) / 60_000} min), abschliessen")
                    finishRide(); return START_NOT_STICKY
                }
                de.rb64.live.RideLog.add(this, "Neustart ${s.info.train}: Aufzeichnung fortgesetzt (Luecke ${(now - lastT) / 1000} s)")
                requestUpdates()
            }
        }
        return START_STICKY
    }

    /** Per startForegroundService gestartet, aber nichts zu tun: kurz in den Vordergrund (Pflicht), dann beenden. */
    private fun bail() {
        val n = safeNotification()
        // laesst Android den Standort-Typ nicht zu: als Kurzdienst, sonst beendet Android die App mit einem Absturz
        runCatching { startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION) }.onFailure {
            runCatching {
                if (android.os.Build.VERSION.SDK_INT >= 34) startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE)
                else startForeground(NOTIF_ID, n)
            }
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun goForeground(): Boolean {
        val n = safeNotification()
        return runCatching { startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION); startTicker() }
            .onFailure { logError("Start abgelehnt (Android)", it) }.isSuccess
    }

    private var notifFailed = false

    /** Meldung der Fahrt; scheitert die ausfuehrliche, eine schlichte - an der Meldung darf die Aufzeichnung nie haengen. */
    private fun safeNotification(): Notification = runCatching { buildNotification() }.getOrElse { e ->
        if (!notifFailed) { notifFailed = true; logError("Meldung nicht moeglich, zeige schlichte", e) }
        Notification.Builder(this, CH_RIDE)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(RideStore.state.value?.info?.let { "Fahrt ${it.from} → ${it.to}" } ?: "RB64 Live")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(PendingIntent.getActivity(this, 4, Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP), PendingIntent.FLAG_IMMUTABLE))
            .build()
    }

    /** Fehler mit Grund ins Fahrtprotokoll (steht dann im Absturzbericht). */
    private fun logError(what: String, e: Throwable) {
        android.util.Log.w("RideService", what, e)
        de.rb64.live.RideLog.add(this, "$what: ${e.javaClass.simpleName} ${e.message?.take(120).orEmpty()}")
    }

    /**
     * Eigener Takt (jede Minute), unabhaengig von GPS: Sicherheitsnetz nach 3 h und Verwerfen ohne Einstieg greifen
     * auch, wenn keine Standortmeldungen mehr kommen (Tunnel, GPS aus, Gebaeude).
     */
    private val ticker = android.os.Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            val s = RideStore.state.value ?: return
            if (System.currentTimeMillis() - s.started > 3 * 3600_000L || notBoarded(s, null)) { finishRide(); return }
            ticker.postDelayed(this, 60_000L)
        }
    }
    private fun startTicker() { ticker.removeCallbacks(tick); ticker.postDelayed(tick, 60_000L) }

    private fun requestUpdates() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return
        val req = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 5_000L).setMinUpdateIntervalMillis(3_000L).build()
        loc.requestLocationUpdates(req, cb, Looper.getMainLooper())
    }

    private fun finishRide() {
        loc.removeLocationUpdates(cb)
        de.rb64.live.Repo.prefs(this).edit().remove("ride_auto").apply()
        de.rb64.live.LiveGps.stop()
        // vor der Abfahrt abgebrochen (z. B. frueh "Ich fahre mit" gedrueckt): nichts speichern oder hochladen
        val cur = RideStore.state.value
        // eine echte Zugfahrt (ein gutes Stueck mit Zugtempo die Strecke entlang) nie still verwerfen, auch wenn der
        // Einstieg nicht sauber erkannt wurde (z. B. Aufzeichnung erst nach der Abfahrt gestartet)
        val trainLike = cur != null && looksLikeTrainRide(cur)
        val wasBoarded = cur != null && (isBoarded(cur) || trainLike)
        de.rb64.live.Repo.prefs(this).edit().remove("ride_boarded").apply()
        if (cur != null) de.rb64.live.RideLog.add(this, "Ende ${cur.info.train}: " + when {
            !wasBoarded -> "verworfen (nicht eingestiegen)"
            !isBoarded(cur) -> "gespeichert (Zugfahrt erkannt, Einstieg unklar)"
            else -> "gespeichert"
        } + ", ${cur.points.size} Punkte")
        if (cur != null && !wasBoarded) {
            RideStore.discard(this)
            // diesen Zug nicht gleich wieder automatisch starten oder vorschlagen (z. B. DWELL nach "Nicht mitfahren")
            val depAt = liveRow(this, cur.info)?.depEpoch ?: cur.info.depEpochPlanned
            de.rb64.live.Repo.prefs(this).edit().putString("auto_skip", "${cur.info.train}|${depAt + 30 * 60_000L}").apply()
            getSystemService(NotificationManager::class.java).cancel(NOTICE_ID)
            discardWhy?.let { why -> noticeDiscarded(cur, why) }
            discardWhy = null
            de.rb64.live.Repo.prefs(this).edit().remove("mute_${cur.info.relId}").apply()   // Meldungen wieder an
            // nach einem Richtungstausch auch die Gegenrichtung (beim Start stumm geschaltet) wieder freigeben
            val back = de.rb64.live.Snapshot.parseRelId(cur.info.relId)?.let { (x, y) -> de.rb64.live.Snapshot.relId(y, x) }
            if (cur.info.corrected != null && back != null) de.rb64.live.Repo.prefs(this).edit().remove("mute_$back").apply()
            de.rb64.live.Notifier.onPinned(this, de.rb64.live.Repo.load(this))
            stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); return
        }
        RideStore.update(this) { correctTrain(this, it) }
        val done = RideStore.finish(this)
        // angehefteter Zug ist mit dieser Fahrt erledigt (auch wenn der Zug korrigiert wurde: beide pruefen)
        cur?.info?.train?.let { de.rb64.live.Notifier.onRideFinished(this, it) }
        cur?.info?.corrected?.let { de.rb64.live.Notifier.onRideFinished(this, it) }      // vor einer Korrektur gewaehlt
        done?.info?.train?.let { de.rb64.live.Notifier.onRideFinished(this, it) }
        if (done != null) {
            // Dienst laeuft weiter, bis die Fahrt oben ist (hoechstens 2 min) - sonst friert Android die App im
            // Hintergrund ein und der Upload haengt bis zum naechsten Oeffnen
            val main = android.os.Handler(Looper.getMainLooper())
            var closed = false
            // schliessen erst nach dem Upload - aber nie, wenn inzwischen schon die naechste Fahrt laeuft
            val close = Runnable {
                if (!closed && RideStore.state.value == null) { closed = true; stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }
            }
            main.postDelayed(close, 120_000L)
            Cloud.uploadRide(this, done) { main.post(close) }
            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(DONE_NOTIF_ID, Notification.Builder(this, CH_RIDE)
                .setSmallIcon(R.drawable.ic_notify)
                .setContentTitle("Fahrt gespeichert: ${done.info.train} → ${done.info.to}")
                .setContentText("Antippen für die Auswertung")
                .setAutoCancel(true)
                // eigene Nummer: mit der 5 der kurzen Meldungen (ohne "summary") lieferte Android deren alten Intent -
                // Antippen oeffnete dann nur die App statt der Auswertung mit der neuen Karte
                .setContentIntent(PendingIntent.getActivity(this, 6, Intent(this, MainActivity::class.java).putExtra("summary", true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
                .build())
            return
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /** Kurze Meldung (eigene ID, verschwindet von selbst). */
    private fun notice(title: String, text: String, alert: Boolean, timeoutMs: Long, vararg actions: Notification.Action) {
        val b = Notification.Builder(this, if (alert) CH_PROMPT else CH_RIDE)
            .setSmallIcon(R.drawable.ic_notify).setContentTitle(title).setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setAutoCancel(true).setTimeoutAfter(timeoutMs).setVisibility(Notification.VISIBILITY_PUBLIC)
            .setContentIntent(PendingIntent.getActivity(this, 5, Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP), PendingIntent.FLAG_IMMUTABLE))
        actions.forEach { b.addAction(it) }
        getSystemService(NotificationManager::class.java).notify(NOTICE_ID, b.build())
    }

    private fun stopAction() = Notification.Action.Builder(null, "Nicht mitfahren",
        PendingIntent.getService(this, 15, Intent(this, RideService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)).setAuthenticationRequired(false).build()

    /** Automatik hat gestartet: einmal sichtbar machen (sonst merkt man es auf dem gesperrten Handy nicht).
     *  Nur kurz stehen lassen - danach sagt die laufende Meldung dasselbe, zwei Meldungen nebeneinander verwirren. */
    private fun noticeAutoStart(s: RideState) = notice("Aufzeichnung gestartet: ${s.info.train} → ${s.info.to}",
        "Du bist am Bahnhof ${s.info.from}. GPS läuft, bis du einsteigst – steigst du nicht ein, wird nichts gespeichert.",
        alert = true, timeoutMs = 45_000L, stopAction())

    /** Zug faellt vor dem Einstieg aus: einmal deutlich melden, mit "Naechsten Zug". */
    private fun noticeCancelled(s: RideState, next: de.rb64.live.Row?) {
        val nextAct = next?.let {
            Notification.Action.Builder(null, "Nächsten Zug ${it.depExpected}", PendingIntent.getService(this, 16,
                Intent(this, RideService::class.java).setAction(ACTION_NEXT), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
                .setAuthenticationRequired(false).build()
        }
        de.rb64.live.RideLog.add(this, "Zug ${s.info.train} faellt aus" + (next?.let { ", naechster ${it.train} ${it.depExpected}" } ?: ""))
        notice("${s.info.train} fällt aus", next?.let { "Nächster Zug ${it.depExpected}. Soll die Aufzeichnung auf ihn wechseln?" }
            ?: "Kein anderer Zug in den Daten. Die Aufzeichnung endet, wenn du gehst.",
            alert = true, timeoutMs = 20 * 60_000L, *listOfNotNull(nextAct, stopAction()).toTypedArray())
    }

    /** Ohne Einstieg beendet: kurz sagen, warum, und dass nichts gespeichert wurde. */
    private fun noticeDiscarded(s: RideState, why: String) = notice("Aufzeichnung beendet: ${s.info.train} → ${s.info.to}",
        "$why. Nichts gespeichert, kein Standort gesendet.", alert = false, timeoutMs = 10 * 60_000L)

    /** Naechster fahrende Zug derselben Strecke nach dem aufgezeichneten. */
    private fun nextRow(s: RideState): de.rb64.live.Row? {
        val snap = de.rb64.live.Repo.load(this) ?: return null
        val rel = de.rb64.live.Repo.relById(snap, s.info.relId) ?: return null
        return rel.rows.filter { !it.bus && !it.cancelled && it.depEpoch > s.info.depEpochPlanned && it.train != s.info.train }
            .minByOrNull { it.depEpoch }
    }

    /** Auf den naechsten Zug derselben Strecke wechseln (Ausfall vor dem Einstieg). */
    private fun switchToNext() {
        val s = RideStore.state.value ?: return
        if (isDeparted(s)) return
        val snap = de.rb64.live.Repo.load(this) ?: return
        val rel = de.rb64.live.Repo.relById(snap, s.info.relId) ?: return
        val row = nextRow(s) ?: return
        RideStore.update(this) { it.copy(info = infoFrom(rel, row).copy(id = it.info.id, corrected = it.info.corrected ?: it.info.train,
            weather = it.info.weather)) }
        trainChecked = false; cancelAlerted = false
        getSystemService(NotificationManager::class.java).cancel(NOTICE_ID)
        de.rb64.live.RideLog.add(this, "Auf naechsten Zug gewechselt: ${s.info.train} => ${row.train}")
    }

    private fun notifyOngoing() =
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, safeNotification())

    private fun buildNotification(): Notification {
        val s = RideStore.state.value
        val hm = SimpleDateFormat("HH:mm", Locale.GERMANY)
        val text = s?.let { st ->
            val last = st.events.lastOrNull { it.station != null && it.dep != null }
            val lastTxt = last?.let { "${it.station} ab ${hm.format(Date(it.dep!!))}" } ?: "Start ${st.info.from}"
            val tags = if (st.tags.isNotEmpty()) " · ${st.tags.size} Markierung(en)" else ""
            lastTxt + tags
        } ?: ""
        fun act(label: String, action: String, kind: String? = null, code: Int) = Notification.Action.Builder(null, label,
            PendingIntent.getService(this, code, Intent(this, RideService::class.java).setAction(action).apply { kind?.let { putExtra("kind", it) } },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .setAuthenticationRequired(false)      // auf dem Sperrbildschirm ohne Entsperren
            .build()
        // aktuelle Zeiten aus dem letzten Push (nicht die vom Start der Aufzeichnung)
        val live = s?.info?.let { liveRow(this, it) }
        val reached = s?.events?.mapNotNull { it.station }?.toSet().orEmpty()
        val stops = s?.info?.stops.orEmpty()
        val departed = s != null && isDeparted(s)
        val next = stops.firstOrNull { it !in reached && it != s?.info?.from }
        val arrTo = live?.arrExpected ?: s?.info?.let { it.dbExpected[it.to] ?: it.planned[it.to] }
        val kmh = s?.points?.let { Analyzer.speedKmh(it) }
        val title: String
        val body: String
        val trip = de.rb64.live.Repo.load(this)?.trips?.firstOrNull { it.train == s?.info?.train }
        val L = de.rb64.live.LiveCard
        val bar: de.rb64.live.LiveCard.Bar?
        var chip: String? = null
        var countdown: Long? = null
        var badge: de.rb64.live.LiveCard.Badge? = null
        // vor der Abfahrt: Position live von Mitfahrenden im Zug (frischer als die Daten der DB), deutlich gekennzeichnet
        val livePos = if (departed || live?.cancelled == true) null
            else s?.info?.train?.let { de.rb64.live.LiveGps.positions(this)[it] }
        if (!departed) {
            // noch am Bahnsteig: "Zug kommt" statt "Fahrt laeuft"; die Leiste zeigt, wie der Zug auf deinen Bahnhof zufaehrt
            val dep = live?.depExpected ?: s?.info?.depPlanned
            val auto = s != null && isAuto(this, s)
            val next = if (live?.cancelled == true) s?.let { nextRow(it) } else null
            title = when {
                live?.cancelled == true -> "${s?.info?.train ?: ""} fällt aus"
                auto -> "Aufzeichnung bereit · ${s?.info?.train ?: ""} → ${s?.info?.to ?: ""}"
                else -> "Wartet auf ${s?.info?.train ?: ""} → ${s?.info?.to ?: ""}"
            }
            body = if (live?.cancelled == true)
                (next?.let { "Nächster Zug ${it.depExpected}" + (if (it.depDelay >= 1) " (+${it.depDelay})" else "") + " – antippen: „Nächsten Zug“" }
                    ?: "Kein anderer Zug in den Daten.")
            else listOfNotNull("ab $dep" + (live?.depDelay?.takeIf { it >= 1 }?.let { " (+$it)" } ?: ""),
                live?.platform?.let { "Gleis $it" },
                livePos?.let { "Zug live ${de.rb64.live.Notifier.nearName(it.seq) ?: "unterwegs"}" } ?: live?.whereText(),
                if (auto) "GPS läuft, bis du einsteigst" else null).joinToString(" · ")
            if (live?.cancelled == true && s != null && !cancelAlerted) { cancelAlerted = true; noticeCancelled(s, next) }
            val toHigher = stops.size >= 2 && L.seqOf(stops.last()) > L.seqOf(stops.first())
            bar = s?.info?.from?.let { L.approach(it, toHigher, livePos?.seq ?: trip?.pos ?: -1.0) }
                ?: de.rb64.live.LiveCard.Bar(stops, 0.0, stops.lastIndex, null)
            countdown = L.countdown(live?.depEpoch ?: s?.info?.depEpochPlanned ?: 0L)
            badge = live?.platform?.let { de.rb64.live.LiveCard.Badge.Platform(it) }
            chip = dep?.let { "ab $it" }
        } else {
            // Zug-Symbol nach deinem GPS (gleitend), sonst nach Daten; Ausstieg rot, Kreuzung bernsteinfarben
            val lp = s?.points?.lastOrNull()
            val seqNow = lp?.let { de.rb64.live.LiveGps.seqAt(it.lat, it.lon) } ?: trip?.pos?.takeIf { it >= 0 }
            val cross = L.crossingIndex(trip, stops, seqNow)
            bar = de.rb64.live.LiveCard.Bar(stops, seqNow?.let { L.fraction(stops, it) } ?: 0.0, stops.lastIndex, cross,
                delay = live?.arrDelay, start = true)
            badge = live?.arrDelay?.let { de.rb64.live.LiveCard.Badge.Delay(it) }
            val crossName = cross?.let { stops[it] }
            val lastEv = s?.events?.lastOrNull()
            val waitingCross = crossName != null && lastEv?.station == crossName && lastEv.dep == null
            val delay = live?.arrDelay
            val nextTime = next?.let { n -> live?.stops?.firstOrNull { it.name == n }?.time?.ifBlank { null } ?: s?.info?.dbExpected?.get(n) }
            // Titel kurz halten (Always-on-Display schneidet sonst ab): was als Naechstes passiert
            title = when {
                waitingCross -> "Wartet in $crossName auf Gegenzug"
                next == null -> "${s?.info?.train ?: ""} → ${s?.info?.to ?: ""}"
                else -> (if (next == s?.info?.to) "Ausstieg " else "Nächster Halt ") + next + (nextTime?.let { " · $it" } ?: "")
            }
            val mins = live?.arrEpoch?.takeIf { it > 0 }?.let { ((it - System.currentTimeMillis()) / 60_000L).toInt() }
            body = listOfNotNull(
                if (delay == null) null else if (delay >= 1) "+$delay" else "pünktlich",
                if (next != null && next != s?.info?.to) (if (mins != null && mins in 1..90) "Ausstieg in $mins min" else arrTo?.let { "an $it" }) else null,
                kmh?.let { "$it km/h" },
            ).joinToString(" · ").ifBlank { text }
            chip = L.chipFor(delay, arrTo)
        }
        val b = Notification.Builder(this, CH_RIDE)
            .setSmallIcon(if (livePos != null) R.drawable.ic_notify_live else R.drawable.ic_notify)   // Statusleiste: live
            .setContentTitle(title)
            .setContentText(body)
        if (bar != null) L.apply(this, b, bar, chip, countdown, badge)
        b.setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(PendingIntent.getActivity(this, 4, Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP), PendingIntent.FLAG_IMMUTABLE))
        // Knoepfe je Phase: wartend nur "Nicht mitfahren" (bei Ausfall dazu "Naechsten Zug"), im Zug Markieren + Beenden
        if (departed) b.addAction(act("Signal", ACTION_TAG, "signal", 11)).addAction(act("Sehr voll", ACTION_TAG, "voll", 12))
        else if (s != null && liveRow(this, s.info)?.cancelled == true && nextRow(s) != null) b.addAction(act("Nächsten Zug", ACTION_NEXT, null, 14))
        return b.addAction(act(if (departed) "Fahrt beenden" else "Nicht mitfahren", ACTION_STOP, null, 13)).build()
    }

    override fun onDestroy() {
        ticker.removeCallbacks(tick)
        loc.removeLocationUpdates(cb)
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "de.rb64.live.RIDE_START"
        const val ACTION_TAG = "de.rb64.live.RIDE_TAG"
        const val ACTION_STOP = "de.rb64.live.RIDE_STOP"
        const val ACTION_REFRESH = "de.rb64.live.RIDE_REFRESH"
        const val ACTION_NEXT = "de.rb64.live.RIDE_NEXT"
        const val NOTICE_ID = 6404

        /** Automatisch gestartet (nicht per "Ich fahre mit")? */
        fun isAuto(ctx: Context, s: RideState) = de.rb64.live.Repo.prefs(ctx).getString("ride_auto", null) == s.info.id

        /** Ein Name je Phase, gleich in App und Benachrichtigung: wartend (bereit/wartet) oder unterwegs. */
        fun phaseTitle(ctx: Context, s: RideState): String = when {
            isDeparted(s) -> "Unterwegs: ${s.info.train} → ${s.info.to}"
            isAuto(ctx, s) -> "Aufzeichnung bereit: ${s.info.train} → ${s.info.to}"
            else -> "Wartet auf ${s.info.train} → ${s.info.to}"
        }

        /**
         * Gemessene Abfahrt am Start mit den Zuegen der Strecke vergleichen. Passt ein anderer Zug klar besser
         * (z. B. der verspaetete Vorgaenger stand noch da), wird er eingetragen; der gewaehlte bleibt in "corrected".
         */
        fun correctTrain(ctx: Context, s: RideState): RideState {
            val dep = Analyzer.departures(Analyzer.events(s.points))[s.info.from] ?: return s
            val rel = de.rb64.live.Repo.load(ctx)?.let { de.rb64.live.Repo.relById(it, s.info.relId) } ?: return s
            val cands = rel.rows.filter { !it.bus && !it.cancelled && it.depEpoch > 0 }
            val best = cands.minByOrNull { kotlin.math.abs(it.depEpoch - dep) } ?: return s
            if (best.train == s.info.train) return s
            val dBest = kotlin.math.abs(best.depEpoch - dep)
            val dCur = cands.firstOrNull { it.train == s.info.train }?.let { kotlin.math.abs(it.depEpoch - dep) } ?: Long.MAX_VALUE
            if (dBest > 6 * 60_000L || dCur - dBest < 4 * 60_000L) return s
            val n = infoFrom(rel, best).copy(id = s.info.id, corrected = s.info.corrected ?: s.info.train)
            android.util.Log.i("RideService", "Zug korrigiert: ${s.info.train} -> ${best.train}")
            return s.copy(info = n)
        }

        /** Aktuelle Daten dieser Fahrt aus dem letzten Push. */
        fun liveRow(ctx: Context, info: RideInfo): Row? =
            de.rb64.live.Repo.load(ctx)?.let { de.rb64.live.Repo.relById(it, info.relId) }?.rows?.firstOrNull { it.train == info.train }

        /** Fortschritt in Fahrtrichtung ab dem Einstieg, in Halten (seq-Differenz, negativ = falsche Richtung). */
        fun progress(s: RideState, seq: Double): Double {
            val a = de.rb64.live.LiveCard.seqOf(s.info.from); val b = de.rb64.live.LiveCard.seqOf(s.info.to)
            if (a <= 0 || b <= 0 || a == b) return 0.0
            return (seq - a) * (if (b > a) 1 else -1)
        }

        /**
         * Wirklich eingestiegen? Strenger als [isDeparted] (das steuert nur die Anzeige), damit Weggehen oder
         * Autofahren nicht als Zugfahrt gespeichert und hochgeladen wird:
         * - an einem weiteren Halt der Strecke gehalten bzw. angekommen, oder
         * - mindestens zwei Halte (bei kurzer Fahrt: fast bis zum Ziel) die Strecke entlang gekommen,
         * - und eine gemessene Abfahrt am Einstieg passt zur Zugzeit (5 min davor bis 30 min danach).
         */
        fun boarded(ctx: Context, s: RideState): Boolean {
            val stops = s.info.stops
            // nur echter Fortschritt in Fahrtrichtung zaehlt - am Ziel stehen oder in die Gegenrichtung fahren nicht
            // (sonst gilt "Burgsteinfurt -> Muenster" gewaehlt und in Muenster am Bahnsteig schon als eingestiegen)
            val prog = s.points.filter { it.acc <= 100f }.mapNotNull { p -> de.rb64.live.LiveGps.seqAt(p.lat, p.lon)?.let { progress(s, it) } }
            val low = prog.minOrNull() ?: 0.0
            val atOther = s.events.any { e -> e.station != null && e.station != s.info.from && e.station in stops &&
                de.rb64.live.LiveCard.seqOf(e.station).let { q -> q > 0 && progress(s, q.toDouble()) > low + 0.5 } }
            val span = kotlin.math.abs(de.rb64.live.LiveCard.seqOf(s.info.to) - de.rb64.live.LiveCard.seqOf(s.info.from))
            val need = minOf(2.0, span - 0.2)
            var runMin = Double.MAX_VALUE
            val far = need > 0 && prog.any { q -> runMin = minOf(runMin, q); q - runMin >= need }
            val dep = Analyzer.departures(s.events)[s.info.from]
            val expected = liveRow(ctx, s.info)?.depEpoch ?: s.info.depEpochPlanned
            val timeOk = dep == null || expected <= 0 || dep in (expected - 5 * 60_000L)..(expected + 30 * 60_000L)
            return timeOk && (atOther || far)
        }

        /**
         * Gegenrichtung erkannt (die Fahrt bewegt sich fast einen Halt entgegen der gewaehlten Strecke)? Dann die Strecke
         * ab dem tatsaechlichen Abfahrtsbahnhof in Fahrtrichtung nehmen - bevorzugt eine eigene Strecke, sonst bis zum
         * Linienende - und den Zug, dessen Abfahrt dort am besten zur gemessenen passt. Sonst unveraendert zurueck.
         */
        fun correctDirection(ctx: Context, s: RideState): RideState {
            if (s.info.stops.size < 2) return s
            val dep = Analyzer.departures(s.events).minByOrNull { it.value } ?: return s
            // nur genaue Punkte ab kurz vor der ersten gemessenen Abfahrt (kein grober erster Fix, kein Weg zum Bahnhof)
            val seqs = s.points.filter { it.acc <= 60f && it.t >= dep.value - 60_000L }.mapNotNull { de.rb64.live.LiveGps.seqAt(it.lat, it.lon) }
            if (seqs.size < 10) return s
            if (progress(s, seqs.last()) - progress(s, seqs.first()) > -0.8) return s
            val a = de.rb64.live.LiveCard.seqOf(dep.key)
            if (a <= 0) return s
            val toHigher = seqs.last() > seqs.first()
            val snap = de.rb64.live.Repo.load(ctx) ?: return s
            // eigene Strecke in Fahrtrichtung: ab dem Abfahrtsbahnhof, sonst eine, auf der er liegt (Abfahrt in Zentrum
            // Nord gemessen, Strecke Muenster -> Burgsteinfurt); sonst bis zum Linienende
            val dirs = de.rb64.live.Repo.favs(ctx).flatMap { listOf(it.a to it.b, it.b to it.a) }.filter { (x, y) -> (y > x) == toHigher }
            fun on(x: Int, y: Int) = if (toHigher) a in x until y else a in (y + 1)..x
            // zuerst die Rueckrichtung der gewaehlten Fahrt (meist ist genau die gemeint), dann eigene Strecken
            val back = de.rb64.live.LiveCard.seqOf(s.info.to) to de.rb64.live.LiveCard.seqOf(s.info.from)
            val fav = back.takeIf { (x, y) -> x > 0 && y > 0 && (y > x) == toHigher && on(x, y) }
                ?: dirs.firstOrNull { it.first == a }
                ?: dirs.filter { (x, y) -> on(x, y) }.maxByOrNull { (x, y) -> kotlin.math.abs(y - x) }
            val target = fav?.second ?: (if (toHigher) Stations.all.size else 1)
            if (target == a) return s
            val rel = runCatching { snap.rel(a, target) }.getOrNull() ?: return s
            val best = rel.rows.filter { !it.bus && !it.cancelled && it.depEpoch > 0 }.minByOrNull { kotlin.math.abs(it.depEpoch - dep.value) } ?: return s
            if (kotlin.math.abs(best.depEpoch - dep.value) > 10 * 60_000L) return s
            // Aufzeichnung begann schon am Anfang dieser Strecke (nur die Abfahrt dort nicht erkannt, z. B. Start im
            // anfahrenden Zug in Muenster Hbf): dieselbe Fahrt ab dort
            val x = fav?.first
            val fromRel = if (x != null && x != a && kotlin.math.abs(seqs.first() - x) < 0.25)
                runCatching { snap.rel(x, target) }.getOrNull() else null
            val fromRow = fromRel?.rows?.firstOrNull { it.train == best.train && !it.bus }
            val info = if (fromRel != null && fromRow != null) infoFrom(fromRel, fromRow) else infoFrom(rel, best)
            return s.copy(info = info.copy(id = s.info.id, corrected = s.info.corrected ?: s.info.train, weather = s.info.weather))
        }

        /**
         * Aufzeichnung startet am gewaehlten Ziel und weit weg vom Start (genauer Standort, noch nichts abgefahren):
         * dann ist die Gegenrichtung gemeint - der naechste Zug von hier zurueck (hoechstens 45 min hin). Sonst unveraendert.
         */
        fun correctAtStart(ctx: Context, s: RideState): RideState {
            if (s.events.any { it.dep != null }) return s
            if ((Analyzer.speedKmh(s.points) ?: 0) >= 18) return s     // faehrt schon: correctDirection uebernimmt
            val p = s.points.lastOrNull { it.acc in 0f..60f } ?: return s
            val to = Stations.byName(s.info.to) ?: return s
            val from = Stations.byName(s.info.from) ?: return s
            if (to.distanceTo(p.lat, p.lon) > maxOf(to.fenceM, 150f) + 100f) return s
            if (from.distanceTo(p.lat, p.lon) < 2000f) return s
            val a = de.rb64.live.LiveCard.seqOf(s.info.to); val b = de.rb64.live.LiveCard.seqOf(s.info.from)
            if (a <= 0 || b <= 0) return s
            val snap = de.rb64.live.Repo.load(ctx) ?: return s
            val rel = runCatching { snap.rel(a, b) }.getOrNull() ?: return s
            val now = System.currentTimeMillis()
            val row = rel.rows.filter { !it.bus && !it.cancelled && it.depEpoch >= now - 3 * 60_000L }.minByOrNull { it.depEpoch } ?: return s
            if (row.depEpoch > now + 45 * 60_000L) return s
            return s.copy(info = infoFrom(rel, row).copy(id = s.info.id, corrected = s.info.corrected ?: s.info.train, weather = s.info.weather))
        }

        /** Wie eine Zugfahrt: mindestens 1,5 Halteabstaende die Strecke entlang und dabei >= 40 km/h (genaue Punkte). */
        fun looksLikeTrainRide(s: RideState): Boolean {
            val good = s.points.filter { it.acc <= 60f }
            val q = good.mapNotNull { de.rb64.live.LiveGps.seqAt(it.lat, it.lon) }
            if (q.size < 10) return false
            return (q.max() - q.min()) >= 1.5 && (Analyzer.maxKmh(good) ?: 0) >= 40
        }

        /** Abfahrt am Einstieg gemessen und zur Zugzeit passend (5 min davor bis 30 min danach)? */
        fun depAtTrainTime(ctx: Context, s: RideState): Boolean {
            val dep = Analyzer.departures(s.events)[s.info.from] ?: return false
            val expected = liveRow(ctx, s.info)?.depEpoch ?: s.info.depEpochPlanned
            return expected <= 0 || dep in (expected - 5 * 60_000L)..(expected + 30 * 60_000L)
        }

        /**
         * Hat der Zug den Starthalt schon verlassen? Spaeterer Halt erreicht - oder Abfahrt gemessen bzw. schnell unterwegs
         * UND dabei aus dem Bereich des Einstiegsbahnhofs heraus. Wer am Bahnsteig hin und her geht, wartet noch
         * (sonst sprang die Anzeige zwischen "Wartet" und "Unterwegs", und die Karte zeigte den eigenen Standort als Zug).
         */
        fun isDeparted(s: RideState): Boolean {
            if (s.events.any { it.station != null && it.station != s.info.from }) return true
            fun away(p: Pt) = p.acc <= 100f && Stations.near(p.lat, p.lon)?.name != s.info.from
            val dep = Analyzer.departures(s.events)[s.info.from]
            if (dep != null) {
                // nach der gemessenen Abfahrt einmal sicher ausserhalb gewesen: bleibt abgefahren (auch bei Halt vor dem Signal)
                for (i in s.points.indices.reversed()) {
                    val p = s.points[i]
                    if (p.t < dep) break
                    if (away(p)) return true
                }
            }
            val last = s.points.lastOrNull() ?: return false
            return (Analyzer.speedKmh(s.points) ?: 0) >= 25 && away(last)
        }

        /** Neue Daten angekommen: laufende Fahrt-Benachrichtigung mit aktuellen Zeiten neu zeichnen. */
        fun refresh(ctx: Context) {
            RideStore.init(ctx)
            if (RideStore.state.value == null) return
            runCatching { ctx.startService(Intent(ctx, RideService::class.java).setAction(ACTION_REFRESH)) }
        }
        const val CH_RIDE = "rb64_ride2"          // neu: Wichtigkeit laesst sich nachtraeglich nicht aendern
        const val CH_PROMPT = "rb64_ride_prompt"
        const val NOTIF_ID = 6401
        const val DONE_NOTIF_ID = 6402
        const val PROMPT_NOTIF_ID = 6403

        fun createChannel(ctx: Context) {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.deleteNotificationChannel("rb64_ride")
            // DEFAULT statt LOW: "lautlose" Benachrichtigungen blendet Android auf dem Sperrbildschirm oft aus
            nm.createNotificationChannel(NotificationChannel(CH_RIDE, "Laufende Fahrt", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Aufzeichnung mit Knöpfen Signal/voll/Beenden, auch auf dem Sperrbildschirm"
                setSound(null, null); enableVibration(false); setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            })
            nm.createNotificationChannel(NotificationChannel(CH_PROMPT, "Mitfahr-Vorschlag am Bahnhof", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "„Ich fahre mit“ für den nächsten Zug, mit Vibration, direkt vom Sperrbildschirm startbar"
                setSound(null, null); enableVibration(true); vibrationPattern = longArrayOf(0, 200, 120, 200)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            })
        }

        /** Fahrtdaten aus einer Zeile der Abfahrtsliste. */
        fun infoFrom(rel: Rel, r: Row): RideInfo {
            val stops = r.stops.map { it.name }.ifEmpty { listOf(rel.from, rel.to) }
            val expected = r.stops.associate { it.name to it.time }.filterValues { it.isNotBlank() }
            return RideInfo(
                id = UUID.randomUUID().toString(), relId = rel.id, train = r.train, from = rel.from, to = rel.to,
                depPlanned = r.depPlanned, depEpochPlanned = r.depEpoch - r.depDelay * 60_000L,
                stops = stops, planned = mapOf(rel.from to r.depPlanned, rel.to to r.arrPlanned),
                dbExpected = expected + mapOf(rel.from to r.depExpected, rel.to to r.arrExpected),
            )
        }

        fun startIntent(ctx: Context, info: RideInfo): Intent =
            Intent(ctx, RideService::class.java).setAction(ACTION_START).putExtra("info", infoToJson(info))

        fun start(ctx: Context, info: RideInfo) = ctx.startForegroundService(startIntent(ctx, info))

        private fun infoToJson(i: RideInfo) = RideStore.toJson(RideState(i, 0)).getJSONObject("info").toString()
        private fun infoFromJson(s: String): RideInfo = RideStore.fromJson(
            org.json.JSONObject().put("info", org.json.JSONObject(s)).put("started", 0L)).info
    }
}
