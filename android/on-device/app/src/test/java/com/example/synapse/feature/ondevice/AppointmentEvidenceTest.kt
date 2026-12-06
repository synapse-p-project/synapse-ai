package com.example.synapse.feature.ondevice

import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime

class AppointmentEvidenceTest {
    private fun messages(vararg entries: Pair<String, String>) = entries.mapIndexed { index, (name, text) ->
        PhoneMessage(index.toString(), name, name == "나", text, LocalDate.of(2026, 11, 30))
    }

    @Test fun adjacentAgreementSupportsTimeUpdateAcrossMonthBoundary() {
        val rows = messages("팀원" to "내일 오후 2시 연구실 회의하자", "나" to "좋아",
            "팀원" to "2시 반으로 바꿀까?", "나" to "그렇게 하자")
        val context = AppointmentEvidence.context(rows, rows.takeLast(2), "연구실 회의", "연구실")
        assertEquals(LocalDate.of(2026, 12, 1), AppointmentEvidence.uniqueDate(context))
        assertEquals(true to LocalTime.of(14, 30), AppointmentEvidence.agreedChange(context))
        assertFalse(AppointmentEvidence.agreedChange(context.dropLast(1)).first)
    }

    @Test fun noInferenceForConflictingPeriodsOrDifferentAmbiguousHours() {
        val ambiguous = messages("팀원" to "오전 2시 또는 오후 2시 보자", "나" to "2시 반으로 변경요", "팀원" to "좋아")
        assertEquals(true to null, AppointmentEvidence.agreedChange(ambiguous))
        val otherHour = messages("팀원" to "오후 5시에 보자", "나" to "9시 반으로 변경요", "팀원" to "좋아")
        assertEquals(true to null, AppointmentEvidence.agreedChange(otherHour))
    }

    @Test fun laterUnrelatedDateNotPulledIntoEarlierCandidate() {
        val rows = messages("나" to "내일 오후 2시에 팝업 스토어 가자", "동료" to "좋아", "청년" to "모레는 독서모임이야")
        val context = AppointmentEvidence.context(rows, rows.take(2), "팝업 스토어", "")
        assertEquals(rows.take(2), context)
    }

    @Test fun twoOtherSpeakersAreNotEnoughWithoutAnExplicitPrivateInvitation() {
        val private = messages("동료" to "지영아 내일 우리 둘이서 점심 먹자", "지영" to "좋아")
        assertTrue(AppointmentEvidence.excludesReader(private))
        assertFalse(AppointmentEvidence.excludesReader(messages("동료" to "내일 점심 먹자", "지영" to "좋아")))
        assertFalse(AppointmentEvidence.excludesReader(private.take(1)))
        assertTrue(AppointmentEvidence.excludesReader(messages("나" to "나는 참석 안 할게요")))
    }
}
