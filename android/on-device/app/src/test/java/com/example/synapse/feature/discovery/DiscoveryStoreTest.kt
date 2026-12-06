package com.example.synapse.feature.discovery

import android.content.SharedPreferences
import com.example.synapse.feature.schedule.ScheduleEntry
import com.example.synapse.feature.schedule.SampleSchedules
import com.example.synapse.feature.schedule.todaySchedules
import com.example.synapse.feature.schedule.upcomingSchedules
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy
import java.time.LocalDateTime
import java.time.LocalTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiscoveryStoreTest {
    @Test
    fun registeredSmsKakaoAndManualEventsKeepTheirOwnCalendarSource() {
        val preferences = testPreferences(mutableMapOf())
        val store = DiscoveryStore(preferences)
        val expected = mapOf("sms-fixture" to "SMS", "kakao-device-fixture" to "AI 발견",
            "manual-fixture" to "직접 등록", "test-fixture" to "테스트 메시지")
        expected.keys.forEach { store.register(it, SampleDiscovery) }
        val reloaded = DiscoveryStore(preferences).schedules().filter { it.id in expected }
        assertEquals(expected, reloaded.associate { it.id to it.displaySource })
    }

    @Test
    fun approvedEndTimeSurvivesReloadAndRepeatedRegistration() {
        val preferences = testPreferences(mutableMapOf())
        val approved = SampleDiscovery.copy(endTime = SampleDiscovery.time.plusHours(1))
        DiscoveryStore(preferences).register("pc-analysis", approved)

        val reloaded = DiscoveryStore(preferences)
        assertEquals(approved, reloaded.schedules().single { it.id == "pc-analysis" }.event)
        assertEquals(approved, reloaded.register("pc-analysis", SampleDiscovery))
        assertEquals(1, reloaded.schedules().count { it.id == "pc-analysis" })
        assertEquals("오후 4:00 ~ 오후 5:00", approved.scheduleTimeLabel())
        assertEquals("오후 4:00", SampleDiscovery.scheduleTimeLabel())
    }

    @Test
    fun upcomingIncludesOnlyFutureStartsFromBothSourcesInDateAndTimeOrder() {
        val preferences = testPreferences(mutableMapOf())
        val store = DiscoveryStore(preferences)
        val today = SampleDiscovery.date.plusDays(12)
        val now = today.atTime(12, 0)
        val event = SampleDiscovery.copy(date = today)
        val laterTomorrow = store.addManualSchedule(event.copy(date = today.plusDays(1), time = LocalTime.of(18, 0)))
        val pastToday = store.addManualSchedule(event.copy(time = LocalTime.of(9, 0)))
        val atCutoff = store.addManualSchedule(event.copy(time = now.toLocalTime()))
        val futureToday = store.addManualSchedule(event.copy(time = LocalTime.of(14, 0)))
        val yesterday = store.addManualSchedule(event.copy(date = today.minusDays(1)))
        val linked = event.copy(date = today.plusDays(1), time = LocalTime.of(8, 0))
        store.register("linked-discovery", linked)

        val reloaded = DiscoveryStore(preferences).schedules()
        assertEquals(
            listOf(futureToday.id, "linked-discovery", laterTomorrow.id),
            upcomingSchedules(reloaded, now).map { it.id },
        )
        assertTrue(reloaded.contains(yesterday))
        assertEquals(listOf(pastToday.id, atCutoff.id, futureToday.id), todaySchedules(reloaded, today).map { it.id })
        assertEquals(
            listOf("linked-discovery", laterTomorrow.id),
            upcomingSchedules(reloaded, now.plusHours(2)).map { it.id },
        )
    }

    @Test
    fun sampleTeamScheduleIsIncludedAndOnlyUneditedSamplesUseTheSampleLabel() {
        val store = DiscoveryStore(testPreferences(mutableMapOf()))
        val team = SampleSchedules.single { it.id == "team" }
        assertEquals("예시", team.displaySource)
        assertTrue(store.schedules().contains(team))
        assertTrue(todaySchedules(store.schedules(), team.event.date).contains(team))
        assertTrue(store.updateSchedule(team.id, team.event.copy(title = "사용자가 수정한 일정")))
        assertEquals(null, store.schedules().single { it.id == team.id }.displaySource)
    }

    @Test
    fun manualScheduleUsesTheSharedTimelineWithoutCreatingADiscovery() {
        val preferences = testPreferences(mutableMapOf())
        val store = DiscoveryStore(preferences)
        val linked = SampleDiscovery.copy(title = "AI 발견 일정")
        store.register(MeetingDiscoveryId, linked)
        store.reject(MeetingDiscoveryId)
        val event = SampleDiscovery.copy(title = "직접 등록", place = "별관", memo = "준비물")
        val manual = store.addManualSchedule(event)
        val other = store.addManualSchedule(event.copy(title = "다른 직접 등록"))

        val restarted = DiscoveryStore(preferences)
        assertEquals(manual, restarted.schedules().single { it.id == manual.id })
        assertEquals(null, manual.source)
        assertTrue(todaySchedules(restarted.schedules(), event.date).contains(manual))
        assertTrue(restarted.testMessages().isEmpty())
        assertTrue(restarted.smsMessages().isEmpty())
        assertEquals(mapOf(MeetingDiscoveryId to linked), restarted.registeredEvents())

        val edited = event.copy(date = event.date.plusDays(1), memo = "수정 메모")
        assertTrue(restarted.updateSchedule(manual.id, edited))
        val reloaded = DiscoveryStore(preferences)
        assertEquals(edited, reloaded.schedules().single { it.id == manual.id }.event)
        assertTrue(reloaded.deleteSchedule(manual.id))
        val afterDeletion = DiscoveryStore(preferences)
        assertFalse(afterDeletion.schedules().any { it.id == manual.id })
        assertTrue(afterDeletion.schedules().contains(other))
        assertEquals(mapOf(MeetingDiscoveryId to linked), afterDeletion.registeredEvents())
        assertEquals(emptySet<String>(), afterDeletion.rejectedIds())
    }

    @Test
    fun discoveryEditsSurviveReloadWithoutChangingOriginalOrScheduleLink() {
        val preferences = testPreferences(mutableMapOf())
        val store = DiscoveryStore(preferences)
        val original = "내일 오전 10시 도서관에서 팀 회의"
        val discoveredAt = LocalDateTime.of(2026, 11, 11, 9, 30)
        assertTrue(store.addTestMessage(original, "팀 회의 확인용", SampleDiscovery, discoveredAt))
        val item = store.testMessages().single()
        val edited = SampleDiscovery.copy(
            title = "수정한 회의",
            date = SampleDiscovery.date.plusDays(1),
            time = SampleDiscovery.time.plusHours(1),
            place = "별관",
            memo = "준비물",
        )
        assertFalse(store.updateDiscovery("missing", edited))
        assertFalse(store.updateDiscovery(item.id, edited.copy(title = " ")))
        assertTrue(store.updateDiscovery(item.id, edited))

        val restarted = DiscoveryStore(preferences)
        assertEquals(item, restarted.testMessages().single())
        val entry = discoveryListEntries(
            restarted.testMessages(), restarted.rejectedIds(), restarted.registeredEvents().keys, restarted.discoveryEdits(),
        ).single()
        assertEquals(DiscoveryStatus.New, entry.status)
        assertEquals(item.copy(editedEvent = edited), entry.item)
        assertEquals(ExtractedSchedule(edited.title, edited.date, edited.time, edited.place), entry.item.details)
        assertFalse(restarted.schedules().any { it.id == item.id })
        assertFalse(restarted.addTestMessage(original, original, edited, discoveredAt.plusDays(1)))

        assertEquals(edited, restarted.register(item.id, edited))
        assertFalse(restarted.updateDiscovery(item.id, edited.copy(title = "발견 수정 차단")))
        assertEquals(edited, restarted.register(item.id, edited.copy(title = "중복 등록 차단")))
        val scheduleEdit = edited.copy(title = "일정만 수정")
        assertTrue(restarted.updateSchedule(item.id, scheduleEdit))

        val reloaded = DiscoveryStore(preferences)
        assertEquals(edited, reloaded.discoveryEdits()[item.id])
        assertEquals(scheduleEdit, reloaded.registeredEvents()[item.id])
        assertEquals(emptySet<String>(), reloaded.rejectedIds())
    }

    @Test
    fun smsAndFixtureEditsPreserveOriginalSourceData() {
        val preferences = testPreferences(mutableMapOf())
        val smsPreferences = testPreferences(mutableMapOf())
        val store = DiscoveryStore(preferences, smsPreferences)
        val receivedAt = LocalDateTime.of(2026, 11, 21, 9, 0)
        assertTrue(store.addSmsNotification("보낸 사람", "내일 도서관에서 팀 회의", receivedAt))
        val sms = store.smsMessages().single()
        val fixture = discoveryItems(true).single()
        val editedSms = SampleDiscovery.copy(title = "확인한 SMS 회의")
        val editedFixture = SampleDiscovery.copy(title = "수정한 예시 일정")
        assertTrue(store.updateDiscovery(sms.id, editedSms))
        assertTrue(store.updateDiscovery("debug_meeting", editedFixture))

        val restarted = DiscoveryStore(preferences, smsPreferences)
        assertEquals(sms, restarted.smsMessages().single())
        val entries = discoveryListEntries(
            listOf(sms, fixture), emptySet(), emptySet(), restarted.discoveryEdits(),
        ).associateBy { it.item.id }
        assertEquals(sms.copy(editedEvent = editedSms), entries.getValue(sms.id).item)
        assertEquals(fixture.copy(editedEvent = editedFixture), entries.getValue(MeetingDiscoveryId).item)
    }

    @Test
    fun todayTimelineUsesRequestedDateAndSortsByTime() {
        val date = SampleDiscovery.date.plusDays(1)
        val later = ScheduleEntry("later", SampleDiscovery.copy(date = date))
        val earlier = ScheduleEntry("earlier", later.event.copy(time = later.event.time.minusHours(1)))
        val previousDay = ScheduleEntry("previous", SampleDiscovery)

        val entries = listOf(later, previousDay, earlier)
        assertEquals(listOf(earlier, later), todaySchedules(entries, date))
        assertEquals(emptyList<ScheduleEntry>(), todaySchedules(entries, date.plusDays(1)))
    }

    @Test
    fun smsCandidatesKeepMissingFieldsAndDeduplicateAcrossRegistrationAndRejection() {
        val existing = testPreferences(mutableMapOf("suppressed_candidate_ids" to setOf("existing-discovery")))
        val smsOnly = testPreferences(mutableMapOf())
        val store = DiscoveryStore(existing, smsOnly)
        val receivedAt = LocalDateTime.of(2026, 11, 21, 9, 0)
        assertFalse(store.addSmsNotification("보낸 사람", "", receivedAt))
        assertFalse(store.addSmsNotification("보낸 사람", "내일 오전 10시에 안녕하세요", receivedAt))
        assertFalse(store.addSmsNotification("보낸 사람", "인증번호 123456", receivedAt))
        val body = "내일 도서관에서 팀 회의"
        assertTrue(store.addSmsNotification("보낸 사람", body, receivedAt))
        val item = DiscoveryStore(existing, smsOnly).smsMessages().single()
        assertEquals(DiscoverySource.Sms, item.source)
        assertEquals(body, item.message)
        assertEquals("도서관", item.details.place)
        assertEquals(receivedAt.toLocalDate().plusDays(1), item.details.date)
        assertEquals(null, item.details.time)
        assertEquals(DiscoveryStatus.New, discoveryListEntries(listOf(item), store.rejectedIds(), emptySet()).single().status)

        val confirmed = SampleDiscovery.copy(title = item.details.title, date = checkNotNull(item.details.date))
        store.register(item.id, confirmed)
        store.reject(item.id)
        assertFalse(store.addSmsNotification(" 보낸 사람 ", "내일   도서관에서 팀 회의", receivedAt.plusDays(1)))
        val restarted = DiscoveryStore(existing, smsOnly)
        assertEquals(listOf(item), restarted.smsMessages())
        assertEquals(confirmed, restarted.registeredEvents()[item.id])
        assertEquals(setOf("existing-discovery"), restarted.rejectedIds())
    }

    @Test
    fun testMessageSurvivesRestartAndKeepsItsRegistrationOnDuplicate() {
        val preferences = testPreferences(mutableMapOf("suppressed_candidate_ids" to setOf("existing-discovery")))
        val store = DiscoveryStore(preferences)
        val originalSchedules = store.schedules()
        val original = "내일 오전 10시\n도서관에서 팀 회의"
        val reviewed = "팀 회의 확인용"
        val event = SampleDiscovery.copy(title = "팀 회의", date = SampleDiscovery.date.plusDays(1), place = "도서관")
        val now = LocalDateTime.of(2026, 11, 11, 9, 30)
        assertTrue(store.addTestMessage(original, reviewed, event, now))
        val item = DiscoveryStore(preferences).testMessages().single()
        assertEquals(original, item.message)
        assertEquals(reviewed, item.reviewedMessage)
        assertEquals(DiscoverySource.TestMessage, item.source)
        assertEquals(originalSchedules, store.schedules())
        assertEquals(DiscoveryStatus.New, discoveryListEntries(listOf(item), store.rejectedIds(), emptySet()).single().status)

        store.register(item.id, checkNotNull(item.event))
        assertEquals(DiscoveryStatus.Registered, discoveryListEntries(listOf(item), store.rejectedIds(), store.registeredEvents().keys).single().status)
        store.reject(item.id)
        val restarted = DiscoveryStore(preferences)
        assertFalse(restarted.addTestMessage(" 내일 오전 10시 도서관에서 팀 회의 ", "다른 확인", event.copy(title = "변경 금지"), now.plusDays(1)))
        assertEquals(item, restarted.testMessages().single())
        assertEquals(setOf("existing-discovery"), restarted.rejectedIds())
        assertEquals(event, restarted.registeredEvents()[item.id])
        assertTrue(restarted.schedules().containsAll(originalSchedules))
        assertEquals(event, restarted.schedules().single { it.id == item.id }.event)
    }

    @Test
    fun discoveryListSortsByDiscoveryTimeAndCollapsesLegacyIds() {
        val meeting = discoveryItems(true).single()
        val sms = meeting.copy(id = "sms", source = DiscoverySource.Sms, discoveredAt = meeting.discoveredAt.plusDays(2))
        val newestMeeting = meeting.copy(id = "debug_meeting", discoveredAt = meeting.discoveredAt.plusDays(1))
        val archived = meeting.copy(id = "archived")
        val entries = discoveryListEntries(
            listOf(meeting, archived, sms, newestMeeting),
            suppressedIds = setOf("archived"),
            registeredIds = setOf("debug_meeting", "archived"),
        )

        assertEquals(listOf("sms", "meeting"), entries.map { it.item.id })
        assertEquals(listOf(DiscoveryStatus.New, DiscoveryStatus.Registered), entries.map { it.status })
        assertEquals(newestMeeting.discoveredAt, entries[1].item.discoveredAt)
        assertEquals("SMS", entries.first().item.source.label)
    }

    @Test
    fun debugAndReleaseUseOneFixtureWithTheSameId() {
        val debugItem = discoveryItems(isDebuggable = true).single()
        val releaseItem = discoveryItems(isDebuggable = false).single()

        assertEquals(releaseItem.id, debugItem.id)
        assertEquals(DiscoverySource.DebugFixture, debugItem.source)
        assertEquals("테스트 데이터", debugItem.source.label)
        assertEquals(DiscoverySource.Example, releaseItem.source)
        assertEquals("예시", releaseItem.source.label)
        assertEquals("오후 4시 학교에서 P프 회의", debugItem.message)
    }

    @Test
    fun aMatchingTitleDoesNotChangeThePersistedMessageSource() {
        val preferences = testPreferences(mutableMapOf())
        val store = DiscoveryStore(preferences)
        val now = LocalDateTime.of(2026, 11, 23, 9, 0)
        val title = "P프 회의"
        assertTrue(store.addSmsNotification("보낸 사람", "내일 오전 10시 $title", now))
        assertTrue(store.addTestMessage("직접 입력한 원본", "", SampleDiscovery.copy(title = title), now))
        val reloaded = DiscoveryStore(preferences)
        val sms = reloaded.smsMessages().single()
        val manual = reloaded.testMessages().single()
        val chat = manual.copy(id = "actual-chat", source = DiscoverySource.KakaoTalk)
        val fixture = discoveryItems(true).single()
        val entries = discoveryListEntries(
            listOf(sms, manual, chat, fixture), emptySet(), emptySet(),
        ).associateBy { it.item.id }
        assertTrue(entries.values.all { it.item.details.title == title })
        assertEquals("SMS", entries.getValue(sms.id).item.source.label)
        assertEquals("카카오톡", entries.getValue(chat.id).item.source.label)
        assertEquals("직접 입력한 테스트 메시지", entries.getValue(manual.id).item.source.label)
        assertEquals("테스트 데이터", entries.getValue(fixture.id).item.source.label)
    }

    @Test
    fun registrationKeepsTheFirstSavedFieldsAndDoesNotChangeSuppressedSet() {
        val values = mutableMapOf<String, Any>("suppressed_candidate_ids" to setOf("meeting"))
        val preferences = testPreferences(values)
        val store = DiscoveryStore(preferences)
        val event = SampleDiscovery.copy(
            title = "수정한 회의",
            date = SampleDiscovery.date.plusMonths(1),
            time = SampleDiscovery.time.plusMinutes(30),
            place = "도서관",
            memo = "회의 준비",
        )

        assertEquals(event, store.register("meeting", event))
        assertEquals(event, store.register("debug_meeting", event.copy(title = "중복 탭")))
        store.register("another-discovery", event.copy(title = "별도 회의"))

        val restarted = DiscoveryStore(preferences)
        assertEquals(event, restarted.registeredEvents()["meeting"])
        assertEquals(2, restarted.registeredEvents().size)
        assertEquals(setOf("meeting"), restarted.rejectedIds())
    }

    @Test
    fun editingAndDeletingAnExistingScheduleKeepsOtherSeeds() {
        val preferences = testPreferences(mutableMapOf())
        val store = DiscoveryStore(preferences)
        val original = store.schedules().first { it.id == "class" }.event
        val edited = original.copy(title = "변경 수업", time = original.time.plusHours(1), place = "별관", memo = "준비물")
        assertTrue(store.updateSchedule("class", edited))

        val restarted = DiscoveryStore(preferences)
        assertEquals(edited, todaySchedules(restarted.schedules(), edited.date).first { it.id == "class" }.event)
        assertTrue(restarted.deleteSchedule("class"))
        val remaining = DiscoveryStore(preferences).schedules()
        assertFalse(remaining.any { it.id == "class" })
        assertTrue(remaining.any { it.id == "hospital" })
        assertFalse(restarted.updateSchedule("class", edited))
    }

    @Test
    fun deletingRegisteredMeetingKeepsDiscoverySuppressedAfterServerDeletion() {
        val values = mutableMapOf<String, Any>("suppressed_candidate_ids" to setOf("other-discovery"))
        val preferences = testPreferences(values)
        val store = DiscoveryStore(preferences)
        store.register("meeting", SampleDiscovery)
        store.register("another-discovery", SampleDiscovery.copy(title = "다른 일정"))
        val edited = SampleDiscovery.copy(date = SampleDiscovery.date.plusDays(1), title = "변경 회의")
        assertTrue(store.updateSchedule("debug_meeting", edited))
        assertEquals(edited, store.registeredEvents()["meeting"])
        assertFalse(todaySchedules(store.schedules(), SampleDiscovery.date).any { it.id == "meeting" })
        assertEquals(SampleDiscovery, discoveryItems(false).single().event)

        assertTrue(store.deleteSchedule("meeting"))
        val restarted = DiscoveryStore(preferences)
        assertFalse(restarted.schedules().any { it.id == "meeting" })
        assertFalse(restarted.registeredEvents().containsKey("meeting"))
        assertEquals(setOf("meeting", "other-discovery"), restarted.rejectedIds())
        assertEquals("다른 일정", restarted.registeredEvents()["another-discovery"]?.title)

        assertTrue(discoveryListEntries(discoveryItems(false), restarted.rejectedIds(), restarted.registeredEvents().keys).isEmpty())
        assertFalse(DiscoveryStore(preferences).schedules().any { it.id == "meeting" })
    }

    @Test
    fun localReviewDecisionsAreIdempotentAndContainNoMessageOrScheduleText() {
        val data = mutableMapOf<String, Any>()
        val store = DiscoveryStore(testPreferences(data))
        val item = DiscoveryItem("kakao-device-private", null, "테스트방\n사용자 · 민감한 메시지", SampleDiscovery.date.atStartOfDay(),
            DiscoverySource.KakaoTalk, smsDraft = ExtractedSchedule("민감한 제목", SampleDiscovery.date, SampleDiscovery.time, "민감한 장소"))
        assertEquals(1, store.upsertDeviceCandidates(listOf(item)))
        repeat(2) { store.reject(item.id) }
        assertEquals(0, store.upsertDeviceCandidates(listOf(item)))
        assertTrue(discoveryListEntries(store.kakaoPcMessages(), store.rejectedIds(), emptySet()).isEmpty())
        val payload = data.filterKeys { it.startsWith("feedback-outbox/") }.values.single().toString()
        assertTrue(payload.contains("rejected"))
        assertFalse(payload.contains("민감한"))
        assertFalse(payload.contains(item.id))
    }

    @Test
    fun knownMeetingGetsOneReviewOnlyAndApprovalDoesNotCreateASecondEvent() {
        val data = mutableMapOf<String, Any>()
        val store = DiscoveryStore(testPreferences(data))
        val now = LocalDateTime.of(2026, 12, 9, 10, 0)
        val base = SampleDiscovery.copy(date = now.toLocalDate().plusDays(1), time = LocalTime.of(10, 0), endTime = LocalTime.of(11, 0))
        val original = DiscoveryItem("kakao-device-original", null, "팀방\n예주 · 내일 오전 10시 팀 회의하자", now, DiscoverySource.KakaoTalk,
            smsDraft = ExtractedSchedule(base.title, base.date, base.time, base.place))
        store.upsertDeviceCandidates(listOf(original))
        store.rememberEvidence(com.example.synapse.feature.capture.stableDigest("팀방", "first", "grounded"), original.id)
        store.recordApproval(original, base)
        store.replaceServerEvents(listOf(com.example.synapse.feature.ondevice.ServerEvent(original.id, 3, base)))
        val lines = listOf("first" to "내일 오전 10시 팀 회의하자", "reply" to "10시 반으로 하자")
            .map { (id, text) -> com.example.synapse.feature.ondevice.PhoneMessage(id, "예주", false, text, now.toLocalDate()) }
        val captured = lines.map { com.example.synapse.feature.capture.CapturedLine(it.id, it.sender, it.text, now.toLocalDate().toString(), "오전 10:00", "TEXT") }
        fun scan() = com.example.synapse.feature.capture.ScheduleRevision.collect(store, "팀방", lines, captured, emptyList(), now)
        assertEquals(1, scan().second)
        assertEquals(0, scan().second)
        val change = store.kakaoPcMessages().single { it.changeForId != null }
        assertEquals(original.id, change.changeForId)
        assertEquals(LocalTime.of(10, 30), change.details.time)
        assertEquals(base, store.registeredEvents().getValue(original.id))
        val approved = base.copy(time = LocalTime.of(10, 30), endTime = LocalTime.of(11, 30))
        store.recordApproval(change, approved)
        store.replaceServerEvents(listOf(com.example.synapse.feature.ondevice.ServerEvent(original.id, 3, approved)))
        assertEquals(0, scan().second)
        assertEquals(setOf(original.id), store.registeredEvents().keys)
        assertTrue(change.id in store.rejectedIds())
        assertEquals(2, data.keys.count { it.startsWith("feedback-outbox/") })
    }

    @Test
    fun bareChangeNeedsOneRecentPendingOrApprovedAppointmentAndOnlyPatchesAfterReview() {
        val now = LocalDateTime.of(2026, 12, 9, 9, 0)
        val before = SampleDiscovery.copy(date = now.toLocalDate().plusDays(1), time = LocalTime.of(10, 0))
        fun setup(second: Boolean): DiscoveryStore {
            val store = DiscoveryStore(testPreferences(mutableMapOf()))
            val original = DiscoveryItem("kakao-device-room-event", null, "팀방\n예주 · 내일 오전 10시 회의", now.minusHours(1),
                DiscoverySource.KakaoTalk, smsDraft = ExtractedSchedule(before.title, before.date, before.time, before.place))
            store.upsertDeviceCandidates(listOf(original))
            store.recordApproval(original, before, now.minusMinutes(30))
            if (second) store.upsertDeviceCandidates(listOf(original.copy(id = "kakao-device-second",
                smsDraft = ExtractedSchedule("저녁 약속", before.date, LocalTime.of(19, 0), ""))))
            return store
        }
        fun scan(store: DiscoveryStore, text: String, room: String = "팀방", time: String = "오전 8:55"): Int {
            val row = com.example.synapse.feature.ondevice.PhoneMessage("new", "예주", false, text, now.toLocalDate())
            val capture = com.example.synapse.feature.capture.CapturedLine(row.id, row.sender, row.text,
                now.toLocalDate().toString(), time, "TEXT")
            return com.example.synapse.feature.capture.ScheduleRevision.collect(store, room, listOf(row), listOf(capture), emptyList(), now).second
        }
        val relative = setup(false)
        assertEquals(1, scan(relative, "그럼 30분 늦추자"))
        assertEquals(LocalTime.of(10, 30), relative.kakaoPcMessages().single { it.changeForId != null }.details.time)
        val store = setup(false)
        assertEquals(0, scan(store, "10시 반으로 하자", "다른 방"))
        assertEquals(0, scan(store, "10시 반으로 하자", time = "오전 8:10"))
        assertEquals(0, scan(store, "축구는 10시 반으로 하자"))
        assertEquals(0, scan(setup(true), "10시 반으로 하자"))
        assertEquals(1, scan(store, "그럼 10시 반으로 하자"))
        val proposal = store.kakaoPcMessages().single { it.changeForId != null }
        assertTrue(proposal.reviewNote.orEmpty().contains("확인"))
        assertEquals(before, store.registeredEvents().getValue(proposal.changeForId!!))
        store.reject(proposal.id)
        assertEquals(0, scan(store, "그럼 10시 반으로 하자"))
        assertFalse(proposal.changeForId in store.rejectedIds())
    }

    @Test
    fun feedbackUsesDistinctOutcomesAndOnlyChangedFieldNamesAcrossApprovalAndDeletion() {
        val data = mutableMapOf<String, Any>()
        val store = DiscoveryStore(testPreferences(data))
        val now = LocalDateTime.of(2026, 12, 9, 9, 0)
        val item = DiscoveryItem("kakao-device-hidden-title", SampleDiscovery, "팀방\n본문", now, DiscoverySource.KakaoTalk)
        val changed = SampleDiscovery.copy(time = LocalTime.NOON)
        repeat(2) { store.recordApproval(item.copy(editedEvent = changed), changed, now) }
        repeat(2) { store.recordScheduleDeletion(item.id) }
        val events = data.filterKeys { it.startsWith("feedback-outbox/") }.values.map { org.json.JSONObject(it.toString()) }
            .associateBy { it.getString("outcome") }
        assertEquals(setOf("registered_edited", "deleted_after_register"), events.keys)
        assertEquals("[\"time\"]", events.getValue("registered_edited").getJSONArray("changedFields").toString())
        assertEquals(1, events.values.map { it.getString("candidateId") }.distinct().size)
        assertTrue(events.values.all { it.toString().let { data -> "본문" !in data && item.id !in data } })
    }

    @Test
    fun expiryIsDistinctFromRejectionAndNeverExpiresAnApprovedEntry() {
        val data = mutableMapOf<String, Any>()
        val store = DiscoveryStore(testPreferences(data))
        val now = LocalDateTime.of(2026, 12, 3, 12, 0)
        val future = SampleDiscovery.copy(date = now.toLocalDate().plusMonths(1))
        store.addTestMessage("미검토", "", future, now)
        store.addTestMessage("확인함", "", future, now)
        val candidates = store.testMessages().associateBy { it.message }
        store.register(candidates.getValue("확인함").id, future)
        store.expireUnreviewed(now.plusDays(6))
        assertTrue(store.rejectedIds().isEmpty())
        repeat(2) { store.expireUnreviewed(now.plusDays(7)) }
        assertEquals(setOf(candidates.getValue("미검토").id), store.rejectedIds())
        assertTrue(data.filterKeys { it.startsWith("feedback-outbox/") }.values.single().toString().contains("expired"))
    }

    private fun testPreferences(values: MutableMap<String, Any>): SharedPreferences {
        return preferencesStub(SharedPreferences::class.java) { _, method, args ->
            when (method.name) {
                "getStringSet", "getBoolean", "getLong", "getString" -> values[args[0]] ?: args[1]
                "contains" -> values.containsKey(args[0])
                "getAll" -> values.toMap()
                "edit" -> {
                    val pending = values.toMutableMap()
                    preferencesStub(SharedPreferences.Editor::class.java) { editor, operation, arguments ->
                        when (operation.name) {
                            "putStringSet", "putString", "putLong", "putBoolean" -> editor.also {
                                val key = arguments[0] as String
                                if (arguments[1] == null) pending.remove(key) else pending[key] = arguments[1]
                            }
                            "remove" -> editor.also { pending.remove(arguments[0]) }
                            "commit", "apply" -> {
                                values.clear()
                                values.putAll(pending)
                                if (operation.name == "commit") true else null
                            }
                            else -> error("Unexpected preference edit: ${operation.name}")
                        }
                    }
                }
                else -> error("Unexpected preference access: ${method.name}")
            }
        }
    }

    private fun <T : Any> preferencesStub(type: Class<T>, handler: InvocationHandler): T =
        checkNotNull(type.cast(Proxy.newProxyInstance(type.classLoader, arrayOf(type), handler)))
}
