package org.channeleditor

import android.content.Context
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

fun Context.dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

fun dayFull(value: String): String = runCatching {
    val date = LocalDate.parse(value)
    val today = LocalDate.now()
    val formatted = date.format(DateTimeFormatter.ofPattern("d MMMM yyyy, EEEE", Locale("ru")))
        .replaceFirstChar { it.uppercase() }
    when (date) {
        today -> "Сегодня, $formatted"
        today.minusDays(1) -> "Вчера, $formatted"
        else -> formatted
    }
}.getOrDefault(value)

fun dayShort(value: String): String = runCatching {
    LocalDate.parse(value).format(DateTimeFormatter.ofPattern("d MMM yyyy", Locale("ru")))
}.getOrDefault(value)

fun entryTime(value: String): String = runCatching {
    Instant.parse(value).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("HH:mm"))
}.getOrDefault("")
