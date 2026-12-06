package com.example.synapse.feature.capture

import android.content.Context
import android.os.SystemClock
import com.example.synapse.feature.discovery.*
import com.example.synapse.feature.ondevice.*
import java.security.MessageDigest
import java.time.LocalDate
import java.time.LocalDateTime
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first

internal fun stableDigest(vararg parts: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
    parts.forEach {
        val bytes = it.toByteArray(Charsets.UTF_8)
        digest.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.size).array())
        digest.update(bytes)
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

private val cancellation = Regex("""(?:취소(?:하자|할게|해요|합시다|됐어|되었|됐습니다|되었습니다)|만나지\s*말자|안\s*만나기로)""")
internal fun mentionsCancellation(text: String): Boolean = cancellation.containsMatchIn(text)

internal object CaptureAnalyzer {
    private data class Window(val room: String, val messages: List<CapturedLine>, val hash: String,
                              val observed: Int, val run: UUID, val adminReview: Boolean, val trigger: String,
                              val listeners: MutableList<(Boolean) -> Unit> = mutableListOf()) {
        fun finish(success: Boolean) {
            val pending = listeners.toList()
            listeners.clear()
            pending.forEach { listener -> runCatching { listener(success) } }
        }
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val queue = ArrayDeque<Window>()
    private val state = MutableStateFlow("수집 대기")
    val status = state.asStateFlow()
    private var worker: Job? = null
    private var currentWindow: Window? = null
    private var traceContext: Context? = null
    private var generation = 0L
    private var activeAccount: String? = null

    @Synchronized fun stop() {
        val context = traceContext
        val account = activeAccount
        if (context != null && account != null) {
            for (window in listOfNotNull(currentWindow) + queue) {
                window.finish(false)
                DeviceTraces.record(context, account, window.run, "interrupted", window.observed)
                AdminCaptureLog.stage(context, account, window.run, window.room, "interrupted")
            }
        }
        traceContext = null
        generation++
        queue.clear()
        worker?.cancel()
        worker = null
        currentWindow = null
        activeAccount = null
        state.value = "수집 중지"
    }

    @Synchronized fun submit(
        context: Context, accountKey: String, room: String, messages: List<CapturedLine>,
        trigger: String = "ROOM_EXIT", onProcessed: ((Boolean) -> Unit)? = null,
    ) {
        if (messages.size > 40) {
            // Preserve disjoint tails. The last slice includes all remaining rows even if shorter than 40.
            val starts = mutableListOf(0)
            while (starts.last() + 40 < messages.size) starts += starts.last() + 32
            val left = java.util.concurrent.atomic.AtomicInteger(starts.size)
            val failed = java.util.concurrent.atomic.AtomicBoolean(false)
            starts.forEach { start ->
                submit(context, accountKey, room, messages.subList(start, minOf(start + 40, messages.size)), trigger) { ok ->
                    if (!ok) failed.set(true)
                    if (left.decrementAndGet() == 0) onProcessed?.invoke(!failed.get())
                }
            }
            return
        }
        val app = context.applicationContext
        if (!KakaoCapture.isEnabled(app, accountKey) || room.isBlank()) { onProcessed?.invoke(false); return }
        if (activeAccount != accountKey) { stop(); activeAccount = accountKey }
        traceContext = app
        val observed = messages.size
        val run = UUID.randomUUID()
        val lines = messages.filter { it.kind == "TEXT" && it.text.isNotBlank() }
        if (lines.isEmpty()) {
            DeviceTraces.record(app, accountKey, run, "no_messages", observed, input = 0)
            AdminCaptureLog.stage(app, accountKey, run, room, "no_messages")
            onProcessed?.invoke(true)
            return
        }
        // The observation time may be filled by OCR later. Only fields seen by the
        // model change inference; order and the number of repeated messages are preserved.
        val hash = stableDigest(room, *lines.map { stableDigest(it.sender, it.text, it.date) }.toTypedArray())
        val history = app.getSharedPreferences("analysis_windows_" + accountKey, Context.MODE_PRIVATE)
        val adminReview = MobileAdminAccess.allowed(app, accountKey)
        // Ordinary runs have no local diagnostic evidence. When an admin revisits such a
        // window, analyze it once with diagnostics; candidate upserts still use the same IDs.
        val previouslyReviewed = adminReview && adminHistory(app, accountKey).contains(hash)
        if (history.contains(hash) && (!adminReview || previouslyReviewed)) {
            DeviceTraces.record(app, accountKey, run, "already_seen", observed)
            AdminCaptureLog.stage(app, accountKey, run, room, "already_seen")
            onProcessed?.invoke(true)
            return
        }
        val existing = currentWindow?.takeIf { it.hash == hash } ?: queue.firstOrNull { it.hash == hash }
        if (existing != null) {
            onProcessed?.let { existing.listeners += it }
            return
        }
        if (queue.size >= 32) {
            DeviceTraces.record(app, accountKey, run, "queue_full", observed)
            AdminCaptureLog.stage(app, accountKey, run, room, "queue_full")
            state.value = "분석 대기열이 가득 찼습니다. 대기 중인 구간을 다시 시도합니다."
            onProcessed?.invoke(false)
            return
        }
        queue.addLast(Window(room, lines, hash, observed, run, adminReview, trigger).apply {
            onProcessed?.let { listeners += it }
        })
        AdminCaptureLog.stage(app, accountKey, run, room, "queued")
        DeviceTraces.record(app, accountKey, run, "queued", observed)
        if (worker == null) {
            val epoch = generation
            worker = scope.launch { delay(650); drain(app, accountKey, epoch) }
        }
    }

    private fun adminHistory(context: Context, account: String) =
        context.getSharedPreferences("admin_analysis_windows_" + account, Context.MODE_PRIVATE)

    private fun rememberWindow(prefs: android.content.SharedPreferences, hash: String) {
        val edit = prefs.edit().putLong(hash, System.currentTimeMillis())
        if (prefs.all.size >= 512) {
            prefs.all.entries.sortedBy { it.value as? Long ?: 0 }.take(64).forEach { edit.remove(it.key) }
        }
        check(edit.commit()) { "분석 결과의 처리 상태를 저장하지 못했습니다." }
    }

    private suspend fun drain(context: Context, account: String, epoch: Long) {
        while (true) {
            val window = synchronized(this) {
                if (epoch != generation) return
                if (queue.isEmpty()) { worker = null; currentWindow = null; return }
                queue.removeFirst().also { currentWindow = it }
            }
            // An authorized service can restart before the app is opened. Keep this window
            // queued while the installed model is being verified or restored.
            DefaultPhoneModel.prepare(context)
            if (DefaultPhoneModel.state.value != ModelPreparation.Ready) {
                state.value = "기기 AI 준비 대기"
                val preparation = DefaultPhoneModel.state.first {
                    it == ModelPreparation.Ready || it is ModelPreparation.Failed || it is ModelPreparation.DownloadAvailable
                }
                if (preparation != ModelPreparation.Ready) {
                    synchronized(this) {
                        if (epoch != generation) return
                        DeviceTraces.record(context, account, window.run, "model_missing", window.observed)
                        AdminCaptureLog.stage(context, account, window.run, window.room, "model_missing")
                        currentWindow = null
                        window.finish(false)
                        state.value = if (preparation is ModelPreparation.DownloadAvailable) "기본 AI 다운로드 대기" else "기기 AI 준비 실패"
                    }
                    continue
                }
            }
            val session = DeviceAccounts.current(context)
            if (session?.id != account || !KakaoCapture.isEnabled(context, account)) { synchronized(this) { if (generation == epoch) stop() }; return }
            val start = SystemClock.elapsedRealtime()
            val run = window.run
            var failed = false
            var count = 0
            try {
                state.value = "폰에서 대화 분석 중"
                val input = window.messages.map { PhoneMessage(it.id, it.sender, it.sender == "나", it.text,
                    runCatching { LocalDate.parse(it.date) }.getOrNull()) }
                synchronized(this) {
                    if (generation != epoch) return
                    DeviceTraces.record(context, account, run, "analyzing", window.observed, input.size)
                }
                var raw: Int? = null
                var rejected: Int? = null
                val results = PhoneScheduleModel.analyze(context, input, onInputSent = { end ->
                    synchronized(this) {
                        if (epoch == generation && window.adminReview) {
                            AdminCaptureLog.stage(context, account, run, window.room, "analyzing", window.messages.take(end))
                        }
                    }
                }) { rawCount, rejectedCount ->
                    raw = rawCount
                    rejected = rejectedCount
                }
                currentCoroutineContext().ensureActive()
                val added = synchronized(this) {
                    if (epoch != generation) return
                    if (!KakaoCapture.isEnabled(context, account)) { stop(); return }
                    val store = DiscoveryStore(context, account)
                    val evidence = input.associateBy { it.id }
                    val now = LocalDateTime.now()
                    val capturedById = window.messages.associateBy { it.id }
                    val previouslyStored = store.kakaoPcMessages().mapTo(mutableSetOf()) { it.id }
                    val (changeLines, changeCount) = ScheduleRevision.collect(store, window.room, input, window.messages, results, now)
                    val uses = results.flatMap { it.evidenceIds.distinct() }.groupingBy { it }.eachCount()
                    val candidates = results.mapNotNull { found ->
                        val anchors = found.evidenceIds.distinct().mapNotNull { evidence[it] }
                        if (anchors.isEmpty() || found.title.isBlank() || anchors.any { it.id in changeLines }) return@mapNotNull null
                        if (anchors.all { ScheduleRevision.isRevision(it.text) || !hasScheduleTimeCue(it.text) } &&
                            anchors.any { ScheduleRevision.isRevision(it.text) }) return@mapNotNull null
                        // A short acknowledgement may support multiple appointments. Use
                        // only a substantive, unshared appointment line for title-independent matching.
                        val strong = anchors.filter {
                            uses[it.id] == 1 && it.text.length >= 8 && hasScheduleTimeCue(it.text)
                        }.flatMap { ScheduleRevision.sourceAnchors(window.room, it.id, capturedById[it.id]) }
                        val aliases = strong + anchors.map { stableDigest(window.room, it.id, found.title.trim()) }
                        val signature = stableDigest(account, window.room, found.title.trim(), found.date.toString(),
                            found.time.toString(), found.place, if (found.date == null || found.time == null) anchors.first().id else "")
                        val mapped = aliases.mapNotNull(store::lookupEvidence).distinct()
                        if (mapped.size > 1) return@mapNotNull null
                        val key = mapped.singleOrNull() ?: "kakao-device-" + signature
                        aliases.forEach { store.rememberEvidence(it, key) }
                        DiscoveryItem(key, null, window.room + "\n" + anchors.take(4).joinToString("\n") { it.sender + " · " + it.text.take(300) },
                            now, DiscoverySource.KakaoTalk, smsDraft = ExtractedSchedule(found.title.take(255), found.date, found.time, found.place.take(255)))
                    }.distinctBy { it.id }
                    if (results.isEmpty()) {
                        val cancellation = window.messages.indexOfLast { mentionsCancellation(it.text) }
                        if (cancellation > 0) {
                            val earlier = window.messages.take(cancellation).mapNotNull {
                                store.lookupEvidence(stableDigest(window.room, it.id, "grounded"))
                            }.distinct()
                            earlier.singleOrNull()?.let { store.flagCancellation(it, window.messages[cancellation].text) }
                        }
                    }
                    count = candidates.size + changeCount
                    store.upsertDeviceCandidates(candidates)
                    if (candidates.isNotEmpty() && input.any { ScheduleRevision.isRevision(it.text) }) {
                        ScheduleRevision.collect(store, window.room, input, window.messages, results, now)
                    }
                    store.expireUnreviewed(now)
                    val suppressed = store.rejectedIds()
                    val fresh = store.kakaoPcMessages().count { it.id !in previouslyStored && it.id !in suppressed }
                    val history = context.getSharedPreferences("analysis_windows_" + account, Context.MODE_PRIVATE)
                    rememberWindow(history, window.hash)
                    if (window.adminReview && MobileAdminAccess.allowed(context, account)) {
                        AdminCaptureLog.stage(context, account, run, window.room, "completed", raw = raw,
                            rejected = rejected, candidates = count, added = fresh, results = results)
                        rememberWindow(adminHistory(context, account), window.hash)
                    }
                    DeviceTraces.record(context, account, run, "completed", window.observed, input.size,
                        raw, rejected, count, fresh, SystemClock.elapsedRealtime() - start)
                    currentWindow = null
                    window.finish(true)
                    fresh
                }
                if (added > 0 && KakaoCapture.isEnabled(context, account)) {
                    runCatching { com.example.synapse.feature.settings.publishDeviceDiscoveryNotification(context, account, added) }
                }
                synchronized(this) {
                    if (epoch != generation) return
                    state.value = if (count == 0) "분석 완료 · 일정 후보 없음" else "분석 완료 · 후보 ${count}건, 새 후보 ${added}건"
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                if (!currentCoroutineContext().isActive) return
                synchronized(this) {
                    if (generation != epoch) return
                    if (currentWindow?.run == run) {
                        AdminCaptureLog.stage(context, account, run, window.room, "failed")
                        DeviceTraces.record(context, account, run, "failed", window.observed, window.messages.size,
                            elapsedMs = SystemClock.elapsedRealtime() - start)
                        currentWindow = null
                        window.finish(false)
                    }
                }
                failed = true
                state.value = "분석 실패 · " + (failure.message ?: "다시 수집해 주세요.").take(120)
            }
            if (synchronized(this) { epoch == generation } && KakaoCapture.isEnabled(context, account)) {
                DeviceAnalysisLogs.enqueue(context, account, run, if (failed) 0 else count, SystemClock.elapsedRealtime() - start, failed, window.trigger, window.messages.size)
                scope.launch(Dispatchers.IO) { runCatching { DeviceAnalysisLogs.flush(context, account, session.token) } }
            }
        }
    }
}
