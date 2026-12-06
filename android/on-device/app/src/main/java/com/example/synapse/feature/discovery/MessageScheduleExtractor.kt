package com.example.synapse.feature.discovery

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.temporal.TemporalAdjusters

internal data class ExtractedSchedule(
    val title: String,
    val date: LocalDate?,
    val time: LocalTime?,
    val place: String,
)

private val DateExpression = Regex(
    """(?<![\d/])(?:(?:(?<year>\d{4})\s*년\s*)?(?<month>\d{1,2})\s*월\s*(?<day>\d{1,2})\s*일|(?<slashMonth>\d{1,2})\s*/\s*(?<slashDay>\d{1,2})(?![\d/])|(?<relative>오늘|내일|모레)|다음\s*주\s*(?<weekday>[월화수목금토일])요일)""",
)
private val TimeExpression = Regex(
    """(?<!\d)(?<period>오전|오후)?\s*(?<hour>\d{1,2})\s*(?::\s*(?<clockMinute>\d{2})(?!\d)|시(?!간)(?:\s*(?<minute>\d{1,2})\s*분|\s*(?<half>반))?)(?:에)?""",
)
private val Location = Regex("""^([^\n,.!?]{1,60}?)\s*에서(?:\s+|$)""")
private val EventWord = Regex("""회의|수업|미팅|발표|약속|면접|상담|진료|모임|시험|교육|예약|행사|워크숍|세미나|공연|출발|제출|마감|공부|과제|점심|저녁|운동|미용|방문|데이트|프로젝트|축제|결혼식|업무""")
private val Closing = Regex("""(?:하자|합시다|해요|합니다|할까요|하기로)\s*$""")

internal fun hasScheduleTimeCue(message: String): Boolean =
    DateExpression.containsMatchIn(message) || TimeExpression.containsMatchIn(message)

internal fun extractSchedule(message: String, today: LocalDate): ExtractedSchedule {
    val dates = DateExpression.findAll(message).toList()
    val times = TimeExpression.findAll(message).toList()
    val remainder = TimeExpression.replace(DateExpression.replace(message, " "), " ")
        .trim { it.isWhitespace() || it in ",." }
    val location = Location.find(remainder)
    val title = remainder.removePrefix(location?.value.orEmpty()).trim()
        .trimEnd('.', '!', '?', '。').replace(Closing, "").trim()
    return ExtractedSchedule(
        title = title.takeIf { EventWord.containsMatchIn(it) }.orEmpty(),
        date = dates.singleOrNull()?.let { resolveDate(it, today) },
        time = times.singleOrNull()?.let(::resolveTime),
        place = location?.groupValues?.get(1)?.trim().orEmpty(),
    )
}

private fun resolveDate(match: MatchResult, today: LocalDate): LocalDate? {
    fun part(name: String) = match.groups[name]?.value
    when (part("relative")) {
        "오늘" -> return today
        "내일" -> return today.plusDays(1)
        "모레" -> return today.plusDays(2)
    }
    part("weekday")?.let { day ->
        val nextMonday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).plusWeeks(1)
        return nextMonday.plusDays("월화수목금토일".indexOf(day).toLong())
    }
    val month = (part("month") ?: part("slashMonth"))?.toIntOrNull() ?: return null
    val day = (part("day") ?: part("slashDay"))?.toIntOrNull() ?: return null
    part("year")?.toIntOrNull()?.let { year ->
        if (year == 0) return null
        return runCatching { LocalDate.of(year, month, day) }.getOrNull()
    }
    // A valid February 29 can be eight years away when a century skips its leap year.
    return (today.year..today.year + 8).asSequence()
        .mapNotNull { year -> runCatching { LocalDate.of(year, month, day) }.getOrNull() }
        .firstOrNull { !it.isBefore(today) }
}

private fun resolveTime(match: MatchResult): LocalTime? {
    val hourText = match.groups["hour"]?.value ?: return null
    val hour = hourText.toIntOrNull() ?: return null
    val minute = (match.groups["clockMinute"] ?: match.groups["minute"])?.value?.toInt()
        ?: if (match.groups["half"] != null) 30 else 0
    val period = match.groups["period"]?.value
    val hourOfDay = if (period == null) {
        // Bare 12-hour readings such as "3시" or "3:30" need confirmation.
        if (hour in 1..12 && (match.groups["clockMinute"] == null || hourText.length < 2)) return null
        hour
    } else {
        if (hour !in 1..12) return null
        hour % 12 + if (period == "오후") 12 else 0
    }
    return runCatching { LocalTime.of(hourOfDay, minute) }.getOrNull()
}
