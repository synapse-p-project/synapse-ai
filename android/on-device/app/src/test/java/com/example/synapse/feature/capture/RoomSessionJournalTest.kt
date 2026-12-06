package com.example.synapse.feature.capture

import android.database.sqlite.SQLiteDatabase
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 34, 35], manifest = Config.NONE)
class RoomSessionJournalTest {
    private fun row(id: String, date: String = "2026-12-03", time: String = "오후 3:00") =
        CapturedLine(id, "테스트 사용자", "합성 대화 " + id, date, time, ContentKind.TEXT)

    private fun labels(db: SQLiteDatabase, owner: String) =
        db.rawQuery("SELECT trigger FROM segments WHERE account=? ORDER BY id", arrayOf(owner)).use { c ->
            buildList { while (c.moveToNext()) add(c.getString(0)) }
        }

    @Test @Config(qualifiers = "w360dp-h800dp-port")
    fun switchingRoomsAndScreenOffDoNotDoubleDispatch() {
        val dbFile = RoomSessionDatabase(RuntimeEnvironment.getApplication())
        dbFile.use {
            val db = it.writableDatabase
            RoomSessionJournal.saveScreen(db, "a", "방1", listOf(row("1"), row("2")), 1)
            RoomSessionJournal.saveScreen(db, "a", "방1", listOf(row("2"), row("3")), 2)
            RoomSessionJournal.saveScreen(db, "a", "방2", listOf(row("4")), 3)
            RoomSessionJournal.saveScreen(db, "b", "방1", listOf(row("1")), 3)
            RoomSessionJournal.seal(db, "a", "방1", "ROOM_SWITCH")
            RoomSessionJournal.seal(db, "a", "방1", "APP_EXIT")
            RoomSessionJournal.seal(db, "a", "방2", "SCREEN_OFF")
            assertEquals(listOf("ROOM_SWITCH", "SCREEN_OFF"), labels(db, "a"))
            assertEquals(listOf(""), labels(db, "b"))
            RoomSessionJournal.complete(db, "a", "방1", 1, listOf(row("1"), row("2"), row("3")), 4)
            RoomSessionJournal.saveScreen(db, "a", "방1", listOf(row("1"), row("2")), 5)
            assertEquals(2, labels(db, "a").size)
        }
        RoomSessionDatabase(RuntimeEnvironment.getApplication()).use {
            assertEquals(listOf("ROOM_SWITCH", "SCREEN_OFF"), labels(it.readableDatabase, "a"))
            RoomSessionJournal.seal(it.writableDatabase, "b", null, "SESSION_RECOVERY")
            assertEquals(listOf("SESSION_RECOVERY"), labels(it.readableDatabase, "b"))
        }
    }

    @Test @Config(qualifiers = "w840dp-h600dp-land-night")
    fun conflictingOrDisjointPagesStaySeparateAndFutureContextIsExcluded() {
        RoomSessionDatabase(RuntimeEnvironment.getApplication()).use {
            val db = it.writableDatabase
            RoomSessionJournal.saveScreen(db, "synthetic", "방", listOf(row("a"), row("b")), 1)
            RoomSessionJournal.saveScreen(db, "synthetic", "방", listOf(row("b"), row("a")), 2)
            RoomSessionJournal.saveScreen(db, "synthetic", "방", listOf(row("other")), 3)
            assertEquals(3, labels(db, "synthetic").size)
        }
        val later = row("later", "2026-12-04")
        val earlier = row("earlier", "2026-12-03")
        assertEquals(listOf(earlier), priorContext(listOf(later), listOf(earlier)))
        assertEquals(listOf(earlier, later), priorContext(listOf(earlier), listOf(later)))
        assertEquals(listOf(row("unknown", "")), priorContext(listOf(earlier), listOf(row("unknown", ""))))
        assertEquals(listOf(earlier), priorContext(listOf(earlier, later), listOf(earlier)))
        assertNull(mergeRoomWindows(listOf(row("A"), row("B")), listOf(row("B"), row("A"))))
    }
}
