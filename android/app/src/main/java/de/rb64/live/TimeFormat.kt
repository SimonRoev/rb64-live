package de.rb64.live

import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Date
import java.util.Locale

/**
 * Uhrzeit/Datum als Text, von mehreren Threads zugleich benutzbar. Ein gemeinsames SimpleDateFormat ist das nicht:
 * Anheft-Karte, Widget und Oberflaeche rechnen gleichzeitig, dann stand schon mal die Zeit eines anderen Halts da
 * (08.12.: "Dein Zug 08:47" statt 08:22).
 */
class TimeFormat(pattern: String) {
    private val f = DateTimeFormatter.ofPattern(pattern, Locale.GERMANY)
    fun format(d: Date): String = f.format(d.toInstant().atZone(ZoneId.systemDefault()))
}
