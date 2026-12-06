package com.example.synapse.feature.discovery

import java.time.LocalDate
import java.time.LocalTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MessageScheduleExtractorTest {
    private val today = LocalDate.of(2026, 11, 21)

    @Test
    fun extractsAllSixRequestedExamples() {
        assertExtracted("11월 25일 오후 3시에 학교 도서관에서 팀 프로젝트 회의하자.", "2026-11-25", "15:00", "팀 프로젝트 회의", "학교 도서관")
        assertExtracted("내일 오전 10시 전공 수업", "2026-11-22", "10:00", "전공 수업")
        assertExtracted("모레 오후 2시에 도서관에서 팀 회의", "2026-11-23", "14:00", "팀 회의", "도서관")
        assertExtracted("2026년 12월 3일 오후 4시 프로젝트 발표", "2026-12-03", "16:00", "프로젝트 발표")
        assertExtracted("11/28 14:30 학교에서 회의", "2026-11-28", "14:30", "회의", "학교")
        assertExtracted("다음 주 월요일 오후 1시 팀 미팅", "2026-11-23", "13:00", "팀 미팅")
    }

    @Test
    fun rollsRelativeDatesAndYearlessDatesAcrossBoundaries() {
        val december = LocalDate.of(2026, 12, 31)
        assertEquals(LocalDate.of(2027, 1, 1), extractSchedule("내일 오후 1시 회의", december).date)
        assertEquals(LocalDate.of(2027, 1, 5), extractSchedule("1/5 14:00 회의", december).date)
        assertEquals(LocalDate.of(2027, 2, 1), extractSchedule("모레 오전 9시 회의", LocalDate.of(2027, 1, 30)).date)
        assertEquals(LocalDate.of(2027, 1, 4), extractSchedule("다음 주 월요일 14:00 회의", december).date)
        assertEquals(LocalDate.of(2104, 2, 29), extractSchedule("2/29 14:00 회의", LocalDate.of(2096, 3, 1)).date)
    }

    @Test
    fun resolvesClockAndMeridiemWithoutGuessingAmbiguousHours() {
        assertEquals(LocalTime.MIDNIGHT, extractSchedule("내일 오전 12시 회의", today).time)
        assertEquals(LocalTime.NOON, extractSchedule("내일 오후 12시 회의", today).time)
        assertEquals(LocalTime.of(15, 30), extractSchedule("내일 오후 3시 반 회의", today).time)
        assertEquals(LocalTime.of(15, 25), extractSchedule("내일 오후 3시 25분 회의", today).time)
        assertNull(extractSchedule("내일 3시 회의", today).time)
        assertNull(extractSchedule("내일 3:30 회의", today).time)
        assertNull(extractSchedule("내일 14시간 워크숍", today).time)
        assertEquals(LocalTime.of(3, 30), extractSchedule("내일 03:30 회의", today).time)
        assertNull(extractSchedule("내일 오후 13시 회의", today).time)
        assertNull(extractSchedule("내일 14:99 회의", today).time)
    }

    @Test
    fun keepsInvalidMissingOrConflictingInformationUnresolved() {
        assertNull(extractSchedule("2026년 2월 29일 오후 4시 회의", today).date)
        assertNull(extractSchedule("4월 31일 오후 4시 회의", today).date)
        assertNull(extractSchedule("내일 또는 모레 오후 4시 회의", today).date)
        assertNull(extractSchedule("오후 4시 회의", today).date)
        assertNull(extractSchedule("내일 학교에서 회의", today).time)
        val incomplete = extractSchedule("내일 오후 3시", today)
        assertEquals("", incomplete.title)
        assertEquals("", incomplete.place)
    }

    private fun assertExtracted(message: String, date: String, time: String, title: String, place: String = "") {
        assertEquals(
            ExtractedSchedule(title, LocalDate.parse(date), LocalTime.parse(time), place),
            extractSchedule(message, today),
        )
    }
}
