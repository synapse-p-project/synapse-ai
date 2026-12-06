package com.example.synapse.feature.capture

import org.junit.Assert.*
import org.junit.Test

class CaptureWindowTest {
    private fun batch(vararg texts: String, date: String = "2026-12-04") =
        ChatScreen("합성방", texts.map { ChatMessage("테스트", it, "오후 3:00", sentDate = date, timeStatus = TimeStatus.EXACT) })

    @Test fun overlapRetainsBothVisibleOccurrencesAndSkipsRevisits() {
        val capture = CaptureWindow()
        val first = capture.accept(batch("일정 잡자", "좋아", "좋아"), 1)!!
        assertEquals(3, first.size)
        assertNotEquals(first[1].id, first[2].id)
        assertNull(capture.accept(batch("일정 잡자", "좋아", "좋아"), 2))
        assertEquals(first, CaptureWindow().accept(batch("일정 잡자", "좋아", "좋아"), 3))
    }

    @Test fun overlappingNextFrameRetainsContextAndEnrichesTime() {
        val capture = CaptureWindow()
        val before = ChatScreen("합성방", listOf(ChatMessage("테스트", "내일 몇 시?"), ChatMessage("나", "오후 세 시")))
        val original = capture.accept(before, 1)!!
        val observed = before.copy(messages = before.messages.map {
            it.copy(sentAt = "오후 2:10", sentDate = "2026-12-04", timeStatus = TimeStatus.EXACT)
        } + ChatMessage("테스트", "좋아요", "오후 2:11", sentDate = "2026-12-04", timeStatus = TimeStatus.EXACT))
        val rows = capture.accept(observed, 200)!!
        assertEquals(listOf("내일 몇 시?", "오후 세 시", "좋아요"), rows.map { it.text })
        assertTrue(rows.all { it.time.isNotBlank() })
        assertEquals(original.map { it.id }, rows.take(2).map { it.id })
    }

    @Test fun tabletChatPaneExcludesNeighboringRoomAndControls() {
        val list = ChatNode("chat_log_recycler_list", "", 550, 130, 1280, 690, "0/2/3")
        val title = ChatNode("toolbar_default_title_text", "합성방", 610, 32, 780, 75, "0/2/0")
        val left = ChatNode("toolbar_main_title_text", "채팅", 10, 32, 100, 75, "0/1/0")
        val elsewhere = ChatNode("message", "목록 미리보기", 40, 134, 520, 188, "0/1/1")
        val sender = ChatNode("nickname", "테스트", 610, 200, 750, 230, "0/2/3/0/0")
        val bubble = ChatNode("message", "합성 일정", 610, 238, 810, 300, "0/2/3/0/1")
        val parsed = parseKakaoRoom(listOf(list, title, left, elsewhere, sender, bubble))!!
        assertEquals("합성방", parsed.room)
        assertEquals(listOf("합성 일정"), parsed.messages.map { it.body })
        assertEquals("테스트", parsed.messages.single().sender)
        assertNull(parseKakaoRoom(listOf(left, elsewhere)))
    }
}
