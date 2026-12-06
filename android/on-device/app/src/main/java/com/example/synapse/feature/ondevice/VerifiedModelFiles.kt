package com.example.synapse.feature.ondevice

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/** Single-writer store. Only the verified final file is ever passed to the native engine. */
internal class VerifiedModelFiles(
    directory: File,
    name: String,
    val size: Long,
    private val expectedHash: String,
    private val fingerprint: (File) -> String?,
) {
    val model = File(directory, name)
    val download = File(directory, "$name.download")
    private val staging = File(directory, "$name.unpack")
    private val receipt = File(directory, "$name.verified")

    fun clearInterruptedUnpack() {
        Files.deleteIfExists(staging.toPath())
        Files.deleteIfExists(File(model.parentFile, "qwen-import.tmp").toPath())
    }

    fun reusable(checkActive: () -> Unit): Boolean {
        if (!model.isFile) return false
        if (model.length() == size) {
            val signature = signature()
            if (signature != null && receipt.isFile && receipt.length() < 512 && receipt.readText() == signature) return true
            if (valid(model, checkActive)) {
                markVerified()
                return true
            }
        }
        Files.deleteIfExists(model.toPath())
        Files.deleteIfExists(receipt.toPath())
        return false
    }

    fun requireSpace(remaining: Long) {
        if (model.parentFile!!.usableSpace < remaining + 32_000_000L) {
            throw IOException("기기 저장 공간이 부족합니다. 약 ${"%.2f".format(java.util.Locale.KOREAN, (remaining + 32_000_000L) / 1e9)}GB의 여유 공간을 확보한 뒤 다시 시도해 주세요.")
        }
    }

    fun restore(partSizes: List<Long>, open: (Int) -> InputStream, onProgress: (Long) -> Unit, checkActive: () -> Unit) {
        Files.deleteIfExists(download.toPath())
        clearInterruptedUnpack()
        require(partSizes.sum() == size)
        requireSpace(size)
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(512 * 1024)
        var total = 0L
        try {
            FileOutputStream(staging).use { out ->
                partSizes.forEachIndexed { index, expected ->
                    var count = 0L
                    open(index).use { input ->
                        while (true) {
                            checkActive()
                            val bytes = input.read(buffer)
                            if (bytes < 0) break
                            count += bytes
                            if (count > expected) throw IOException("설치된 AI 데이터 크기가 올바르지 않습니다. 모델 포함 설치본으로 업데이트해 주세요.")
                            out.write(buffer, 0, bytes)
                            digest.update(buffer, 0, bytes)
                            total += bytes
                            onProgress(total)
                        }
                    }
                    if (count != expected) throw IOException("설치된 AI 데이터의 일부가 누락됐습니다. 모델 포함 설치본으로 업데이트해 주세요.")
                }
                out.fd.sync()
            }
            if (digest.hex() != expectedHash) throw IOException("동봉된 AI 데이터가 손상됐습니다. 모델 포함 설치본으로 업데이트해 주세요.")
            checkActive()
            activate(staging)
        } finally {
            Files.deleteIfExists(staging.toPath())
        }
    }

    fun activateDownload(checkActive: () -> Unit) {
        if (!valid(download, checkActive)) {
            Files.deleteIfExists(download.toPath())
            throw IOException("받은 AI 데이터의 검증에 실패했습니다. 다시 받아 주세요.")
        }
        checkActive()
        activate(download)
    }

    private fun valid(file: File, checkActive: () -> Unit): Boolean {
        if (file.length() != size) return false
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(512 * 1024)
        FileInputStream(file).use { input ->
            while (true) {
                checkActive()
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.hex() == expectedHash
    }

    private fun activate(file: File) {
        Files.move(file.toPath(), model.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        markVerified()
    }

    private fun signature() = fingerprint(model)?.let { "$expectedHash:$size:$it" }

    // A torn/missing receipt only costs a re-hash on the next start.
    private fun markVerified() {
        signature()?.let { signature -> runCatching { receipt.writeText(signature) } }
    }

    private fun MessageDigest.hex() = digest().joinToString("") { "%02x".format(it) }
}
