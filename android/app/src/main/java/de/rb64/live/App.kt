package de.rb64.live

import android.app.Application
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

class App : Application() {
    @OptIn(androidx.compose.runtime.ExperimentalComposeRuntimeApi::class)
    override fun onCreate() {
        super.onCreate()
        CrashReport.install(this)          // Abstuerze speichern; beim naechsten Oeffnen fragt die App, ob senden
        // Compose-Abstuerze mit "Composition stack trace" (welche Ansicht) - fuer den Absturzbericht. Im Release (R8)
        // gibt es keine Quellinfos; dort nur ueber Gruppenschluessel, die tools/retrace.py mit der mapping.txt aufloest
        runCatching {
            androidx.compose.runtime.Composer.setDiagnosticStackTraceMode(
                if (BuildConfig.DEBUG) androidx.compose.runtime.tooling.ComposeStackTraceMode.SourceInformation
                else androidx.compose.runtime.tooling.ComposeStackTraceMode.GroupKeys)
        }
        Notifier.createChannels(this)
        de.rb64.live.ride.RideService.createChannel(this)
        de.rb64.live.ride.MonthReviews.createChannel(this)
        runCatching { de.rb64.live.ride.Sharing.cleanup(this) }   // alte Teilen-Bilder aus dem Zwischenspeicher
        de.rb64.live.ride.RideStore.init(this)
        de.rb64.live.ride.Fences.sync(this)
        // Fahrt beginnt, faehrt ab oder endet: Widget sofort neu (oben steht dann dein Zug bzw. wieder der naechste)
        CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
            de.rb64.live.ride.RideStore.state
                .map { s -> s?.let { Triple(it.info.id, it.info.train, de.rb64.live.ride.RideService.isDeparted(it)) } }
                .distinctUntilChanged().drop(1)
                .collect { runCatching { de.rb64.live.widget.Rb64WidgetProvider.updateAll(this@App) } }
        }
        // Rueckfallebene: alle 15 min (Android-Minimum) frische Daten anfordern und Widget neu zeichnen
        WorkManager.getInstance(this).enqueueUniquePeriodicWork(
            "rb64-refresh",
            ExistingPeriodicWorkPolicy.UPDATE,
            PeriodicWorkRequestBuilder<RefreshWorker>(15, TimeUnit.MINUTES).build(),
        )
        // Firebase-Token bei der VM anmelden (ueber Firestore, nur wenn neu)
        Cloud.registerToken(this)
        Cloud.retryPendingRide(this)
    }
}
