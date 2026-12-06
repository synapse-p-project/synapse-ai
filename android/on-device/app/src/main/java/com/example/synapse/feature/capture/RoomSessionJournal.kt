package com.example.synapse.feature.capture

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.File
import java.time.LocalDate
import java.util.concurrent.Executors
import org.json.JSONArray

private val displayClock = Regex("^(오전|오후) (\\d{1,2}):(\\d{2})$")
internal fun minuteOfDay(value: String): Int {
    val match = displayClock.matchEntire(value) ?: return Int.MAX_VALUE
    val hour = match.groupValues[2].toInt()
    val minute = match.groupValues[3].toInt()
    if (hour !in 1..12 || minute !in 0..59) return Int.MAX_VALUE
    return ((hour % 12) + (if (match.groupValues[1] == "오후") 12 else 0)) * 60 + minute
}

/** Merge only overlapping screen observations that agree about the order of every common row. */
internal fun mergeRoomWindows(older: List<CapturedLine>, newer: List<CapturedLine>): List<CapturedLine>? {
    val oldIds = older.map { it.id }.toSet()
    val newIds = newer.map { it.id }.toSet()
    val anchors = newer.filter { it.id in oldIds }.map { it.id }
    if (anchors.isEmpty() || older.filter { it.id in newIds }.map { it.id } != anchors) return null
    val result = ArrayList<CapturedLine>()
    var i = 0
    var j = 0
    for (anchor in anchors) {
        val oldStart = i
        val newStart = j
        while (older[i].id != anchor) i++
        while (newer[j].id != anchor) j++
        // Independent insertions on both sides of a shared anchor have no known order.
        if (i != oldStart && j != newStart) return null
        result += older.subList(oldStart, i)
        result += newer.subList(newStart, j)
        val previous = older[i++]
        val current = newer[j++]
        result += current.copy(date = current.date.ifBlank { previous.date }, time = current.time.ifBlank { previous.time })
    }
    if (i < older.size && j < newer.size) return null
    result += older.drop(i)
    result += newer.drop(j)
    return result
}

/** Append earlier verified context only in the same room and only when the observations give an order. */
internal fun priorContext(previous: List<CapturedLine>, current: List<CapturedLine>): List<CapturedLine> {
    if (previous.isEmpty() || current.isEmpty()) return current
    val recent = previous.takeLast(10)
    mergeRoomWindows(recent, current)?.let { merged ->
        val end = merged.indexOfFirst { it.id == current.last().id }
        return merged.take(end + 1)
    }
    val last = previous.last()
    val first = current.first()
    val previousDay = runCatching { LocalDate.parse(last.date) }.getOrNull() ?: return current
    val currentDay = runCatching { LocalDate.parse(first.date) }.getOrNull() ?: return current
    val earlier = when {
        previousDay < currentDay -> true
        previousDay == currentDay -> {
            val before = minuteOfDay(last.time)
            val after = minuteOfDay(first.time)
            before != Int.MAX_VALUE && after != Int.MAX_VALUE && before < after
        }
        else -> false
    }
    return if (earlier) recent + current else current
}

internal class RoomSessionDatabase(context: Context) : SQLiteOpenHelper(context,
    File(context.noBackupFilesDir, "analysis-room-sessions.db").absolutePath, null, 1), java.io.Closeable {
    override fun onConfigure(db: SQLiteDatabase) {
        db.rawQuery("PRAGMA secure_delete=ON", null).use { it.moveToFirst() }
    }
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE segments(id INTEGER PRIMARY KEY, account TEXT NOT NULL, room TEXT NOT NULL,
            observed INTEGER NOT NULL, trigger TEXT NOT NULL DEFAULT '', done INTEGER NOT NULL DEFAULT 0, rows_json TEXT NOT NULL)""")
        db.execSQL("CREATE INDEX segments_ready ON segments(account,done,id)")
        db.execSQL("CREATE INDEX segments_room ON segments(account,room,done,id)")
        db.execSQL("""CREATE TABLE analyzed(account TEXT NOT NULL, room TEXT NOT NULL, line TEXT NOT NULL,
            observed INTEGER NOT NULL, PRIMARY KEY(account,room,line))""")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = error("지원하지 않는 문맥 DB 버전")
}

internal object RoomSessionJournal {
    private const val RETENTION = 7 * 24 * 60 * 60 * 1000L
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "sseuk-room-sessions") }
    private var helper: RoomSessionDatabase? = null
    private var cleanedAt = 0L
    private var active: Pair<String, Long>? = null
    private val retryAfter = mutableMapOf<Pair<String, Long>, Long>()
    private fun db(context: Context): SQLiteDatabase {
        val database = helper ?: RoomSessionDatabase(context.applicationContext).also { helper = it }
        val sql = database.writableDatabase
        val now = System.currentTimeMillis()
        if (cleanedAt == 0L || now < cleanedAt || now - cleanedAt > 60 * 60 * 1000) {
            val cutoff = arrayOf((now - RETENTION).toString())
            sql.delete("segments", "observed<?", cutoff)
            sql.delete("analyzed", "observed<?", cutoff)
            cleanedAt = now
        }
        return sql
    }

    private fun pack(rows: List<CapturedLine>) = JSONArray().also { all -> rows.forEach {
        all.put(JSONArray(listOf(it.id, it.sender, it.text, it.date, it.time, it.kind)))
    } }.toString()
    private fun unpack(text: String): List<CapturedLine> {
        val all = JSONArray(text)
        return (0 until all.length()).map { i ->
            val row = all.getJSONArray(i)
            CapturedLine(row.getString(0), row.getString(1), row.getString(2), row.getString(3), row.getString(4), row.getString(5))
        }
    }

    private fun persist(context: Context, account: String, work: (SQLiteDatabase) -> Unit) {
        val app = context.applicationContext
        worker.execute {
            if (!KakaoCapture.isEnabled(app, account)) return@execute
            try { work(db(app)) }
            catch (_: android.database.sqlite.SQLiteException) {
                DeviceTraces.record(app, account, java.util.UUID.randomUUID(), "failed")
            }
        }
    }

    private fun analysisKey(line: CapturedLine) = captureFingerprint(line.id, line.sender, line.date)

    private fun alreadyAnalyzed(sql: SQLiteDatabase, account: String, room: String, rows: List<CapturedLine>): Boolean {
        val keys = rows.map(::analysisKey).distinct()
        if (keys.isEmpty()) return true
        val slots = keys.joinToString(",") { "?" }
        return sql.rawQuery("SELECT COUNT(*) FROM analyzed WHERE account=? AND room=? AND line IN ($slots)",
            (listOf(account, room) + keys).toTypedArray()).use { it.moveToFirst(); it.getInt(0) == keys.size }
    }

    fun observe(context: Context, account: String, room: String, observed: List<CapturedLine>) {
        val rows = observed.filter { it.kind == ContentKind.TEXT && it.text.isNotBlank() }
            .map { it.copy(text = it.text.take(1000)) }
        if (rows.isEmpty()) return
        persist(context, account) { sql -> saveScreen(sql, account, room, rows, System.currentTimeMillis()) }
    }

    internal fun saveScreen(sql: SQLiteDatabase, account: String, room: String, rows: List<CapturedLine>, now: Long) {
        if (rows.isEmpty()) return
        sql.beginTransaction()
        try {
            val pending = sql.rawQuery("SELECT id,rows_json FROM segments WHERE account=? AND room=? AND done=0 AND trigger='' ORDER BY id DESC LIMIT 1",
                arrayOf(account, room)).use { if (it.moveToFirst()) it.getLong(0) to unpack(it.getString(1)) else null }
            val merged = pending?.let { mergeRoomWindows(it.second, rows) }
            if (pending != null && merged != null && merged.size <= 96) {
                if (merged != pending.second) sql.execSQL("UPDATE segments SET rows_json=?,observed=? WHERE id=?",
                    arrayOf<Any>(pack(merged), now, pending.first))
            } else if (!alreadyAnalyzed(sql, account, room, rows)) {
                sql.execSQL("INSERT INTO segments(account,room,observed,rows_json) VALUES(?,?,?,?)",
                    arrayOf<Any>(account, room, now, pack(rows)))
            }
            sql.setTransactionSuccessful()
        } finally { sql.endTransaction() }
    }

    internal fun complete(sql: SQLiteDatabase, account: String, room: String, id: Long, rows: List<CapturedLine>, now: Long) {
        sql.beginTransaction()
        try {
            sql.execSQL("UPDATE segments SET done=1 WHERE account=? AND id=?", arrayOf<Any>(account, id))
            for (row in rows) sql.execSQL("INSERT OR REPLACE INTO analyzed(account,room,line,observed) VALUES(?,?,?,?)",
                arrayOf<Any>(account, room, analysisKey(row), now))
            sql.setTransactionSuccessful()
        } finally { sql.endTransaction() }
    }

    internal fun seal(sql: SQLiteDatabase, account: String, room: String?, reason: String) {
        if (room == null) sql.execSQL("UPDATE segments SET trigger=? WHERE account=? AND trigger='' AND done=0", arrayOf(reason, account))
        else sql.execSQL("UPDATE segments SET trigger=? WHERE account=? AND room=? AND trigger='' AND done=0", arrayOf(reason, account, room))
    }

    fun finish(context: Context, account: String, room: String?, reason: String) {
        val app = context.applicationContext
        persist(app, account) { sql ->
            seal(sql, account, room, reason)
            drain(app, account, sql)
        }
    }

    fun retry(context: Context, account: String) {
        val app = context.applicationContext
        persist(app, account) { sql -> drain(app, account, sql) }
    }

    fun prune(context: Context) { val app = context.applicationContext; worker.execute { runCatching { db(app) } } }

    private data class Work(val id: Long, val room: String, val reason: String, val rows: List<CapturedLine>)
    private fun drain(app: Context, account: String, sql: SQLiteDatabase) {
        if (active != null) return
        val redundant = mutableListOf<Long>()
        val next = sql.rawQuery("SELECT id,room,trigger,rows_json FROM segments WHERE account=? AND trigger<>'' AND done=0 ORDER BY id",
            arrayOf(account)).use { cursor ->
            var found: Work? = null
            while (cursor.moveToNext()) {
                val key = account to cursor.getLong(0)
                if ((retryAfter[key] ?: 0) > android.os.SystemClock.elapsedRealtime()) continue
                val room = cursor.getString(1)
                val rows = unpack(cursor.getString(3))
                if (alreadyAnalyzed(sql, account, room, rows)) {
                    redundant.add(key.second)
                    continue
                }
                found = Work(key.second, room, cursor.getString(2), rows)
                break
            }
            found
        }
        for (id in redundant) sql.delete("segments", "account=? AND id=?", arrayOf(account, id.toString()))
        val job = next ?: return
        val previous = sql.rawQuery("SELECT rows_json FROM segments WHERE account=? AND room=? AND done=1 AND id<? ORDER BY id DESC LIMIT 1",
            arrayOf(account, job.room, job.id.toString())).use { if (it.moveToFirst()) unpack(it.getString(0)) else emptyList() }
        val key = account to job.id
        active = key
        CaptureAnalyzer.submit(app, account, job.room, priorContext(previous, job.rows), job.reason) { success ->
            worker.execute {
                if (active == key) active = null
                if (!KakaoCapture.isEnabled(app, account)) return@execute
                try {
                    if (success) {
                        complete(sql, account, job.room, job.id, job.rows, System.currentTimeMillis())
                        retryAfter.remove(key)
                    } else retryAfter[key] = android.os.SystemClock.elapsedRealtime() + 60_000
                    drain(app, account, sql)
                } catch (_: android.database.sqlite.SQLiteException) {
                    DeviceTraces.record(app, account, java.util.UUID.randomUUID(), "failed")
                }
            }
        }
    }
}
