package com.example.synapse.feature.ondevice

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.CancellationException

class VerifiedModelFilesTest {
    @get:Rule val dir = TemporaryFolder()
    private val pieces = listOf("012", "345", "678", "9").map { it.toByteArray() }
    private val full = "0123456789".toByteArray()
    private val lengths = pieces.map { it.size.toLong() }
    private val hash = MessageDigest.getInstance("SHA-256").digest(full).joinToString("") { "%02x".format(it) }
    private val files by lazy { VerifiedModelFiles(dir.root, "schedule.gguf", full.size.toLong(), hash) { null } }

    private fun restore(chunks: List<ByteArray> = pieces, active: () -> Unit = {}) =
        files.restore(lengths, { chunks[it].inputStream() }, {}, active)

    @Test fun joinsAllPartsInOrderAndReusesAValidLegacyFile() {
        files.model.writeBytes(full)
        assertTrue(files.reusable {})
        files.model.delete()
        restore()
        assertArrayEquals(full, files.model.readBytes())
        assertTrue(files.reusable {})
    }

    @Test fun sameLengthCorruptionIsRejectedAndCannotActivate() {
        files.model.writeBytes("012345678X".toByteArray())
        assertFalse(files.reusable {})
        assertFalse(files.model.exists())
        val wrong = pieces.toMutableList().apply { set(1, "xxx".toByteArray()) }
        assertThrows(IOException::class.java) { restore(wrong) }
        assertFalse(files.model.exists())
        assertFalse(dir.root.resolve("schedule.gguf.unpack").exists())
    }

    @Test fun enforcesIndividualPartBoundaries() {
        val shifted = listOf("01", "2345", "678", "9").map { it.toByteArray() }
        assertThrows(IOException::class.java) { restore(shifted) }
        assertFalse(files.model.exists())
    }

    @Test fun interruptionLeavesNoPartialActiveFileAndRetrySucceeds() {
        var calls = 0
        assertThrows(CancellationException::class.java) {
            restore { if (++calls == 3) throw CancellationException() }
        }
        assertFalse(files.model.exists())
        assertFalse(dir.root.resolve("schedule.gguf.unpack").exists())
        dir.root.resolve("qwen-import.tmp").writeText("abandoned earlier version")
        files.download.writeText("abandoned download")
        restore()
        assertFalse(dir.root.resolve("qwen-import.tmp").exists())
        assertFalse(files.download.exists())
        assertArrayEquals(full, files.model.readBytes())
    }

    @Test fun requiresVerificationForResumedDataAndRetainsCancelledDownload() {
        files.download.writeBytes(full)
        assertThrows(CancellationException::class.java) {
            files.activateDownload { throw CancellationException() }
        }
        assertTrue(files.download.exists())
        assertFalse(files.model.exists())
        files.download.writeBytes("xxx3456789".toByteArray())
        assertThrows(IOException::class.java) { files.activateDownload {} }
        assertFalse(files.model.exists())
        assertFalse(files.download.exists())
        files.download.writeBytes(full)
        files.activateDownload {}
        assertArrayEquals(full, files.model.readBytes())
        assertFalse(files.download.exists())
    }

    @Test fun changedPrivateFileCannotReuseTheOldHashReceipt() {
        var identity = "first"
        val store = VerifiedModelFiles(dir.root, "schedule.gguf", 10L, hash) { identity }
        store.model.writeBytes(full)
        assertTrue(store.reusable {})
        // An unchanged inode with the same change time avoids reading 2.5 GB on startup.
        assertTrue(store.reusable { fail("unmodified verified file must be reused") })
        identity = "modified"
        store.model.writeBytes("012345678X".toByteArray())
        assertFalse(store.reusable {})
    }

    @Test fun rangeResponseMustMatchTheRequestedOffsetAndPinnedSize() {
        assertEquals(9L, FixedModelDownload.bounds("bytes 3-9/10", 3, 10))
        assertEquals(5L, FixedModelDownload.bounds("bytes 3-5/10", 3, 10))
        for (header in listOf(null, "bytes 0-9/10", "bytes 3-9/11", "bytes 3-10/10", "bytes x-9/10")) {
            assertNull(FixedModelDownload.bounds(header, 3, 10))
        }
    }
}
