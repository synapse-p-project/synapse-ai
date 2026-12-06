package com.example.synapse

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.synapse.feature.ondevice.PhoneMessage
import com.example.synapse.feature.ondevice.PhoneScheduleModel
import java.time.LocalDate
import java.time.LocalTime
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PhoneModelSmokeTest {
    @Test
    fun extractsAnAppointmentAndRejectsChatter() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue("모델 동봉 설치본에서 실행합니다", awaitPhoneModelForTest(context))
        val sent = LocalDate.of(2026, 11, 17)
        val result = PhoneScheduleModel.analyze(context, listOf(
            PhoneMessage("a", "팀원", false, "내일 오후 2시에 4층 회의실에서 기획 회의하자", sent),
            PhoneMessage("b", "나", true, "좋아 내일 보자!", sent),
        )).single()
        assertTrue(result.title.contains("회의"))
        assertEquals(sent.plusDays(1), result.date)
        assertEquals(LocalTime.of(14, 0), result.time)
        assertEquals("4층 회의실", result.place)
        assertTrue(result.evidenceIds.contains("a"))
        val chatter = PhoneScheduleModel.analyze(context, listOf(
            PhoneMessage("c", "팀원", false, "오늘 하늘 진짜 파랗다", sent),
            PhoneMessage("d", "나", true, "사진 예쁘네 ㅋㅋ", sent),
        ))
        assertTrue(chatter.isEmpty())
    }

    @Test
    fun revisesTheTimeAndRejectsCancellationsAndThirdPartyMeetings() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(awaitPhoneModelForTest(context))
        val date = LocalDate.of(2026, 12, 1)
        fun messages(vararg rows: Pair<String, String>) = rows.mapIndexed { index, (sender, text) ->
            PhoneMessage("row-" + index, sender, sender == "나", text, date)
        }
        val revised = PhoneScheduleModel.analyze(context, messages(
            "민수" to "내일 오후 2시에 연구실에서 기획 회의하자",
            "나" to "좋아요!",
            "민수" to "아 2시 반으로 변경해도 될까?",
            "나" to "그럼 그렇게 하자",
        ))
        val cancelled = PhoneScheduleModel.analyze(context, messages(
            "나" to "내일 오후 6시에 역 앞에서 저녁 먹자",
            "민수" to "좋아!",
            "나" to "미안 내일 저녁 약속 취소하자. 다음에 정하면 연락할게",
            "민수" to "그래 다음에 보자",
        ))
        val thirdParty = PhoneScheduleModel.analyze(context, messages(
            "민수" to "지영아 내일 오전 10시에 중앙도서관에서 우리 둘이 보자",
            "지영" to "좋아, 둘이서만 보자",
            "나" to "나는 참석 안 할게. 두 분 잘 만나!",
        ))
        val privateInvite = PhoneScheduleModel.analyze(context, messages(
            "민수" to "지영아 내일 오전 10시에 중앙도서관에서 우리 둘이 보자",
            "지영" to "좋아, 둘이서만 보자",
        ))
        val summary = "revised=" + revised.map { listOf(it.date, it.time, it.place) } +
            ", cancelled=" + cancelled.size + ", thirdParty=" + thirdParty.size + ", privateInvite=" + privateInvite.size
        android.util.Log.i("SynapseSyntheticModel", summary)
        assertEquals(summary, 1, revised.size)
        assertEquals(summary, date.plusDays(1), revised.single().date)
        assertEquals(summary, LocalTime.of(14, 30), revised.single().time)
        assertEquals(summary, "연구실", revised.single().place)
        assertTrue(summary, cancelled.isEmpty())
        assertTrue(summary, thirdParty.isEmpty())
        assertTrue(summary, privateInvite.isEmpty())
    }
}
