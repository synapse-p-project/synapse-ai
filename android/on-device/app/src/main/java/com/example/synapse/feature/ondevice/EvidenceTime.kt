package com.example.synapse.feature.ondevice

import java.time.LocalDate
import java.time.LocalTime

/** Korean time expressions from the PC v1.4 resolver, anchored to the evidence message. */
internal object EvidenceTime {
    private val fullDate = Regex("""(\d{4})\s*(?:년\s*|[-./])\s*(\d{1,2})\s*(?:월\s*|[-./])\s*(\d{1,2})\s*일?""")
    private val monthDay = Regex("""(\d{1,2})\s*(?:월\s*|[./-])\s*(\d{1,2})\s*일?""")
    private val dayOnly = Regex("""(\d{1,2})\s*일(?:이요|이에요|입니다|이야|요)?""")
    private val weekday = Regex("""(?:(이번|다음)\s*주\s*)?([월화수목금토일])(?:요일)?""")
    private val clock = Regex("""(?:(오전|오후|아침|저녁|밤)\s*)?(\d{1,2})(?::(\d{2})|\s*시(?:\s*(반|\d{1,2})\s*분?)?)""")

    fun date(quote: String, base: LocalDate?): LocalDate? {
        val phrase = quote.trim().removeSuffix("에").trimEnd()
        fullDate.matchEntire(phrase)?.destructured?.let { (year, month, day) ->
            return runCatching { LocalDate.of(year.toInt(), month.toInt(), day.toInt()) }.getOrNull()
        }
        base ?: return null
        when (phrase) {
            "오늘" -> return base
            "내일" -> return base.plusDays(1)
            "모레" -> return base.plusDays(2)
        }
        weekday.matchEntire(phrase)?.destructured?.let { (week, day) ->
            val delta = "월화수목금토일".indexOf(day) + 1 - base.dayOfWeek.value
            val offset = when (week) { "다음" -> delta + 7; "이번" -> delta; else -> Math.floorMod(delta, 7) }
            return base.plusDays(offset.toLong())
        }
        val result = monthDay.matchEntire(phrase)?.destructured?.let { (month, day) ->
            runCatching { LocalDate.of(base.year, month.toInt(), day.toInt()) }.getOrNull()
        } ?: dayOnly.matchEntire(phrase)?.let {
            runCatching { base.withDayOfMonth(it.groupValues[1].toInt()) }.getOrNull()
        }
        return result?.takeUnless { it.isBefore(base) }
    }

    fun time(quote: String): LocalTime? {
        val phrase = quote.trim().removeSuffix("에").trimEnd()
        if (phrase == "정오") return LocalTime.NOON
        if (phrase == "자정") return LocalTime.MIDNIGHT
        val (period, numericHour, clockMinute, koreanMinute) = clock.matchEntire(phrase)?.destructured ?: return null
        var hour = numericHour.toInt()
        if (period.isEmpty() && clockMinute.isEmpty() && hour in 1..12) return null
        if (period.isNotEmpty()) {
            if (hour !in 1..12) return null
            hour = hour % 12 + if (period in setOf("오후", "저녁", "밤")) 12 else 0
        }
        val minute = when {
            clockMinute.isNotEmpty() -> clockMinute.toInt()
            koreanMinute == "반" -> 30
            else -> koreanMinute.toIntOrNull() ?: 0
        }
        return runCatching { LocalTime.of(hour, minute) }.getOrNull()
    }
}
