package com.example.synapse.feature.ondevice

import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime

class EvidenceTimeTest {
    @Test fun datesUseMessageDateOnly() {
        val tue = LocalDate.of(2026, 12, 1)
        assertEquals(tue.plusDays(3), EvidenceTime.date("금요일", tue))
        assertEquals(tue.plusDays(8), EvidenceTime.date("다음 주 수요일", tue))
        assertEquals(tue.plusDays(9), EvidenceTime.date("10일", tue))
        assertEquals(tue, EvidenceTime.date("2026.12.1", null))
        assertNull(EvidenceTime.date("내일", null))
    }

    @Test fun distinguishesAConfirmedTimeFromAmbiguousTime() {
        assertEquals(LocalTime.of(19, 30), EvidenceTime.time("저녁 7시 반에"))
        assertEquals(LocalTime.NOON, EvidenceTime.time("정오"))
        assertEquals(LocalTime.MIDNIGHT, EvidenceTime.time("자정"))
        assertNull(EvidenceTime.time("7시"))
        assertNull(EvidenceTime.time("오전 15시"))
    }
}
