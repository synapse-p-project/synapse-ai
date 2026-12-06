package com.example.synapse

import com.example.synapse.feature.ondevice.PhoneMessage
import com.example.synapse.feature.ondevice.PhoneScheduleModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.time.LocalDate

class PhoneModelCountsTest {
    private val rows = listOf(PhoneMessage("1", "나", true, "내일 회의하자", LocalDate.of(2026, 12, 1)))

    @Test fun countsEntriesAndEvidenceRejectionsBeforeOverlapRemoval() {
        val accepted = """{"title":"회의","refs":[1]}"""
        val invalidReference = """{"title":"회의","refs":[8]}"""
        val emptyTitle = """{"title":"","refs":[1]}"""
        var counts: Pair<Int, Int>? = null
        val result = PhoneScheduleModel.decode(
            """{"events":[$accepted,$invalidReference,$accepted,$emptyTitle]}""", rows,
        ) { raw, rejected -> counts = raw to rejected }
        assertEquals(4 to 2, counts)
        assertEquals(2, result.size)
        assertEquals(1, result.distinct().size)
    }

    @Test fun distinguishesEmptyOutputFromBrokenModelResponse() {
        var counts: Pair<Int, Int>? = null
        PhoneScheduleModel.decode("""{"events":[]}""", rows) { raw, rejected -> counts = raw to rejected }
        assertEquals(0 to 0, counts)
        counts = null
        assertThrows(IllegalStateException::class.java) {
            PhoneScheduleModel.decode("""{"events":[""", rows) { raw, rejected -> counts = raw to rejected }
        }
        assertNull(counts)
        assertThrows(org.json.JSONException::class.java) {
            PhoneScheduleModel.decode("""{"events":[{"title":"회의"}]}""", rows) { raw, rejected -> counts = raw to rejected }
        }
        assertNull(counts)
    }
}
