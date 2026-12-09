package org.channeleditor

import java.time.LocalDate
import java.time.format.DateTimeFormatter

object DateParser {
    private val months = mapOf(
        "января" to 1, "февраля" to 2, "марта" to 3, "апреля" to 4,
        "мая" to 5, "июня" to 6, "июля" to 7, "августа" to 8,
        "сентября" to 9, "октября" to 10, "ноября" to 11, "декабря" to 12,
    )
    private val iso = Regex("(?<!\\d)(20\\d{2})-(\\d{1,2})-(\\d{1,2})(?!\\d)")
    private val dotted = Regex("(?<!\\d)(\\d{1,2})[. ](\\d{1,2})[. ](20\\d{2})(?!\\d)")
    private val russian = Regex("(?<!\\d)(\\d{1,2})\\s+([А-Яа-яЁё]+)\\s+(20\\d{2})(?!\\d)")

    fun find(value: String): String? {
        iso.find(value)?.let { return valid(it.groupValues[1], it.groupValues[2], it.groupValues[3]) }
        dotted.find(value)?.let { return valid(it.groupValues[3], it.groupValues[2], it.groupValues[1]) }
        russian.find(value)?.let {
            val month = months[it.groupValues[2].lowercase()] ?: return null
            return valid(it.groupValues[3], month.toString(), it.groupValues[1])
        }
        return null
    }

    fun heading(value: String): String? =
        value.trim().takeIf { it.length <= 100 }?.let { find(it) }

    fun fileDay(name: String, lastModified: Long): String {
        find(name)?.let { return it }
        if (lastModified > 0) {
            return java.time.Instant.ofEpochMilli(lastModified).atZone(java.time.ZoneId.systemDefault())
                .format(DateTimeFormatter.ISO_LOCAL_DATE)
        }
        return LocalDate.now().toString()
    }

    private fun valid(year: String, month: String, day: String): String? = runCatching {
        LocalDate.of(year.toInt(), month.toInt(), day.toInt()).toString()
    }.getOrNull()
}
