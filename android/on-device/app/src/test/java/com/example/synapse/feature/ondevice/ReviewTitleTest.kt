package com.example.synapse.feature.ondevice

import org.junit.Assert.assertEquals
import org.junit.Test

class ReviewTitleTest {
    @Test fun preserveSpecificTitleAndRemoveCopiedChatFromTitle() {
        assertEquals("중간 발표 리허설", reviewTitle("중간 발표 리허설", listOf("중간 발표 리허설하자"), ""))
        assertEquals("멘토링", reviewTitle("9시까지 가야 되는 거야?", listOf("멘토링은 내일이야", "9시까지 가야 되는 거야?"), ""))
        assertEquals("시청역 약속", reviewTitle("그때 가면 될까?", listOf("시청역에서 만나자"), "시청역"))
        assertEquals("약속", reviewTitle("그때 거기서 볼까?", listOf("내일 오후 세 시에 보자"), ""))
    }
}
