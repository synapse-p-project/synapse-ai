package com.example.synapse.feature.discovery

import android.content.Context
import android.content.SharedPreferences
import com.example.synapse.feature.schedule.SampleSchedules
import com.example.synapse.feature.schedule.ScheduleEntry
import java.security.MessageDigest
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import org.json.JSONObject

internal data class DiscoveredEvent(
    val title: String,
    val date: LocalDate,
    val time: LocalTime,
    val place: String,
    val memo: String = "",
    val endTime: LocalTime? = null,
)

internal val SampleDiscovery = DiscoveredEvent(
    title = "P표 회의",
    date = LocalDate.of(2026, 11, 11),
    time = LocalTime.of(16, 0),
    place = "학교",
)

internal data class DiscoveryItem(
    val id: String,
    val event: DiscoveredEvent?,
    val message: String,
    val discoveredAt: LocalDateTime,
    val source: DiscoverySource,
    val reviewedMessage: String? = null,
    val smsDraft: ExtractedSchedule? = null,
    val editedEvent: DiscoveredEvent? = null,
    val reviewNote: String? = null,
    val changeForId: String? = null,
    val changeBaseline: DiscoveredEvent? = null,
) {
    // On-device candidates store the room title on the first line, followed by cited messages.
    val sourceRoom: String?
        get() = message.substringBefore('\n').trim().takeIf {
            source == DiscoverySource.KakaoTalk && id.startsWith("kakao-device-") &&
                message.contains('\n') && it.isNotBlank()
        }

    val evidenceText: String
        get() = if (sourceRoom != null) message.substringAfter('\n') else message

    val details: ExtractedSchedule
        get() = (editedEvent ?: event)?.let { ExtractedSchedule(it.title, it.date, it.time, it.place) }
            ?: checkNotNull(smsDraft)
}

internal enum class DiscoverySource(val label: String, val icon: String, val isFixture: Boolean = false) {
    Sms("SMS", "message"),
    KakaoTalk("카카오톡", "chat"),
    TestMessage("직접 입력한 테스트 메시지", "message"),
    Example("예시", "spark", isFixture = true),
    DebugFixture("테스트 데이터", "spark", isFixture = true),
}

internal const val MeetingDiscoveryId = "meeting"
private const val LegacyDebugMeetingId = "debug_meeting"
private const val SuppressedIdsKey = "suppressed_candidate_ids"
private const val RegistrationIdsKey = "registration_ids"
private const val ManualScheduleIdsKey = "manual_schedule_ids"
private const val EditedDiscoveryIdsKey = "edited_discovery_ids"
private const val DeletedSeedsKey = "deleted_schedule_seeds"
private const val LegacyRegistrationKey = "meeting_registration"
private const val TestMessageIdsKey = "test_message_ids"
private const val SmsIdsKey = "sms_ids"
internal const val SmsPreferencesName = "sms_discovery"
private val EventFields = listOf("title", "date", "time", "place", "memo", "endTime")

private val MeetingDiscovery = DiscoveryItem(
    MeetingDiscoveryId,
    SampleDiscovery,
    "오늘 오후 4시에 학교에서\nP표 회의 진행하겠습니다!",
    LocalDateTime.of(2026, 11, 11, 9, 0),
    source = DiscoverySource.Example,
)
private val TestDiscovery = MeetingDiscovery.copy(
    event = SampleDiscovery.copy(title = "P프 회의"),
    message = "오후 4시 학교에서 P프 회의",
    source = DiscoverySource.DebugFixture,
)

internal fun discoveryItems(isDebuggable: Boolean): List<DiscoveryItem> =
    listOf(if (isDebuggable) TestDiscovery else MeetingDiscovery)

internal fun canonicalDiscoveryId(id: String): String =
    if (id == LegacyDebugMeetingId) MeetingDiscoveryId else id

internal enum class DiscoveryStatus {
    New, Registered,
}

internal data class DiscoveryListEntry(val item: DiscoveryItem, val status: DiscoveryStatus)

internal fun discoveryListEntries(
    items: List<DiscoveryItem>,
    suppressedIds: Set<String>,
    registeredIds: Set<String>,
    edits: Map<String, DiscoveredEvent> = emptyMap(),
): List<DiscoveryListEntry> {
    val suppressed = suppressedIds.mapTo(mutableSetOf(), ::canonicalDiscoveryId)
    val registered = registeredIds.mapTo(mutableSetOf(), ::canonicalDiscoveryId)
    return items.filterNot { canonicalDiscoveryId(it.id) in suppressed }.sortedByDescending { it.discoveredAt }.distinctBy { canonicalDiscoveryId(it.id) }.map { item ->
        val id = canonicalDiscoveryId(item.id)
        val status = if (id in registered) DiscoveryStatus.Registered else DiscoveryStatus.New
        DiscoveryListEntry(item.copy(id = id, editedEvent = edits[id] ?: item.editedEvent), status)
    }
}

internal val DiscoveryTimeLabel = DateTimeFormatter.ofPattern("a h:mm", Locale.KOREAN)

internal fun DiscoveredEvent.scheduleTimeLabel(): String {
    val startLabel = time.format(DiscoveryTimeLabel)
    val endLabel = endTime?.format(DiscoveryTimeLabel) ?: return startLabel
    return "$startLabel ~ $endLabel"
}

internal class DiscoveryStore(
    private val preferences: SharedPreferences,
    private val smsPreferences: SharedPreferences = preferences,
    private val scheduleFeedback: (() -> Unit)? = null,
) {
    constructor(context: Context) : this(
        context.getSharedPreferences("discovery", Context.MODE_PRIVATE),
        context.getSharedPreferences(SmsPreferencesName, Context.MODE_PRIVATE),
    )

    constructor(context: Context, accountId: String) : this(
        context.getSharedPreferences("discovery_account_" + accountId, Context.MODE_PRIVATE),
        context.getSharedPreferences("sms_account_" + accountId, Context.MODE_PRIVATE),
        { CandidateFeedback.retry(context.applicationContext, accountId) },
    )

    fun observeKakao(onChange: () -> Unit): () -> Unit {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == SuppressedIdsKey || key == "kakao_pc_ids" || key?.startsWith("kakao-pc/") == true) onChange()
        }
        preferences.registerOnSharedPreferenceChangeListener(listener)
        return { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    fun serverIds(): Map<String, Long> = synchronized(preferences) {
        registeredEvents().keys.associateWith { preferences.getLong("server-id/" + it, 0) }.filterValues { it > 0 }
    }

    fun replaceServerEvents(rows: List<com.example.synapse.feature.ondevice.ServerEvent>) = synchronized(preferences) {
        val ids = rows.mapTo(mutableSetOf()) { it.key }
        val removed = registeredEvents().keys - ids
        val edit = preferences.edit().putStringSet(RegistrationIdsKey, ids)
        removed.forEach { edit.removeEvent(registrationKey(it)).remove("server-id/" + it) }
        val suppressed = rejectedIds().toMutableSet().apply { addAll(removed) }
        val remote = rows.associateBy { it.key }
        for (proposal in kakaoPcMessages().filter { it.changeForId != null && it.id !in suppressed }) {
            if (remote[proposal.changeForId]?.event != proposal.changeBaseline) suppressed.add(proposal.id)
        }
        if (suppressed != rejectedIds()) edit.putStringSet(SuppressedIdsKey, suppressed)
        rows.forEach {
            edit.putEvent(registrationKey(it.key), it.event).putLong("server-id/" + it.key, it.serverId)
            val candidateKey = "kakao-pc/" + it.key
            preferences.getString(candidateKey, null)?.let { raw ->
                val candidate = JSONObject(raw)
                if (candidate.has("reviewNote")) {
                    candidate.remove("reviewNote")
                    edit.putString(candidateKey, candidate.toString())
                }
            }
        }
        edit.apply()
    }

    fun smsMessages(): List<DiscoveryItem> = synchronized(smsPreferences) {
        smsPreferences.getStringSet(SmsIdsKey, emptySet()).orEmpty().mapNotNull { id ->
            val key = "sms/$id"
            val title = smsPreferences.getString("$key/title", null) ?: return@mapNotNull null
            val body = smsPreferences.getString("$key/body", null) ?: return@mapNotNull null
            val discoveredAt = smsPreferences.getString("$key/discovered-at", null) ?: return@mapNotNull null
            runCatching {
                DiscoveryItem(
                    id = id,
                    event = null,
                    message = body,
                    discoveredAt = LocalDateTime.parse(discoveredAt),
                    source = DiscoverySource.Sms,
                    smsDraft = ExtractedSchedule(
                        title,
                        smsPreferences.getString("$key/date", null)?.let(LocalDate::parse),
                        smsPreferences.getString("$key/time", null)?.let(LocalTime::parse),
                        smsPreferences.getString("$key/place", "").orEmpty(),
                    ),
                )
            }.getOrNull()
        }
    }

    fun observeSmsMessages(onChanged: (List<DiscoveryItem>) -> Unit): () -> Unit {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == SmsIdsKey) onChanged(smsMessages())
        }
        smsPreferences.registerOnSharedPreferenceChangeListener(listener)
        onChanged(smsMessages())
        return { smsPreferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    fun addSmsNotification(title: String, body: String, discoveredAt: LocalDateTime): Boolean = synchronized(smsPreferences) {
        if (body.isBlank()) return@synchronized false
        val draft = extractSchedule(body, discoveredAt.toLocalDate())
        if (draft.title.isBlank() || !hasScheduleTimeCue(body)) return@synchronized false

        val id = "sms-" + messageHash(normalizeMessage(title) + "\u0000" + normalizeMessage(body))
        val ids = smsPreferences.getStringSet(SmsIdsKey, emptySet()).orEmpty()
        if (id in ids) return@synchronized false

        smsPreferences.edit()
            .putStringSet(SmsIdsKey, ids + id)
            .putString("sms/$id/title", draft.title)
            .putString("sms/$id/body", body)
            .putString("sms/$id/discovered-at", discoveredAt.toString())
            .putString("sms/$id/place", draft.place)
            .apply {
                draft.date?.let { putString("sms/$id/date", it.toString()) }
                draft.time?.let { putString("sms/$id/time", it.toString()) }
            }
            .apply()
        true
    }

    fun kakaoPcMessages(): List<DiscoveryItem> = synchronized(preferences) {
        preferences.getStringSet("kakao_pc_ids", emptySet()).orEmpty().mapNotNull { id ->
            runCatching {
                val row = JSONObject(requireNotNull(preferences.getString("kakao-pc/$id", null)))
                fun part(key: String) = if (row.isNull(key)) null else row.getString(key)
                DiscoveryItem(id, null, row.getString("details"), LocalDateTime.parse(row.getString("at")),
                    DiscoverySource.KakaoTalk, smsDraft = ExtractedSchedule(row.getString("title"),
                        part("date")?.let(LocalDate::parse), part("time")?.let(LocalTime::parse), row.getString("place")),
                    reviewNote = part("reviewNote"), changeForId = part("changeForId"),
                    changeBaseline = readEvent("change-baseline/$id"))
            }.getOrNull()
        }
    }

    fun flagCancellation(id: String, contextLine: String) = synchronized(preferences) {
        if (id in registeredEvents() || id in rejectedIds()) return@synchronized
        val key = "kakao-pc/" + id
        val value = preferences.getString(key, null) ?: return@synchronized
        val row = JSONObject(value)
        row.put("reviewNote", "이후 대화에 취소 언급이 있습니다. 등록 전 확인해 주세요.\n" + contextLine.take(160))
        preferences.edit().putString(key, row.toString()).apply()
    }

    fun knowsRevision(id: String) = preferences.contains("seen-revision/$id")

    fun rememberRevision(id: String) {
        if (!knowsRevision(id)) preferences.edit().putBoolean("seen-revision/$id", true).apply()
    }

    /** Keep just the newest supported change for a registered event. A scroll into older text must not win. */
    fun saveRevision(item: DiscoveryItem, stamp: Long?, earlier: Set<String>): Int = synchronized(preferences) {
        val target = item.changeForId ?: return@synchronized 0
        if (knowsRevision(item.id) || item.id in rejectedIds()) return@synchronized 0
        val existing = kakaoPcMessages().filter { it.changeForId == target && it.id !in rejectedIds() && it.id != item.id }
        for (old in existing) {
            if (old.id in earlier) continue
            val oldStamp = preferences.getLong("revision-time/" + old.id, Long.MIN_VALUE)
            if (stamp == null || oldStamp == Long.MIN_VALUE || stamp <= oldStamp) {
                // With no reliable ordering keep the current proposal; a later contiguous scan can disambiguate.
                return@synchronized 0
            }
        }
        val count = storeKakaoMessages(listOf(item), true)
        if (count > 0 || preferences.contains("kakao-pc/" + item.id)) {
            val edit = preferences.edit().putBoolean("seen-revision/" + item.id, true)
            stamp?.let { edit.putLong("revision-time/" + item.id, it) }
            if (existing.isNotEmpty()) edit.putStringSet(SuppressedIdsKey, rejectedIds() + existing.map { it.id })
            edit.apply()
        }
        count
    }

    fun lookupEvidence(digest: String): String? = preferences.getString("candidate-evidence/" + digest, null)
    fun rememberEvidence(digest: String, id: String) { preferences.edit().putString("candidate-evidence/" + digest, id).apply() }

    fun upsertDeviceCandidates(items: List<DiscoveryItem>): Int = storeKakaoMessages(items, true)
    fun addKakaoPcMessages(items: List<DiscoveryItem>): Int = storeKakaoMessages(items, false)
    private fun storeKakaoMessages(items: List<DiscoveryItem>, refresh: Boolean): Int = synchronized(preferences) {
        val old = preferences.getStringSet("kakao_pc_ids", emptySet()).orEmpty()
        val suppressed = rejectedIds()
        val registered = registeredEvents()
        val fresh = items.filter { it.id !in suppressed && it.id !in registered && (refresh || it.id !in old) &&
            it.source == DiscoverySource.KakaoTalk &&
            (it.changeForId == null || (it.changeBaseline != null && registered[it.changeForId] == it.changeBaseline)) }
        if (fresh.isEmpty()) return@synchronized 0
        val editor = preferences.edit().putStringSet("kakao_pc_ids", old + fresh.map { it.id })
        fresh.forEach { item ->
            val draft = item.details
            val previous = if (refresh && item.id in old) {
                preferences.getString("kakao-pc/${item.id}", null)?.let(::JSONObject)
            } else null
            fun previousField(name: String) = previous?.takeUnless { it.isNull(name) }?.getString(name)
            item.changeBaseline?.let { editor.putEvent("change-baseline/${item.id}", it) }
            editor.putString("kakao-pc/${item.id}", JSONObject()
                .put("changeForId", item.changeForId)
                .put("at", previousField("at") ?: item.discoveredAt.toString()).put("details", item.message)
                .put("reviewNote", item.reviewNote ?: previousField("reviewNote"))
                .put("title", draft.title).put("date", draft.date?.toString() ?: previousField("date"))
                .put("time", draft.time?.toString() ?: previousField("time")).put("place", draft.place.ifBlank { previousField("place").orEmpty() }).toString())
        }
        check(editor.commit()) { "기기에 일정 후보를 저장하지 못했습니다." }
        fresh.count { it.id !in old }
    }

    fun testMessages(): List<DiscoveryItem> = synchronized(preferences) {
        preferences.getStringSet(TestMessageIdsKey, emptySet()).orEmpty().mapNotNull { id ->
            val key = "test-messages/$id"
            val event = readEvent(key) ?: return@mapNotNull null
            val original = preferences.getString("$key/message", null) ?: return@mapNotNull null
            val discoveredAt = preferences.getString("$key/discovered-at", null) ?: return@mapNotNull null
            runCatching {
                DiscoveryItem(
                    id = id,
                    event = event,
                    message = original,
                    discoveredAt = LocalDateTime.parse(discoveredAt),
                    source = DiscoverySource.TestMessage,
                    reviewedMessage = preferences.getString("$key/reviewed-message", null),
                )
            }.getOrNull()
        }
    }

    fun addTestMessage(original: String, reviewed: String, event: DiscoveredEvent, discoveredAt: LocalDateTime): Boolean =
        synchronized(preferences) {
            val normalized = normalizeMessage(original)
            if (normalized.isEmpty() || listOf(MeetingDiscovery, TestDiscovery).any {
                    normalizeMessage(it.message) == normalized
                }
            ) return@synchronized false

            val id = "test-" + messageHash(normalized)
            val ids = preferences.getStringSet(TestMessageIdsKey, emptySet()).orEmpty()
            if (id in ids) return@synchronized false

            val key = "test-messages/$id"
            preferences.edit()
                .putStringSet(TestMessageIdsKey, ids + id)
                .putEvent(key, event)
                .putString("$key/message", original)
                .apply {
                    if (reviewed.isNotBlank() && reviewed != original) putString("$key/reviewed-message", reviewed)
                }
                .putString("$key/discovered-at", discoveredAt.toString())
                .apply()
            true
        }

    private fun normalizeMessage(message: String): String =
        message.trim().replace(Regex("""\s+"""), " ")

    private fun messageHash(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { byte -> (byte.toInt() and 0xff).toString(16).padStart(2, '0') }

    fun rejectedIds(): Set<String> = preferences.getStringSet(SuppressedIdsKey, emptySet()).orEmpty().toSet()

    fun reject(id: String): Set<String> = synchronized(preferences) {
        val current = rejectedIds()
        if (id in current || id in registeredEvents()) return@synchronized current
        val suppressed = current + id
        val edit = preferences.edit().putStringSet(SuppressedIdsKey, suppressed)
        enqueueFeedback(edit, id, "rejected")
        edit.apply()
        scheduleFeedback?.invoke()
        suppressed
    }

    /** Expire only unreviewed candidates. Calendar edits and registered events are never expired here. */
    fun expireUnreviewed(now: LocalDateTime = LocalDateTime.now()) = synchronized(preferences) {
        val candidates = kakaoPcMessages() + smsMessages() + testMessages()
        val suppressed = rejectedIds()
        val registered = registeredEvents()
        val edits = discoveryEdits()
        val expired = candidates.filter { item ->
            val date = edits[item.id]?.date ?: item.details.date
            item.id !in suppressed && item.id !in registered &&
                (date?.isBefore(now.toLocalDate()) == true || !item.discoveredAt.plusDays(7).isAfter(now))
        }
        if (expired.isNotEmpty()) {
            val edit = preferences.edit().putStringSet(SuppressedIdsKey, suppressed + expired.map { it.id })
            expired.forEach { enqueueFeedback(edit, it.id, "expired") }
            edit.apply()
            scheduleFeedback?.invoke()
        }
    }

    /** Called only after the approved POST/PATCH succeeds. Compare to the AI's draft, before user editing. */
    fun recordApproval(item: DiscoveryItem, event: DiscoveredEvent, now: LocalDateTime = LocalDateTime.now()) = synchronized(preferences) {
        val original = item.changeBaseline?.let { ExtractedSchedule(it.title, it.date, it.time, it.place) }
            ?: item.copy(editedEvent = null).details
        val changed = buildList {
            if (original.title != event.title) add("title")
            if (original.date != event.date) add("date")
            if (original.time != event.time) add("time")
            if (original.place != event.place) add("place")
        }
        val outcome = when {
            item.changeForId != null -> "change_approved"
            changed.isEmpty() -> "registered"
            else -> "registered_edited"
        }
        val edit = preferences.edit()
        val scheduleKey = item.changeForId ?: item.id
        val registrations = preferences.getStringSet(RegistrationIdsKey, emptySet()).orEmpty()
        edit.putStringSet(RegistrationIdsKey, registrations + scheduleKey).putEvent(registrationKey(scheduleKey), event)
            .putString("reviewed-at/$scheduleKey", now.toString())
        if (item.changeForId != null) edit.putStringSet(SuppressedIdsKey, rejectedIds() + item.id)
        enqueueFeedback(edit, item.id, outcome, changed)
        edit.apply()
        scheduleFeedback?.invoke()
    }

    fun lastApprovedAt(id: String): LocalDateTime? =
        preferences.getString("reviewed-at/$id", null)?.let { runCatching { LocalDateTime.parse(it) }.getOrNull() }

    fun recordScheduleDeletion(id: String) = synchronized(preferences) {
        // Only a calendar event originating in an AI candidate has a recommendation outcome.
        if (!preferences.contains("feedback-candidate/$id")) return@synchronized
        val related = kakaoPcMessages().filter { it.changeForId == id }.map { it.id }
        val edit = preferences.edit().putStringSet(SuppressedIdsKey, rejectedIds() + related + id)
        enqueueFeedback(edit, id, "deleted_after_register")
        edit.apply()
        scheduleFeedback?.invoke()
    }

    private fun enqueueFeedback(editor: SharedPreferences.Editor, id: String, outcome: String, fields: List<String> = emptyList()) {
        CandidateFeedback.enqueue(preferences, editor, id, outcome, fields)
    }

    fun discoveryEdits(): Map<String, DiscoveredEvent> = synchronized(preferences) {
        preferences.getStringSet(EditedDiscoveryIdsKey, emptySet()).orEmpty().mapNotNull { id ->
            readEvent(discoveryEditKey(id))?.let { id to it }
        }.toMap()
    }

    fun updateDiscovery(discoveryId: String, event: DiscoveredEvent): Boolean = synchronized(preferences) {
        val id = canonicalDiscoveryId(discoveryId)
        if (event.title.isBlank() || id in registeredEvents() || id in rejectedIds()) return@synchronized false
        if (id != MeetingDiscoveryId &&
            id !in preferences.getStringSet("kakao_pc_ids", emptySet()).orEmpty() &&
            id !in preferences.getStringSet(TestMessageIdsKey, emptySet()).orEmpty() &&
            id !in smsPreferences.getStringSet(SmsIdsKey, emptySet()).orEmpty()
        ) return@synchronized false

        val ids = preferences.getStringSet(EditedDiscoveryIdsKey, emptySet()).orEmpty() + id
        preferences.edit()
            .putStringSet(EditedDiscoveryIdsKey, ids)
            .putEvent(discoveryEditKey(id), event)
            .apply()
        true
    }

    fun registeredEvents(): Map<String, DiscoveredEvent> = synchronized(preferences) {
        val registrations = mutableMapOf<String, DiscoveredEvent>()
        legacyRegistration()?.let { registrations[MeetingDiscoveryId] = it }
        preferences.getStringSet(RegistrationIdsKey, emptySet()).orEmpty().forEach { id ->
            readRegistration(id)?.let { registrations[canonicalDiscoveryId(id)] = it }
        }
        registrations.toMap()
    }

    fun register(discoveryId: String, event: DiscoveredEvent): DiscoveredEvent = synchronized(preferences) {
        val id = canonicalDiscoveryId(discoveryId)
        registeredEvents()[id]?.let { return@synchronized it }
        val ids = preferences.getStringSet(RegistrationIdsKey, emptySet()).orEmpty() + id
        preferences.edit()
            .putStringSet(RegistrationIdsKey, ids)
            .putEvent(registrationKey(id), event)
            .apply()
        event
    }

    fun addManualSchedule(event: DiscoveredEvent): ScheduleEntry = synchronized(preferences) {
        val id = "manual-${UUID.randomUUID()}"
        preferences.edit()
            .putStringSet(ManualScheduleIdsKey, manualScheduleIds() + id)
            .putEvent(manualScheduleKey(id), event)
            .apply()
        ScheduleEntry(id, event)
    }

    fun schedules(): List<ScheduleEntry> = synchronized(preferences) {
        val registrations = registeredEvents()
        val deleted = preferences.getStringSet(DeletedSeedsKey, emptySet()).orEmpty()
        val seeds = SampleSchedules.filterNot { it.id in deleted || it.id in registrations }.map { seed ->
            val edited = readEvent(seedKey(seed.id))
            if (edited == null) seed else seed.copy(
                event = edited,
                isSample = false,
                todayPlace = if (edited.place == seed.event.place) seed.todayPlace else edited.place,
            )
        }
        val manual = manualScheduleIds().mapNotNull { id ->
            readEvent(manualScheduleKey(id))?.let { ScheduleEntry(id, it) }
        }
        val saved = registrations.map { (id, event) ->
            val source = when {
                id.startsWith("sms-") -> "SMS"
                id.startsWith("test-") -> "테스트 메시지"
                id.startsWith("manual-") -> "직접 등록"
                id.startsWith("server-") -> "서버 일정"
                else -> "AI 발견"
            }
            ScheduleEntry(id, event, source)
        }
        seeds + saved + manual
    }

    fun updateSchedule(scheduleId: String, event: DiscoveredEvent): Boolean = synchronized(preferences) {
        val id = canonicalDiscoveryId(scheduleId)
        if (schedules().none { it.id == id }) return@synchronized false
        val editor = preferences.edit()
        if (id in registeredEvents()) {
            val ids = preferences.getStringSet(RegistrationIdsKey, emptySet()).orEmpty()
            val aliases = ids.filter { it != id && canonicalDiscoveryId(it) == id }
            for (alias in aliases) editor.removeEvent(registrationKey(alias))
            editor.putStringSet(RegistrationIdsKey, ids - aliases.toSet() + id)
                .putEvent(registrationKey(id), event)
        } else if (id in manualScheduleIds()) {
            editor.putEvent(manualScheduleKey(id), event)
        } else {
            editor.putEvent(seedKey(id), event)
        }
        editor.apply()
        true
    }

    fun deleteSchedule(scheduleId: String): Boolean = synchronized(preferences) {
        val id = canonicalDiscoveryId(scheduleId)
        if (schedules().none { it.id == id }) return@synchronized false
        val editor = preferences.edit()
        if (id in registeredEvents()) {
            val ids = preferences.getStringSet(RegistrationIdsKey, emptySet()).orEmpty()
            val matching = ids.filter { canonicalDiscoveryId(it) == id }.toSet()
            for (storedId in matching + id) editor.removeEvent(registrationKey(storedId))
            editor.putStringSet(RegistrationIdsKey, ids - matching)
                .putStringSet(SuppressedIdsKey, rejectedIds() + id)
            if (id == MeetingDiscoveryId) editor.remove(LegacyRegistrationKey)
        }
        if (SampleSchedules.any { it.id == id }) {
            val deleted = preferences.getStringSet(DeletedSeedsKey, emptySet()).orEmpty()
            editor.putStringSet(DeletedSeedsKey, deleted + id).removeEvent(seedKey(id))
        }
        val manualIds = manualScheduleIds()
        if (id in manualIds) {
            editor.putStringSet(ManualScheduleIdsKey, manualIds - id)
                .removeEvent(manualScheduleKey(id))
        }
        editor.apply()
        true
    }

    private fun SharedPreferences.Editor.putEvent(key: String, event: DiscoveredEvent): SharedPreferences.Editor =
        putString("$key/title", event.title)
            .putString("$key/date", event.date.toString())
            .putString("$key/time", event.time.toString())
            .putString("$key/place", event.place)
            .putString("$key/memo", event.memo)
            .putString("$key/endTime", event.endTime?.toString())

    private fun SharedPreferences.Editor.removeEvent(key: String): SharedPreferences.Editor = apply {
        for (field in EventFields) remove("$key/$field")
    }

    private fun readRegistration(id: String): DiscoveredEvent? = readEvent(registrationKey(id))

    private fun readEvent(key: String): DiscoveredEvent? {
        val title = preferences.getString("$key/title", null) ?: return null
        val date = preferences.getString("$key/date", null) ?: return null
        val time = preferences.getString("$key/time", null) ?: return null
        return runCatching {
            val startTime = LocalTime.parse(time)
            val endTime = preferences.getString("$key/endTime", null)?.let { stored ->
                runCatching { LocalTime.parse(stored) }.getOrNull()?.takeIf { it.isAfter(startTime) }
            }
            DiscoveredEvent(
                title = title,
                date = LocalDate.parse(date),
                time = startTime,
                place = preferences.getString("$key/place", "").orEmpty(),
                memo = preferences.getString("$key/memo", "").orEmpty(),
                endTime = endTime,
            )
        }.getOrNull()
    }

    private fun registrationKey(id: String): String = "registrations/$id"

    private fun manualScheduleIds(): Set<String> =
        preferences.getStringSet(ManualScheduleIdsKey, emptySet()).orEmpty()

    private fun manualScheduleKey(id: String): String = "manual-schedules/$id"

    private fun discoveryEditKey(id: String): String = "discovery-edits/$id"

    private fun seedKey(id: String): String = "schedule-seeds/$id"

    private fun legacyRegistration(): DiscoveredEvent? {
        val value = preferences.getString(LegacyRegistrationKey, null) ?: return null
        return runCatching {
            val json = JSONObject(value)
            DiscoveredEvent(
                title = json.getString("title"),
                date = LocalDate.parse(json.getString("date")),
                time = LocalTime.parse(json.getString("time")),
                place = json.getString("place"),
                memo = json.optString("memo"),
            )
        }.getOrNull()
    }

}
