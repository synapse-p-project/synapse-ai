package com.example.synapse.feature.capture

/** Only the active session holds raw text. Reopening a room uses its recent in-memory context. */
internal class CaptureWindow {
    private val rooms = object : LinkedHashMap<String, SessionAccumulator>(8, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, SessionAccumulator>?) = size > 8
    }
    private data class Delivery(val lines: List<CapturedLine>, val time: Long)
    // Keep a matched row's public ID when a later OCR pass fills missing metadata.
    // The accumulator preserves its internal ID across moves and sender corrections.
    private val lineIds = mutableMapOf<String, MutableMap<String, String>>()
    private val lastWindow = mutableMapOf<String, Delivery>()

    fun accept(screen: ChatScreen, now: Long, onUnconnected: () -> Unit = {}): List<CapturedLine>? {
        var history = rooms.getOrPut(screen.room) { SessionAccumulator() }
        if (history.messages.size > 160) {
            history = SessionAccumulator()
            rooms[screen.room] = history
            lineIds.remove(screen.room)
        }
        lastWindow.keys.retainAll(rooms.keys)
        lineIds.keys.retainAll(rooms.keys)
        history.accept(screen, now)
        val stored = history.messages
        // Select the visible portion, including preceding context, when reading older pages.
        val visible = screen.messages.groupBy { it.kind to it.body }
        val end = stored.indexOfLast { row -> visible[row.kind to row.text].orEmpty().any {
            (it.sender == row.sender || it.sender == "확인 불가" || row.sender == "확인 불가") &&
            (it.sentDate.isBlank() || row.sentDate.isBlank() || it.sentDate == row.sentDate)
        } }
        if (end < 0) { onUnconnected(); return null }
        val begin = (end - 39).coerceAtLeast(0)
        val slice = stored.subList(begin, end + 1)
        // An unanchored jump is a separate conversation fragment.
        val segmentStart = begin + slice.indexOfLast { MessageFlag.GAP_BEFORE in it.flags }.coerceAtLeast(0)
        val ids = lineIds.getOrPut(screen.room) { mutableMapOf() }
        ids.keys.retainAll(stored.mapTo(mutableSetOf()) { it.id })
        val occurrences = mutableMapOf<List<String>, Int>()
        val lines = stored.take(end + 1).mapIndexedNotNull { index, row ->
            val fields = listOf(screen.room, row.kind, row.sender, row.text, row.sentDate, row.sentAt)
            val ordinal = occurrences.getOrDefault(fields, 0) + 1
            occurrences[fields] = ordinal
            if (index < segmentStart) return@mapIndexedNotNull null
            val id = ids.getOrPut(row.id) {
                var serial = ordinal
                var value = captureFingerprint(*(fields + serial.toString()).toTypedArray())
                while (value in ids.values) {
                    serial++
                    value = captureFingerprint(*(fields + serial.toString()).toTypedArray())
                }
                value
            }
            CapturedLine(id,
                row.sender, row.text, row.sentDate, row.sentAt, row.kind)
        }
        val last = lastWindow[screen.room]
        if (lines.isEmpty() || (last?.lines == lines && now - last.time in 0..15000)) return null
        lastWindow[screen.room] = Delivery(lines, now)
        return lines
    }
}
