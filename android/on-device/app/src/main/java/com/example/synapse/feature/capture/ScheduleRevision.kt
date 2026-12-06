package com.example.synapse.feature.capture

import com.example.synapse.feature.discovery.DiscoveredEvent
import com.example.synapse.feature.discovery.DiscoveryItem
import com.example.synapse.feature.discovery.DiscoverySource
import com.example.synapse.feature.discovery.DiscoveryStore
import com.example.synapse.feature.discovery.ExtractedSchedule
import com.example.synapse.feature.ondevice.EvidenceTime
import com.example.synapse.feature.ondevice.PhoneCandidate
import com.example.synapse.feature.ondevice.PhoneMessage
import java.time.LocalDateTime
import java.time.LocalTime

/** Revisions are separate reviewable objects. Their source must identify an existing recommendation in this room. */
internal object ScheduleRevision {
    private val change = Regex("""변경|바꾸|바꿔|바꿀|수정|미루|미뤄|늦추|늦춰|당기|당겨|대신|말고|(?:시|분|반|요일|일|시\s*\d+분)\s*(?:으?로)\s*(?:하자|합시다|할게|정하|할까|하죠|해요|확정)""")
    private val refusal = Regex("""취소|변경\s*(?:없|안)|바꾸지\s*말|바꾸지\s*않|그대로\s*(?:두|가|하)|말까""")
    private val duration = Regex("""(\d{1,3})\s*(분|시간)\s*(?:만|정도)?\s*(늦추|늦춰|미루|미뤄|당기|당겨)""")
    private val clock = Regex("""(?<!\d)(?:(?:오전|오후|저녁|밤|아침)\s*)?\d{1,2}(?::\d{2}|\s*시(?!간)(?:\s*(?:반|\d{1,2}\s*분))?)|정오|자정""")
    private val day = Regex("""\d{4}[-./]\d{1,2}[-./]\d{1,2}|(?:\d{4}년\s*)?(?:\d{1,2}월\s*)?\d{1,2}일(?!간)|(?:(?:이번|다음)\s*주\s*)?[월화수목금토일]요일|오늘|내일|모레""")
    fun isRevision(text: String) = change.containsMatchIn(text) && !refusal.containsMatchIn(text)

    fun changedDraft(before: DiscoveredEvent, line: PhoneMessage, foundPlace: String?): ExtractedSchedule? {
        if (!isRevision(line.text)) return null
        val text = line.text.substringAfterLast("말고").substringAfterLast("대신")
        val dateMatch = day.findAll(text).toList()
        val clockMatch = clock.findAll(text).toList()
        if (dateMatch.size > 1 || clockMatch.size > 1) return null
        val date = dateMatch.firstOrNull()?.let { EvidenceTime.date(it.value, line.sentDate) ?: return null }
        val delta = duration.find(text)
        val shifted = delta?.let {
            val amount = it.groupValues[1].toLong() * if (it.groupValues[2] == "시간") 60 else 1
            if (amount !in 1..1440) return null
            before.date.atTime(before.time).plusMinutes(if (it.groupValues[3].startsWith("당")) -amount else amount)
        }
        val time = clockMatch.firstOrNull()?.let {
            EvidenceTime.time(it.value) ?: run {
                // A bare "10시 반" can inherit the meridiem of a registered 10 o'clock meeting.
                val hour = it.value.takeWhile(Char::isDigit).toIntOrNull() ?: return null
                if (hour % 12 != before.time.hour % 12) return null
                EvidenceTime.time((if (before.time < LocalTime.NOON) "오전 " else "오후 ") + it.value) ?: return null
            }
        }
        if (shifted != null && (date != null || time != null)) return null
        val place = foundPlace?.takeIf { it.isNotBlank() && it in text }
        val updated = ExtractedSchedule(before.title, date ?: shifted?.toLocalDate() ?: before.date,
            time ?: shifted?.toLocalTime() ?: before.time, place ?: before.place)
        return updated.takeIf { it.date != before.date || it.time != before.time || it.place != before.place }
    }

    // A new service process may assign a new ID. Fully corroborated same-author timestamps can re-anchor it.
    fun sourceAnchors(room: String, id: String, source: CapturedLine?): List<String> = buildList {
        add(stableDigest(room, id, "grounded"))
        if (source != null && source.sender.isNotBlank() && source.sender != "확인 불가" && source.text.trim().length >= 12 && source.date.isNotBlank() && minuteOfDay(source.time) in 0..1439)
            add(stableDigest(room, source.sender, source.date, source.time, source.text.trim(), "grounded-clock"))
    }

    // Do not relate "축구는 10시 반으로 하자" to a meeting simply because this room has one meeting.
    private val bareInstruction = Regex("""^(?:(?:그럼|그러면|그냥|우리|시간을|시간은|시간)\s*[,! ]*\s*)*(?:오전|오후|밤|아침|저녁)?\s*\d{1,2}\s*(?::\d{2}|시(?!간)(?:\s*(?:반|\d{1,2}\s*분))?)\s*(?:으?로)\s*(?:하자|합시다|할게요?|해요|하죠|할까요?|바꾸자|바꿔요|변경(?:하자|할게요?|해요)?)[.!?~\s]*$""")

    private val bareShift = Regex("""^(?:(?:그럼|그러면|그냥|시간을|시간은)\s*[,! ]*\s*)*\d{1,3}\s*(?:분|시간)\s*(?:만|정도)?\s*(?:늦추자|늦춰(?:요|줘)?|미루자|미뤄(?:요|줘)?|당기자|당겨(?:요|줘)?)[.!?~\s]*$""")

    private fun onlyRecentTarget(
        store: DiscoveryStore, known: List<DiscoveryItem>, registered: Map<String, DiscoveredEvent>,
        revision: PhoneMessage, observed: CapturedLine?, now: LocalDateTime,
    ): String? {
        val text = revision.text.trim()
        if (!bareInstruction.matches(text) && !bareShift.matches(text)) return null
        val day = revision.sentDate ?: return null
        if (day < now.toLocalDate().minusDays(1) || day > now.toLocalDate()) return null
        val suppressed = store.rejectedIds()
        val active = known.filter { item ->
            val date = registered[item.id]?.date ?: item.details.date
            item.id !in suppressed && (date == null || !date.isBefore(day)) &&
                (item.id in registered || item.discoveredAt.plusDays(7).isAfter(now))
        }
        val target = active.singleOrNull() ?: return null
        val base = registered[target.id] ?: return null
        if (base.date > day.plusDays(7)) return null
        val approved = store.lastApprovedAt(target.id) ?: return null
        if (approved.isBefore(now.minusDays(7)) || approved.isAfter(now) || day < approved.toLocalDate()) return null
        val minute = minuteOfDay(observed?.time.orEmpty())
        if (minute in 0..1439 && day.atStartOfDay().plusMinutes(minute.toLong()) <
                approved.withSecond(0).withNano(0)) return null
        return target.id
    }

    fun collect(store: DiscoveryStore, room: String, lines: List<PhoneMessage>, captured: List<CapturedLine>,
                findings: List<PhoneCandidate>, now: LocalDateTime): Pair<Set<String>, Int> {
        val registered = store.registeredEvents()
        val known = store.kakaoPcMessages().filter { it.sourceRoom == room && it.changeForId == null }
        if (known.isEmpty()) return emptySet<String>() to 0
        val knownIds = known.mapTo(mutableSetOf()) { it.id }
        val capturedById = captured.associateBy { it.id }
        val handled = mutableSetOf<String>()
        var added = 0
        for ((i, revision) in lines.withIndex()) {
            if (!isRevision(revision.text)) continue
            val nearby = lines.subList(maxOf(0, i - 8), i)
            val neighbors = nearby.flatMap { row ->
                sourceAnchors(room, row.id, capturedById[row.id]).mapNotNull(store::lookupEvidence)
            }.toSet()
            val named = known.filter { item ->
                val title = registered[item.id]?.title ?: item.details.title
                title.trim().length >= 2 && title in revision.text
            }.map { it.id }.toSet()
            val targets = when {
                named.isNotEmpty() && neighbors.isNotEmpty() -> named.intersect(neighbors)
                named.isNotEmpty() -> named
                else -> neighbors
            }.intersect(knownIds)
            val implicit = if (named.isEmpty() && neighbors.isEmpty()) {
                onlyRecentTarget(store, known, registered, revision, capturedById[revision.id], now)
            } else null
            val target = targets.singleOrNull() ?: implicit
            if (target == null) {
                if (targets.size > 1 || named.isNotEmpty() && neighbors.isNotEmpty()) handled.add(revision.id)
                continue
            }
            val revisionId = "kakao-device-change-" + stableDigest(target, revision.id)
            val before = registered[target]
            if (before == null) {
                // This change was already present while the original appointment was still pending.
                store.rememberRevision(revisionId)
                if (target in store.rejectedIds()) handled.add(revision.id)
                continue
            }
            handled.add(revision.id)
            if (store.knowsRevision(revisionId) || target in store.rejectedIds()) continue
            val foundPlace = findings.filter { revision.id in it.evidenceIds }.map { it.place }.filter(String::isNotBlank).distinct().singleOrNull()
            val updated = changedDraft(before, revision, foundPlace) ?: continue
            val stamp = captured.firstOrNull { it.id == revision.id }?.let { source ->
                val minute = minuteOfDay(source.time)
                revision.sentDate?.takeIf { minute in 0..1439 }?.let { it.toEpochDay() * 1440 + minute }
            }
            val preceding = lines.take(i).mapTo(mutableSetOf()) { "kakao-device-change-" + stableDigest(target, it.id) }
            val item = DiscoveryItem(revisionId, null, room + "\n" + revision.sender + " · " + revision.text,
                now, DiscoverySource.KakaoTalk, smsDraft = updated, changeForId = target, changeBaseline = before,
                reviewNote = if (implicit != null) "이 방에 예정된 약속이 한 건 있어 연결했습니다. 대화가 이 일정을 가리키는지 확인해 주세요." else null)
            added += store.saveRevision(item, stamp, preceding)
        }
        return handled to added
    }
}
