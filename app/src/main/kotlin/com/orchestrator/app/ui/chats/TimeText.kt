package com.orchestrator.app.ui.chats

import java.text.ParseException
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

private const val ISO_SECONDS_LENGTH = 19

/**
 * A chat's last activity, short enough for the list: the time today, otherwise the date. Formats
 * by hand because `java.time` needs Android 8, and this app supports Android 7.
 */
fun shortTime(
  iso: String,
  now: Date = Date(),
  locale: Locale = Locale.getDefault(),
  zone: TimeZone = TimeZone.getDefault(),
): String {
  val parser = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("UTC") }
  val date =
    try {
      parser.parse(iso.take(ISO_SECONDS_LENGTH))
    } catch (_: ParseException) {
      null
    } ?: return ""
  val then = Calendar.getInstance(zone, locale).apply { time = date }
  val today = Calendar.getInstance(zone, locale).apply { time = now }
  val pattern =
    when {
      then.get(Calendar.YEAR) != today.get(Calendar.YEAR) -> "d MMM yyyy"
      then.get(Calendar.DAY_OF_YEAR) != today.get(Calendar.DAY_OF_YEAR) -> "d MMM"
      else -> "HH:mm"
    }
  return SimpleDateFormat(pattern, locale).apply { timeZone = zone }.format(date)
}
