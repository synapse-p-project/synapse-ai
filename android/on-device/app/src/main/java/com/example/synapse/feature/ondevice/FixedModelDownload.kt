package com.example.synapse.feature.ondevice

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.io.FileOutputStream
import java.io.IOException
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/** User-initiated fallback for a standalone base APK. A complete installation only reads its assets. */
internal object FixedModelDownload {
    private const val artifact =
        "https://huggingface.co/Qwen/Qwen3-4B-GGUF/resolve/bc640142c66e1fdd12af0bd68f40445458f3869b/Qwen3-4B-Q4_K_M.gguf"

    private fun eligible(cm: ConnectivityManager, network: Network?): Boolean {
        val caps = network?.let(cm::getNetworkCapabilities) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    fun receive(context: Context, files: VerifiedModelFiles, progress: (Long) -> Unit, checkActive: () -> Unit) {
        val partial = files.download
        if (partial.length() > files.size) java.nio.file.Files.delete(partial.toPath())
        var offset = partial.length()
        if (offset == files.size) return
        files.requireSpace(files.size - offset)
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val network = cm?.activeNetwork
        if (cm == null || network == null || !eligible(cm, network)) {
            throw IOException("요금이 부과되지 않는 Wi-Fi 등에 연결한 뒤 다시 눌러 주세요.")
        }
        progress(offset)
        while (offset < files.size) {
            checkActive()
            if (!eligible(cm, network)) throw IOException("다운로드할 때 사용하던 무제한 네트워크 연결이 끊겼습니다. Wi-Fi에 연결하고 이어받아 주세요.")
            val conn = open(network, offset)
            try {
                val endExclusive: Long
                val append: Boolean
                when (conn.responseCode) {
                    200 -> {
                        append = false
                        offset = 0
                        endExclusive = files.size
                    }
                    206 -> {
                        val range = bounds(conn.getHeaderField("Content-Range"), offset, files.size)
                            ?: throw IOException("모델 서버에서 이어받기 위치를 확인할 수 없습니다. 잠시 후 다시 시도해 주세요.")
                        append = offset > 0
                        endExclusive = range + 1
                    }
                    else -> throw IOException("모델 서버에 연결할 수 없습니다. 잠시 후 다시 시도해 주세요.")
                }
                if (conn.contentLengthLong >= 0 && conn.contentLengthLong != endExclusive - offset) {
                    throw IOException("서버에서 받은 AI 데이터 크기가 올바르지 않습니다.")
                }
                val buffer = ByteArray(256 * 1024)
                var lastNetworkCheck = offset
                conn.inputStream.use { input ->
                    FileOutputStream(partial, append).use { output ->
                        while (offset < endExclusive) {
                            checkActive()
                            if (offset - lastNetworkCheck >= 2_000_000) {
                                if (!eligible(cm, network)) throw IOException("네트워크가 변경되어 다운로드를 중지했습니다. Wi-Fi에서 이어받아 주세요.")
                                lastNetworkCheck = offset
                            }
                            val count = input.read(buffer, 0, minOf(buffer.size.toLong(), endExclusive - offset).toInt())
                            if (count < 0) throw IOException("AI 다운로드가 중단됐습니다. 연결을 확인하고 이어받아 주세요.")
                            output.write(buffer, 0, count)
                            offset += count
                            progress(offset)
                        }
                        output.fd.sync()
                    }
                }
            } finally {
                conn.disconnect()
            }
        }
    }

    internal fun bounds(value: String?, offset: Long, size: Long): Long? {
        val fields = Regex("bytes (\\d+)-(\\d+)/(\\d+)").matchEntire(value.orEmpty())?.groupValues ?: return null
        val last = fields[2].toLongOrNull() ?: return null
        return last.takeIf { fields[1].toLongOrNull() == offset && fields[3].toLongOrNull() == size && last in offset until size }
    }

    private fun open(network: Network, offset: Long): HttpsURLConnection {
        var url = URL(artifact)
        repeat(6) {
            if (url.protocol != "https") throw IOException("모델 서버의 보안 연결을 확인할 수 없습니다.")
            // Bind each redirect to the same network. Losing Wi-Fi cannot fall back to mobile data.
            val conn = network.openConnection(url) as HttpsURLConnection
            try {
                conn.instanceFollowRedirects = false
                conn.connectTimeout = 15_000
                conn.readTimeout = 15_000
                conn.setRequestProperty("Accept-Encoding", "identity")
                if (offset > 0) conn.setRequestProperty("Range", "bytes=$offset-")
                if (conn.responseCode !in setOf(301, 302, 303, 307, 308)) return conn
                val location = conn.getHeaderField("Location") ?: throw IOException("모델 다운로드 주소를 확인할 수 없습니다.")
                url = URL(url, location)
            } catch (e: Exception) {
                conn.disconnect()
                throw e
            }
            conn.disconnect()
        }
        throw IOException("모델 서버의 응답을 확인할 수 없습니다. 잠시 뒤 다시 시도해 주세요.")
    }
}
