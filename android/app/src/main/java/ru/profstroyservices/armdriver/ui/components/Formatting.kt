package ru.profstroyservices.armdriver.ui.components

import ru.profstroyservices.armdriver.data.network.PointDto
import ru.profstroyservices.armdriver.data.network.TripDto
import ru.profstroyservices.armdriver.data.repository.DRIVER_TIME_ZONE
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

private val timeFormatter = DateTimeFormatter.ofPattern("HH:mm")
private val dateFormatter = DateTimeFormatter.ofPattern("d MMMM", Locale("ru"))
private val departureDateFormatter = DateTimeFormatter.ofPattern("dd.MM.uuuu", Locale.ROOT)
private val shortDateTimeFormatter = DateTimeFormatter.ofPattern("dd.MM HH:mm", Locale.ROOT)

// 1С присылает легально пустые элементы (`<Наименование/>`, `<Адрес/>`) —
// в боевой разнарядке так пришла разгрузка целиком. Пустая строка это не
// null, поэтому обычный `?:` тут не спасает и на экране появляется дыра.
fun firstNotBlank(vararg values: String?): String? =
    values.firstOrNull { !it.isNullOrBlank() }

fun pointLabel(point: PointDto): String =
    firstNotBlank(point.address, point.name) ?: "Адрес не указан"

fun pointShortLabel(point: PointDto): String =
    firstNotBlank(point.name, point.address) ?: "Адрес не указан"

// Время плана — ISO-8601 со смещением. Кривое значение не «чиним» молча
// (AGENTS.md → работа с XML), просто не показываем.
fun formatTime(iso: String?): String? {
    if (iso.isNullOrBlank()) return null
    return runCatching { OffsetDateTime.parse(iso).format(timeFormatter) }.getOrNull()
}

fun formatPlanWindow(start: String?, end: String?, departureDay: String): String? {
    fun parse(iso: String?): ZonedDateTime? = iso?.takeIf { it.isNotBlank() }?.let {
        runCatching { OffsetDateTime.parse(it).atZoneSameInstant(DRIVER_TIME_ZONE) }.getOrNull()
    }
    val day = runCatching { LocalDate.parse(departureDay) }.getOrNull()
    fun label(value: ZonedDateTime?): String? = value?.let {
        it.format(if (it.toLocalDate() == day) timeFormatter else shortDateTimeFormatter)
    }
    val from = label(parse(start))
    val until = label(parse(end))
    return when {
        from != null && until != null -> "$from–$until"
        from != null -> "с $from"
        until != null -> "до $until"
        else -> null
    }
}

// В истории водитель видел сырое `2026-09-21T07:34:12+03:00`. Ему нужно
// «когда», а не машинная метка времени.
fun formatEventDateTime(iso: String?): String {
    if (iso.isNullOrBlank()) return ""
    val parsed = runCatching { OffsetDateTime.parse(iso) }.getOrNull() ?: return iso
    val date = parsed.toLocalDate()
    val today = LocalDate.now()
    val time = parsed.format(timeFormatter)
    return when (date) {
        today -> "Сегодня, $time"
        today.minusDays(1) -> "Вчера, $time"
        else -> "${date.format(dateFormatter)}, $time"
    }
}

fun formatDepartureDate(departureDay: String): String =
    runCatching { LocalDate.parse(departureDay).format(departureDateFormatter) }.getOrDefault(departureDay)

fun assignmentDateLabel(departureDay: String, today: LocalDate = LocalDate.now()): String {
    val date = runCatching { LocalDate.parse(departureDay) }.getOrNull() ?: return departureDay
    val formatted = date.format(departureDateFormatter)
    return when (date) {
        today -> "Сегодня · $formatted"
        today.minusDays(1) -> "Вчера · $formatted"
        today.plusDays(1) -> "Завтра · $formatted"
        else -> formatted
    }
}

// Краткое «откуда → куда» по каждому рейсу — для карточки завершённой
// разнарядки в списке (история): видно, что это была за поездка, без
// открытия самой разнарядки.
fun tripsSummary(trips: List<TripDto>): String? {
    if (trips.isEmpty()) return null
    return trips.sortedBy { it.order }
        .joinToString(", ") { "${pointShortLabel(it.loadPoint)} → ${pointShortLabel(it.unloadPoint)}" }
}

// Нулевые значения груза 1С шлёт как "0"/"0.000" — водителю это мусор.
fun cargoValue(value: String?, unit: String? = null): String? {
    if (value.isNullOrBlank()) return null
    val number = value.replace(',', '.').toDoubleOrNull()
    if (number != null && number == 0.0) return null
    return if (unit.isNullOrBlank()) value else "$value $unit"
}
