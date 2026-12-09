package de.rb64.live

import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import de.rb64.live.ui.Dim
import de.rb64.live.ui.LocalVis
import de.rb64.live.ui.NeutralPill
import de.rb64.live.ui.Pill
import de.rb64.live.ui.Rb
import de.rb64.live.ui.RbButton
import de.rb64.live.ui.RbCard
import de.rb64.live.ui.RbIcons
import de.rb64.live.ui.Ts
import de.rb64.live.ui.relTime
import de.rb64.live.ui.relShort

/* ------------------------------------------------------------------ Status nach Regeln v2
 * Pille nur bei Abweichung (ab +3 oder Ausfall); nur dann ist die Zeit farbig.
 * Veraltete Daten: keine Statusfarben (nichts soll "sicher puenktlich" aussehen). */

@Composable
private fun delayColor(d: Int, stale: Boolean): Color? = when {
    stale -> null
    d >= 6 -> Rb.c.bad
    d >= 3 -> Rb.c.warn
    else -> null
}

@Composable
fun Row.depColor(stale: Boolean): Color = when {
    cancelled -> Rb.c.muted
    bus -> Rb.c.onSurface
    else -> delayColor(depDelay, stale) ?: Rb.c.onSurface
}

@Composable
fun Row.arrColor(stale: Boolean): Color = if (cancelled || bus) Rb.c.muted else delayColor(arrDelay, stale) ?: Rb.c.onSurface

@Composable
fun StatusPill(r: Row, stale: Boolean, arrOnly: Boolean = false) {
    // im Zug zaehlt nur noch die Ankunft
    @Suppress("NAME_SHADOWING") val r = if (arrOnly && !r.cancelled) r.copy(depDelay = r.arrDelay) else r
    when {
        r.splitDelay() -> SplitPill(r, stale)
        r.cancelled -> if (stale) NeutralPill("fällt aus") else Pill("fällt aus", Rb.c.bad, Rb.c.badBg)
        r.bus -> NeutralPill("Ersatzbus")
        r.depDelay >= 3 && stale -> NeutralPill("+${r.depDelay}")
        r.depDelay >= 6 -> Pill("+${r.depDelay}", Rb.c.bad, Rb.c.badBg)
        r.depDelay >= 3 -> Pill("+${r.depDelay}", Rb.c.warn, Rb.c.warnBg)
    }
}

/** "+6 › +15": Abfahrt › Ankunft. Farbe nach der groesseren Verspaetung, die kleinere tritt zurueck. */
@Composable
private fun SplitPill(r: Row, stale: Boolean) {
    val worst = maxOf(r.depDelay, r.arrDelay)
    val fg = delayColor(worst, stale) ?: Rb.c.muted
    val bg = if (stale) Rb.c.line else if (worst >= 6) Rb.c.badBg else Rb.c.warnBg
    val arrWorse = r.arrDelay >= r.depDelay
    val muted = androidx.compose.ui.text.SpanStyle(color = Rb.c.muted)
    Pill(androidx.compose.ui.text.buildAnnotatedString {
        append("${plusMin(r.depDelay)} › ${plusMin(r.arrDelay)}")
        val cut = plusMin(r.depDelay).length
        if (arrWorse) addStyle(muted, 0, cut + 2) else addStyle(muted, cut, length)
    }, fg, bg)
}

private fun Row.hasPill() = cancelled || bus || depDelay >= 3 || splitDelay()

/** Fahrt als ein Satz fuer TalkBack: "7 Uhr 33, heute 7 Uhr 40, 7 Minuten später, wartet in Altenberge". */
fun Row.spoken(): String {
    fun t(hm: String) = hm.split(":").let { "${it[0].trimStart('0').ifEmpty { "0" }} Uhr ${it.getOrElse(1) { "" }}" }
    val parts = mutableListOf(t(depPlanned))
    when {
        cancelled -> parts += "fällt aus"
        depDelay >= 1 -> { parts += "heute ${t(depExpected)}"; parts += "$depDelay Minuten später" }
        else -> parts += "pünktlich"
    }
    if (!cancelled) parts += "Ankunft ${t(arrExpected)}" +
        if (!splitDelay()) "" else if (arrDelay >= 1) ", $arrDelay Minuten später" else ", pünktlich"
    reason?.let { parts += it }
    return parts.joinToString(", ")
}

/** Text, der bei Aenderung sanft von oben einrutscht (z. B. neue Abfahrtszeit); ohne "Sanfte Bewegungen" sofort. */
@Composable
fun RollingText(text: String, style: androidx.compose.ui.text.TextStyle, color: Color, decoration: TextDecoration? = null) {
    if (!LocalVis.current.animations) { Text(text, style = style, color = color, textDecoration = decoration); return }
    androidx.compose.animation.AnimatedContent(targetState = text, label = "zeit", transitionSpec = {
        (androidx.compose.animation.slideInVertically { -it } + androidx.compose.animation.fadeIn()) togetherWith
            (androidx.compose.animation.slideOutVertically { it } + androidx.compose.animation.fadeOut())
    }) { t -> Text(t, style = style, color = color, textDecoration = decoration) }
}

/** Kleines Symbol: Echtzeit (Funkwellen) oder nur Fahrplan (Uhr). */
@Composable
fun SourceIcon(r: Row) {
    Icon(if (r.realtime) RbIcons.live else RbIcons.clock,
        if (r.realtime) "Echtzeit" else "nur Fahrplan", tint = Rb.c.muted, modifier = Modifier.size(Dim.iconSmall))
}

/** Zeiten einer Fahrt: neue Zeit (farbig nur bei Pille), Plan klein durchgestrichen, Ankunft. */
@Composable
private fun TimesLine(r: Row, stale: Boolean, big: Boolean) {
    val strike = if (r.cancelled) TextDecoration.LineThrough else null
    Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(Dim.s8)) {
        RollingText(if (r.cancelled) r.depPlanned else r.depExpected, Ts.title, r.depColor(stale), strike)
        // Planzeit lesbar als Einordnung (nicht durchgestrichen)
        if (!r.cancelled && r.depDelay >= 1) Text("Plan ${r.depPlanned}", style = Ts.small, color = Rb.c.muted,
            modifier = Modifier.padding(bottom = 2.dp))
        Text("→ " + (if (r.cancelled) r.arrPlanned else r.arrExpected), style = if (big) Ts.title else Ts.text,
            color = if (big) r.arrColor(stale) else Rb.c.muted, textDecoration = strike)
        if (big && r.arrPlatform != null && !r.cancelled) Text("an Gl. ${r.arrPlatform}", style = Ts.small, color = Rb.c.muted,
            modifier = Modifier.padding(bottom = 2.dp))
        if (!r.cancelled) Box(Modifier.padding(bottom = 4.dp)) { SourceIcon(r) }
    }
}

/* ------------------------------------------------------------------ Naechster Zug (Hero) */
@Composable
fun HeroCard(
    r: Row, now: Long, stale: Boolean,
    rideHere: Boolean, canRide: Boolean,
    onOpen: () -> Unit, onRide: () -> Unit, onStopRide: () -> Unit,
    pinned: Boolean = false, rideDeparted: Boolean = false,
    vehicle: VehicleView? = null, onTogglePin: (() -> Unit)? = null,
    notes: List<String> = emptyList(),
) {
    // Fahrzeug noch unterwegs zur Wende: dann steht der Zug nicht schon am Einstieg
    @Suppress("NAME_SHADOWING") val r = if (vehicle != null && vehicle.state != VehicleView.State.ARRIVED && r.marker == 0.0) r.copy(marker = -1.0) else r
    RbCard(onClick = onOpen, modifier = Modifier.semantics(mergeDescendants = true) {
        contentDescription = (if (pinned) "Dein Zug, angeheftet, " else "Nächster Zug, ") + r.spoken()
    }) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (pinned) Icon(RbIcons.pin, null, tint = Rb.c.primary, modifier = Modifier.size(Dim.iconSmall).padding(end = 0.dp))
            if (pinned) Spacer(Modifier.width(Dim.s4))
            // Phase: vor der Abfahrt / gleich einsteigen / du wartest (Aufzeichnung) / unterwegs
            val vis0 = LocalVis.current
            val base = if (pinned) "Dein Zug" else "Nächster Zug"
            val toDep = r.depEpoch - now
            val label = when {
                r.cancelled -> base
                rideHere && rideDeparted -> "Unterwegs · Ankunft in"
                rideHere -> "Wartet auf Abfahrt · in"
                toDep < 2 * 60_000 -> base
                vis0.relTime -> "$base · Abfahrt in"
                else -> "$base · Abfahrt"
            }
            Text(label, style = Ts.smallStrong, color = if (pinned || rideHere) Rb.c.primary else Rb.c.muted,
                modifier = Modifier.weight(1f))
            // auf einen Blick: auch "pünktlich" zeigen (Echtzeit vorhanden), nicht nur Verspaetungen
            val onBoard = rideHere && rideDeparted
            val late = if (onBoard) r.arrDelay else r.depDelay
            if (!r.cancelled && !r.bus && (onBoard || !r.splitDelay()) && r.realtime && !stale && late <= 0) Pill("pünktlich", Rb.c.ok, Rb.c.okBg)
            else StatusPill(r, stale, arrOnly = onBoard)
        }
        Spacer(Modifier.height(Dim.s4))
        val vis = LocalVis.current
        val boarding = !r.cancelled && !rideHere && r.depEpoch - now < 2 * 60_000
        if (boarding) {
            // gleich geht's los: Aufforderung + Gleis gross
            RollingText("Jetzt einsteigen", Ts.big, Rb.c.onSurface)
            r.platform?.let { Text("Gleis $it", style = Ts.title, color = Rb.c.onSurface) }
            Spacer(Modifier.height(Dim.s4))
            TimesLine(r, stale, big = true)
        } else if (vis.relTime || r.cancelled || rideHere) {
            val big = when {
                r.cancelled -> "fällt aus"
                rideHere && rideDeparted -> relShort(r.arrEpoch, now)
                else -> relShort(r.depEpoch, now)
            }
            RollingText(big, if (vis.bigTime) Ts.heroXL else Ts.hero, if (r.cancelled) Rb.c.bad else Rb.c.onSurface)
            Spacer(Modifier.height(Dim.s4))
            HeroTimes(r, stale)
        } else {
            // ohne "in X min": Abfahrt gross (Plan klein daneben), darunter nur die Ankunft
            Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(Dim.s8)) {
                RollingText(r.depExpected, if (vis.bigTime) Ts.heroXL else Ts.hero, r.depColor(stale))
                if (r.depDelay >= 1) Text("Plan ${r.depPlanned}", style = Ts.text, color = Rb.c.muted,
                    modifier = Modifier.padding(bottom = 6.dp))
            }
            Text("→ ${r.arrExpected}" + (r.arrPlatform?.let { " · an Gl. $it" } ?: ""), style = Ts.title, color = r.arrColor(stale))
        }
        if (vis.stopStrip && !r.cancelled && !r.bus && r.stops.size >= 2) {
            if (r.marker in 0.0..1.0 && r.marker > 0.0) { Spacer(Modifier.height(Dim.s12)); StopStrip(r, stale) }
            else if (r.before != null && vehicle == null) { Spacer(Modifier.height(Dim.s12)); ApproachStrip(r, stale) }
        }
        // Status in einer Zeile: wo der Zug ist und warum er spaeter kommt
        val why = if (r.cancelled) null else r.reason?.replaceFirstChar { it.uppercase() }
            ?.let { if (r.ownForecast && vis.source) "Vermutlich: $it" else it }
        val where = if (vehicle == null && !r.cancelled) r.whereText() else null
        val status = listOfNotNull(where, why).joinToString(" · ")
        if (status.isNotEmpty()) {
            Spacer(Modifier.height(Dim.s8))
            Text(status, style = Ts.text, color = Rb.c.onSurface, maxLines = 3)
        }
        // "Wo ist mein Zug?": Fahrzeug, das gleich als dieser Zug faehrt (nur vor dem Start)
        if (vehicle != null && !r.cancelled && !rideDeparted) {
            Spacer(Modifier.height(Dim.s8))
            VehicleLine(vehicle)
        }
        val src = if (vis.source) r.sourceText() else null
        // "meist +7" nur zeigen, wenn es heute anders ist - sonst steht dieselbe Zahl doppelt da
        val hist = if (vis.history && r.hist?.let { r.cancelled || kotlin.math.abs(it.median - r.depDelay) >= 2 } == true)
            r.histShort()?.let { "sonst $it" } else null
        if (src != null || hist != null) {
            Spacer(Modifier.height(Dim.s8))
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (src != null) {
                    Icon(RbIcons.trend, null, tint = Rb.c.primary, modifier = Modifier.size(Dim.iconSmall))
                    Spacer(Modifier.width(Dim.s4))
                    Text(src, style = Ts.smallStrong, color = Rb.c.primary, modifier = Modifier.weight(1f))
                } else Spacer(Modifier.weight(1f))
                if (hist != null) Text(hist, style = Ts.small, color = Rb.c.muted)
            }
        }
        // Hauptaktion: angeheftet "Ich fahre mit" (gross); Anheften selbst ist eine Nebenaktion (leise, rechts)
        val canPin = onTogglePin != null && !pinned && !r.cancelled && r.arrEpoch > now
        if (rideHere || (canRide && !canPin)) {
            Spacer(Modifier.height(Dim.s12))
            if (rideHere) RbButton(if (rideDeparted) "Fahrt beenden" else "Nicht mitfahren",
                onStopRide, Modifier.fillMaxWidth(), icon = RbIcons.stop, primary = false)
            else RbButton("Ich fahre mit", onRide, Modifier.fillMaxWidth(), icon = RbIcons.play)
        }
        if (notes.isNotEmpty() || (canPin && !rideHere)) {
            Spacer(Modifier.height(Dim.s12))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Dim.s8)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Dim.s4)) {
                    notes.forEach { NoteChip(it) }
                }
                if (canPin && !rideHere) RbButton("Anheften", onTogglePin!!, icon = RbIcons.pin, primary = false)
            }
        }
    }
}

/** Kurzer Hinweis (z. B. Wetterwarnung) als kleiner Chip in der Karte statt als Banner darueber. */
@Composable
private fun NoteChip(text: String) {
    Row(Modifier.clip(RoundedCornerShape(999.dp)).background(Rb.c.warnBg).padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Icon(RbIcons.warning, null, tint = Rb.c.warn, modifier = Modifier.size(14.dp))
        Spacer(Modifier.width(Dim.s4))
        Text(text.removePrefix("Wetterwarnung: "), style = Ts.small, color = Rb.c.warn, maxLines = 2)
    }
}

/** Zeiten des naechsten Zugs in einer Zeile: "15:14  statt 15:07 · an Haeger 15:36 · Gl. 1". */
@Composable
private fun HeroTimes(r: Row, stale: Boolean) {
    val strike = if (r.cancelled) TextDecoration.LineThrough else null
    val dest = r.stops.lastOrNull()?.name
    val rest = buildList {
        if (!r.cancelled && r.depDelay >= 1) add("statt ${r.depPlanned}")
        if (dest != null) add("an $dest ${if (r.cancelled) r.arrPlanned else r.arrExpected}")
        if (!r.cancelled) r.platform?.let { add("Gl. $it") }
    }.joinToString(" · ")
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(if (r.cancelled) r.depPlanned else r.depExpected, style = Ts.title, color = r.depColor(stale), textDecoration = strike)
        Spacer(Modifier.width(Dim.s8))
        Text(rest, style = Ts.text, color = Rb.c.muted, textDecoration = strike, modifier = Modifier.weight(1f, fill = false))
        if (!r.cancelled) { Spacer(Modifier.width(Dim.s4)); SourceIcon(r) }
    }
}

/**
 * Vor der Abfahrt: wie der Zug auf deinen Bahnhof zufaehrt (wie die Live-Karte auf dem Sperrbildschirm) -
 * bis zu drei Halte davor und dein Bahnhof, der Zug als Symbol dort, wo er laut Daten gerade ist.
 */
@Composable
fun ApproachStrip(r: Row, stale: Boolean) {
    val home = r.stops.firstOrNull()?.name ?: return
    val at = r.before ?: return
    val hs = LiveCard.seqOf(home); val bs = LiveCard.seqOf(at)
    if (hs <= 0 || bs <= 0) return
    // Richtung: vom Ort des Zugs auf den Einstieg zu (steht er schon da, aus Richtung der Fahrt davor)
    val dir = when {
        bs != hs -> if (bs < hs) 1 else -1
        r.stops.size >= 2 && LiveCard.seqOf(r.stops[1].name) > hs -> 1
        else -> -1
    }
    val near = kotlin.math.abs(hs - bs) <= 3
    // zwischen zwei Halten: ab dem zuletzt verlassenen zeigen, damit der Zug zwischen zwei Punkten steht (nicht auf dem naechsten)
    val fs = r.beforeFrom?.let { LiveCard.seqOf(it) } ?: -1
    val start = if (fs > 0 && kotlin.math.abs(hs - fs) <= 3) fs else bs
    // links beginnt die Leiste immer dort, wo die linke Beschriftung hinzeigt (kommt der Zug aus Altenberge nach Haeger:
    // nur Altenberge - Haeger, nicht noch zwei Punkte davor, die wie Halte dazwischen aussehen)
    val first = (if (near && (bs != hs || fs > 0)) start else hs - 3 * dir).coerceIn(1, de.rb64.live.ride.Stations.all.size)
    val seqs = generateSequence(first) { it + dir }.takeWhile { (it - hs) * dir <= 0 }.toList()
    if (seqs.size < 2) return
    val names = seqs.map { de.rb64.live.ride.Stations.all[it - 1].name }
    val n = names.size
    val trainAt = if (near) seqs.indexOf(bs).coerceAtLeast(0) else 0
    // zwischen zwei Halten: Symbol in die Mitte zwischen dem verlassenen und dem naechsten Halt
    val between = near && trainAt > 0 && r.beforeFrom != null
    val trainX = if (between) trainAt - 0.5f else trainAt.toFloat()
    val col = if (stale) Rb.c.graphic else delayColor(r.depDelay, false) ?: Rb.c.primary
    val track = Rb.c.line
    val surface = Rb.c.surface
    val graphic = Rb.c.graphic
    BoxWithConstraints(Modifier.fillMaxWidth().height(46.dp)) {
        val w = maxWidth
        fun x(i: Float) = (w - 16.dp) * (i / (n - 1)) + 8.dp
        fun x(i: Int) = x(i.toFloat())
        Box(Modifier.offset(x = 8.dp, y = 12.dp).width(w - 16.dp).height(4.dp).clip(RoundedCornerShape(999.dp)).background(track))
        if (trainX > 0f) Box(Modifier.offset(x = 8.dp, y = 12.dp).width(x(trainX) - 8.dp).height(4.dp)
            .clip(RoundedCornerShape(999.dp)).background(col.copy(alpha = 0.5f)))
        names.forEachIndexed { i, _ ->
            val homeDot = i == n - 1
            Box(Modifier.offset(x = x(i) - 6.dp, y = 8.dp).size(12.dp).clip(CircleShape)
                .background(surface).border(2.dp, if (homeDot) Rb.c.onSurface else graphic, CircleShape))
        }
        // Zug in Seitenansicht (wie auf dem Sperrbildschirm); weiter weg: am linken Rand, halb transparent
        androidx.compose.foundation.Image(androidx.compose.ui.res.painterResource(R.drawable.ic_tracker), null,
            modifier = Modifier.offset(x = x(trainX) - 16.dp, y = 0.dp).width(32.dp).height(16.dp)
                .alpha(if (near) 1f else 0.55f))
        // Beschriftung: wo der Zug ist (links) und dein Bahnhof (rechts)
        // steht der Zug schon an deinem Bahnhof: links nicht nochmal derselbe Name ("Häger … Häger"), sondern woher er kommt
        val here = near && trainAt == n - 1 && !between
        Text(if (here) names[0] else if (between) "aus ${r.beforeFrom}" else if (near) names[trainAt] else "… $at", style = Ts.small, color = Rb.c.muted, maxLines = 1, softWrap = false, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            modifier = Modifier.offset(y = 26.dp).width(w * 0.5f))
        Text(if (here) "$home · Zug ist da" else home, style = Ts.small, color = Rb.c.onSurface, maxLines = 1, softWrap = false, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, textAlign = TextAlign.End,
            modifier = Modifier.offset(x = w * 0.5f, y = 26.dp).width(w * 0.5f))
    }
}

/* ------------------------------------------------------------------ Listenzeile (56) */
@Composable
fun TripRow(r: Row, stale: Boolean, pinned: Boolean = false, onClick: () -> Unit) {
    val past = r.past || r.depEpoch < System.currentTimeMillis() - 60_000
    Row(
        Modifier.fillMaxWidth().heightIn(min = Dim.row).clickable(onClick = onClick)
            .clearAndSetSemantics { contentDescription = (if (past) "abgefahren, " else "") + r.spoken() }
            .padding(horizontal = Dim.s16, vertical = Dim.s8),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Fruehere Zuege zeigen ihre tatsaechliche Verspaetung (zum Einschaetzen), nur mit "abgefahren" markiert
        Column(Modifier.weight(1f)) {
            TimesLine(r, stale, big = false)
            val why = r.reason?.takeIf { !r.cancelled && r.hasPill() }
            val caption = listOfNotNull(if (pinned) "dein Zug" else null, if (past) "abgefahren" else null,
                why?.replaceFirstChar { it.uppercase() }).joinToString(" · ")
            if (caption.isNotEmpty()) Text(caption, style = if (pinned) Ts.smallStrong else Ts.small,
                color = if (pinned) Rb.c.primary else Rb.c.muted, maxLines = 1)
        }
        Spacer(Modifier.width(Dim.s8))
        when {
            r.hasPill() -> StatusPill(r, stale)
            past && r.depDelay >= 1 -> Text("+${r.depDelay}", style = Ts.smallStrong, color = Rb.c.muted)
            past -> Text("pünktlich", style = Ts.small, color = Rb.c.muted)
            else -> r.histShort()?.takeIf { LocalVis.current.history }?.let { Text(it, style = Ts.small, color = Rb.c.muted) }
        }
    }
}

/* ------------------------------------------------------------------ Halte-Streifen */
/** Index des Halts, an dem/vor dem der Zug gerade ist (aus marker 0..1), sonst -1. */
fun herePos(r: Row): Double = if (r.marker in 0.0..1.0 && r.stops.size > 1) r.marker * (r.stops.size - 1) else -1.0

/** Waagerechte Linie mit allen Halten; Zugposition, Kreuzungshalt als Quadrat.
 *  Beschriftet: Start, Ziel, naechster Halt und Kreuzungshalt. */
@Composable
fun StopStrip(r: Row, stale: Boolean) {
    val n = r.stops.size
    val pos = herePos(r)
    val train = if (stale) Rb.c.graphic else delayColor(r.depDelay, false) ?: Rb.c.primary
    val track = Rb.c.line
    val graphic = Rb.c.graphic
    val surface = Rb.c.surface
    val nextIdx = if (pos >= 0) kotlin.math.ceil(pos).toInt().coerceIn(0, maxOf(0, n - 1)) else 0
    BoxWithConstraints(Modifier.fillMaxWidth().height(40.dp)) {
        val w = maxWidth
        fun x(i: Double) = (w - 16.dp) * (i / (n - 1)).toFloat() + 8.dp
        Box(Modifier.offset(x = 8.dp, y = 6.dp).width(w - 16.dp).height(4.dp).clip(RoundedCornerShape(999.dp)).background(track))
        if (pos > 0) Box(Modifier.offset(x = 8.dp, y = 6.dp).width(x(pos) - 8.dp).height(4.dp).clip(RoundedCornerShape(999.dp)).background(train))
        r.stops.forEachIndexed { i, s ->
            val done = pos >= 0 && i < pos - 0.01
            if (s.hang) Box(Modifier.offset(x = x(i.toDouble()) - 6.dp, y = 2.dp).size(12.dp).clip(RoundedCornerShape(4.dp))
                .background(surface).border(2.dp, Rb.c.warn, RoundedCornerShape(4.dp)))
            else Box(Modifier.offset(x = x(i.toDouble()) - 6.dp, y = 2.dp).size(12.dp).clip(CircleShape)
                .background(if (done) train else surface).border(2.dp, if (done) train else graphic, CircleShape))
            // Zwischenhalte nur beschriften, wenn das Schild nicht auf Start- oder Zielschild liegt
            val clear = i == 0 || i == n - 1 || (x(i.toDouble()) - x(0.0) >= 100.dp && x((n - 1).toDouble()) - x(i.toDouble()) >= 100.dp)
            val label = (n <= 3 || i == 0 || i == n - 1 || i == nextIdx || s.hang) && clear
            if (label) {
                val align = when (i) { 0 -> 0.dp; n - 1 -> w - 96.dp; else -> x(i.toDouble()) - 48.dp }
                Text(s.name, style = Ts.small, maxLines = 1, softWrap = false, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    color = if (s.hang) Rb.c.warn else if (i == 0 || i == n - 1) Rb.c.onSurface else Rb.c.muted,
                    textAlign = when (i) { 0 -> TextAlign.Start; n - 1 -> TextAlign.End; else -> TextAlign.Center },
                    modifier = Modifier.offset(x = align.coerceIn(0.dp, maxOf(0.dp, w - 96.dp)), y = 20.dp).width(96.dp))
            }
        }
        if (pos >= 0) Box(Modifier.offset(x = x(pos) - 8.dp, y = 0.dp).size(16.dp).clip(CircleShape).background(train)
            .border(3.dp, surface, CircleShape))
    }
}

/* ------------------------------------------------------------------ Detailblatt */
@Composable
fun TripSheet(
    rel: Rel, r: Row, now: Long, stale: Boolean, weekday: Boolean,
    rideHere: Boolean, canRide: Boolean, onRide: () -> Unit, onStopRide: () -> Unit,
    pinned: Boolean = false, onTogglePin: (() -> Unit)? = null,
    stand: String? = null, refreshing: Boolean = false, onRefresh: (() -> Unit)? = null,
    notifyOn: Boolean = false, onToggleNotify: (() -> Unit)? = null,
    vehicle: VehicleView? = null, histSeries: HistSeries? = null, pcheck: PCheck? = null,
    onShowMap: (() -> Unit)? = null,
) {
    // Fahrzeug noch unterwegs zur Wende: dann steht der Zug nicht schon am Einstieg
    @Suppress("NAME_SHADOWING") val r = if (vehicle != null && vehicle.state != VehicleView.State.ARRIVED && r.marker == 0.0) r.copy(marker = -1.0) else r
    de.rb64.live.ui.SheetBody(header = {
        Column(verticalArrangement = Arrangement.spacedBy(Dim.s4)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("${if (r.bus) "Ersatzbus" else "RB64"} ${r.train} · ${rel.from} → ${rel.to}", style = Ts.small, color = Rb.c.muted)
                    if (stand != null) Text(stand, style = Ts.small, color = if (stale) Rb.c.warn else Rb.c.muted)
                }
                if (onRefresh != null) de.rb64.live.ui.IconBtn(RbIcons.refresh, "Aktualisieren", { if (!refreshing) onRefresh() },
                    tint = Rb.c.primary, busy = refreshing)
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Dim.s8)) {
                Text(if (r.cancelled) r.depPlanned else r.depExpected, style = Ts.big, color = r.depColor(stale),
                    textDecoration = if (r.cancelled) TextDecoration.LineThrough else null)
                if (!r.cancelled && r.depDelay >= 1) Text("Plan ${r.depPlanned}", style = Ts.text, color = Rb.c.muted)
                Spacer(Modifier.weight(1f))
                StatusPill(r, stale)
            }
            if (!r.cancelled) Text(
                listOfNotNull(relTime(r.depEpoch, now).takeIf { r.depEpoch > now - 60_000 },
                    "an ${rel.to} ${r.arrExpected}" + (r.arrPlatform?.let { ", Gl. $it" } ?: ""),
                    r.platform?.let { "ab Gl. $it" }).joinToString(" · "),
                style = Ts.text, color = Rb.c.muted)
            if (onShowMap != null && !r.cancelled) de.rb64.live.ui.TextAction("Auf der Strecke ansehen", RbIcons.route, onShowMap,
                Modifier.padding(top = 2.dp).offset(x = (-8).dp))
        }
    }, footer = {
        // Hauptknopf fest unten: Anheften (dein Zug auf Sperrbildschirm/Live Update); angeheftet: "Ich fahre mit"
        val canPin = onTogglePin != null && !r.cancelled && r.arrEpoch > now
        when {
            rideHere -> RbButton(if (de.rb64.live.ride.RideStore.state.value?.let { de.rb64.live.ride.RideService.isDeparted(it) } == true) "Fahrt beenden" else "Nicht mitfahren", onStopRide, Modifier.fillMaxWidth(),
                icon = RbIcons.stop, primary = false)
            canPin && !pinned -> RbButton("Als meinen Zug anheften", onTogglePin!!, Modifier.fillMaxWidth(), icon = RbIcons.pin)
            canRide -> RbButton("Ich fahre mit", onRide, Modifier.fillMaxWidth(), icon = RbIcons.play)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Dim.s8, Alignment.CenterHorizontally)) {
            if (!rideHere && canRide && !pinned && canPin) de.rb64.live.ui.TextAction("Ich fahre mit", RbIcons.play, onRide)
            if (canPin && pinned) de.rb64.live.ui.TextAction("Nicht mehr anheften", RbIcons.pin, onTogglePin!!)
            if (onToggleNotify != null && !r.bus)
                de.rb64.live.ui.TextAction(if (notifyOn) "Nicht mehr melden" else "Bei Verspätung melden", RbIcons.announce, onToggleNotify)
        }
    }) {
        val vis = LocalVis.current
        if (stale) de.rb64.live.ui.Banner("Daten veraltet – Zeiten können nicht mehr stimmen")
        // Status in einer Zeile oben: wo der Zug ist und warum (eigene Prognose mit Erklaerung)
        if (r.ownForecast && vis.source) Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(Dim.rButton)).background(Rb.c.primaryTint).padding(Dim.s12),
            horizontalArrangement = Arrangement.spacedBy(Dim.s8),
        ) {
            Icon(RbIcons.trend, null, tint = Rb.c.primary, modifier = Modifier.size(Dim.icon))
            Column(verticalArrangement = Arrangement.spacedBy(Dim.s4)) {
                Text(r.sourceText() ?: "", style = Ts.textStrong, color = Rb.c.primary)
                Text(listOfNotNull(r.whereText(), r.reason?.let { "vermutlich ${it}" }).joinToString(" · ") +
                    ". Berechnet aus Umlauf und Kreuzungen – die DB meldet das oft erst später.", style = Ts.small, color = Rb.c.onSurface)
            }
        } else if (!r.cancelled) {
            val line = listOfNotNull(r.whereText(), r.reason?.replaceFirstChar { c -> c.uppercase() }).joinToString(" · ")
            if (line.isNotEmpty()) Text(line, style = Ts.text)
            if (!r.bus && r.dbDelay != null) Text("Unsere Prognose und die DB sagen dasselbe", style = Ts.small, color = Rb.c.muted)
        }
        // Zuglauf (Zeilen 48)
        if (r.stops.isNotEmpty() && !r.cancelled) Column {
            val pos = herePos(r)
            val train = if (stale) Rb.c.graphic else delayColor(r.depDelay, false) ?: Rb.c.primary
            // Lange Zuglaeufe kompakt: Einstieg, Ziel, Zugposition und Kreuzungshalte; der Rest auf Antippen
            var allStops by androidx.compose.runtime.saveable.rememberSaveable(r.train) { mutableStateOf(r.stops.size <= 5) }
            val keep = if (allStops) r.stops.indices.toSet() else buildSet {
                add(0); add(r.stops.lastIndex)
                if (pos >= 0 && r.stops.isNotEmpty()) add(kotlin.math.round(pos).toInt().coerceIn(0, r.stops.lastIndex))
                r.stops.forEachIndexed { i, s -> if (s.hang) add(i) }
            }
            // je Halt eine feste Gruppe (key) und kein vorzeitiges return aus der Schleife: Absturzberichte zeigten
            // ArrayIndexOutOfBounds beim Einfuegen in diese Spalte, wenn sich die ein-/ausgeblendeten Halte aenderten
            r.stops.forEachIndexed { i, s -> androidx.compose.runtime.key(i) {
                if (i !in keep) {
                    if (i - 1 in keep) {   // erste ausgeblendete Zeile einer Luecke: Platzhalter
                        val n = (i until r.stops.size).takeWhile { it !in keep }.size
                        val done = pos >= 0 && i < pos - 0.01
                        Row(Modifier.fillMaxWidth().height(Dim.touch).clip(RoundedCornerShape(Dim.rButton))
                            .clickable { allStops = true }.padding(horizontal = Dim.s8),
                            verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.width(Dim.icon).height(Dim.touch), contentAlignment = Alignment.Center) {
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                    repeat(4) { Box(Modifier.size(4.dp).clip(CircleShape).background(if (done) train else Rb.c.graphic)) }
                                }
                            }
                            Spacer(Modifier.width(Dim.s12))
                            Text(if (n == 1) "1 Halt dazwischen" else "$n Halte dazwischen", style = Ts.small, color = Rb.c.primary,
                                modifier = Modifier.weight(1f))
                            Icon(RbIcons.chevronDown, "alle Halte zeigen", tint = Rb.c.primary, modifier = Modifier.size(Dim.icon))
                        }
                    }
                } else {
                val done = pos >= 0 && i < pos - 0.01
                val here = pos >= 0 && kotlin.math.abs(pos - i) < 0.5
                val end = i == 0 || i == r.stops.size - 1
                Row(
                    // mindestens 48 hoch, mit grosser Schrift oder "wartet auf Gegenzug" hoeher (Linie waechst mit)
                    Modifier.fillMaxWidth().height(androidx.compose.foundation.layout.IntrinsicSize.Min).heightIn(min = Dim.touch)
                        .then(if (i == 0) Modifier.clip(RoundedCornerShape(Dim.rButton)).background(Rb.c.background) else Modifier)
                        .padding(horizontal = Dim.s8),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.width(Dim.icon).fillMaxHeight(), contentAlignment = Alignment.Center) {
                        if (i > 0) Box(Modifier.align(Alignment.TopCenter).width(4.dp).fillMaxHeight(0.5f).background(if (done || here) train else Rb.c.line))
                        if (i < r.stops.size - 1) Box(Modifier.align(Alignment.BottomCenter).width(4.dp).fillMaxHeight(0.5f).background(if (done) train else Rb.c.line))
                        when {
                            here -> Box(Modifier.size(16.dp).clip(CircleShape).background(train))
                            s.hang -> Box(Modifier.size(12.dp).clip(RoundedCornerShape(4.dp)).background(Rb.c.surface).border(2.dp, Rb.c.warn, RoundedCornerShape(4.dp)))
                            else -> Box(Modifier.size(12.dp).clip(CircleShape).background(if (done) train else Rb.c.surface)
                                .border(2.dp, if (end) Rb.c.onSurface else Rb.c.graphic, CircleShape))
                        }
                    }
                    Spacer(Modifier.width(Dim.s12))
                    Column(Modifier.weight(1f)) {
                        Text(s.name + when (i) { 0 -> " · Einstieg"; r.stops.size - 1 -> " · Ziel"; else -> "" },
                            style = if (end || here) Ts.textStrong else Ts.text, color = if (done) Rb.c.muted else Rb.c.onSurface)
                        if (s.hang && !here) Text("wartet auf Gegenzug", style = Ts.small, color = Rb.c.warn)
                    }
                    if (here) Text("Zug hier", style = Ts.smallStrong, color = train)
                    else Text(s.time, style = if (end) Ts.textStrong else Ts.text, color = if (done) Rb.c.muted else Rb.c.onSurface)
                }
                }
            } }
            if (allStops && r.stops.size > 5) Text("Weniger Halte", style = Ts.small, color = Rb.c.primary,
                modifier = Modifier.clip(RoundedCornerShape(Dim.rButton)).clickable { allStops = false }
                    .heightIn(min = Dim.touch).padding(horizontal = Dim.s8, vertical = 14.dp))
        }

        if (vehicle != null && !r.cancelled) VehicleBlock(vehicle, r.train, rel.from, r.depExpected, myDelay = r.depDelay)
        // nach der Abfahrt: wie lagen Prognose und DB?
        if (pcheck != null) PCheckCard(pcheck)
        if (!r.cancelled && vis.history) {
            if (histSeries != null) HistChart(histSeries, today = r.depDelay.coerceAtLeast(0))
            else r.histLong(weekday)?.let { Text(it, style = Ts.small, color = Rb.c.muted) }
        }
    }
}
