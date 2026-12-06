package com.example.synapse.feature.ondevice

import android.content.Context
import android.content.res.AssetManager
import android.os.Build
import android.system.Os
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileNotFoundException

internal sealed interface ModelPreparation {
    data object Idle : ModelPreparation
    data object Checking : ModelPreparation
    data class Preparing(val percent: Int) : ModelPreparation
    data class DownloadAvailable(val message: String = "") : ModelPreparation
    data class Downloading(val percent: Int) : ModelPreparation
    data object Ready : ModelPreparation
    data class Failed(val message: String) : ModelPreparation
}

internal object DefaultPhoneModel {
    const val name = "qwen3-4b-q4.gguf"
    const val size = 2_497_280_256L
    const val sha256 = "7485fe6f11af29433bc51cab58009521f205840f5b4ae3a32fa7f92e8534fdf5"
    private val partSizes = listOf(650_000_000L, 650_000_000L, 650_000_000L, 547_280_256L)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutableState = MutableStateFlow<ModelPreparation>(ModelPreparation.Idle)
    val state = mutableState.asStateFlow()
    private var downloadJob: Job? = null

    fun file(context: Context) = File(context.noBackupFilesDir, name)

    private fun store(context: Context) = VerifiedModelFiles(context.noBackupFilesDir, name, size, sha256) { file ->
        // API 26 has no nanosecond change time; re-hash once per process there.
        if (Build.VERSION.SDK_INT < 27) null else Os.stat(file.path).let {
            "${it.st_dev}:${it.st_ino}:${it.st_ctim.tv_sec}:${it.st_ctim.tv_nsec}"
        }
    }

    @Synchronized fun prepare(context: Context, retry: Boolean = false) {
        val previous = mutableState.value
        if (previous != ModelPreparation.Idle && !(retry && previous is ModelPreparation.Failed)) return
        val app = context.applicationContext
        mutableState.value = ModelPreparation.Checking
        scope.launch {
            try {
                val process = currentCoroutineContext()
                check(File(app.applicationInfo.nativeLibraryDir, "libsynapse-completion.so").canExecute()) {
                    "이 기기에서 일정 AI를 실행할 수 없습니다. ARM64 설치본을 확인해 주세요."
                }
                val files = store(app)
                files.clearInterruptedUnpack()
                if (files.reusable { process.ensureActive() }) {
                    mutableState.value = ModelPreparation.Ready
                    return@launch
                }
                fun part(i: Int) = app.assets.open("synapse-model/qwen3-4b-q4.part$i", AssetManager.ACCESS_STREAMING)
                val installed = partSizes.indices.count { index ->
                    try {
                        part(index).use { true }
                    } catch (_: FileNotFoundException) {
                        false
                    }
                }
                when (installed) {
                    0 -> mutableState.value = ModelPreparation.DownloadAvailable()
                    partSizes.size -> {
                        mutableState.value = ModelPreparation.Preparing(0)
                        files.restore(partSizes, ::part, progress { ModelPreparation.Preparing(it) }) { process.ensureActive() }
                        mutableState.value = ModelPreparation.Ready
                    }
                    else -> mutableState.value = ModelPreparation.Failed("설치된 AI 데이터 일부가 누락됐습니다. 모델 포함 설치본 전체로 다시 업데이트해 주세요.")
                }
            } catch (e: Exception) {
                mutableState.value = ModelPreparation.Failed(reason(e, "기본 AI를 준비할 수 없습니다. 저장 공간을 확인하고 다시 시도해 주세요."))
            }
        }
    }

    @Synchronized fun download(context: Context) {
        if (mutableState.value !is ModelPreparation.DownloadAvailable) return
        val app = context.applicationContext
        mutableState.value = ModelPreparation.Downloading(0)
        val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                val process = currentCoroutineContext()
                val files = store(app)
                FixedModelDownload.receive(app, files, progress { ModelPreparation.Downloading(it) }) { process.ensureActive() }
                files.activateDownload { process.ensureActive() }
                mutableState.value = ModelPreparation.Ready
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                mutableState.value = ModelPreparation.DownloadAvailable(reason(e, "다운로드가 중단됐습니다. Wi-Fi 연결을 확인하고 다시 시도해 주세요."))
            }
        }
        downloadJob = job
        job.invokeOnCompletion { cause ->
            synchronized(this) {
                if (downloadJob === job) {
                    downloadJob = null
                    if (cause is CancellationException && mutableState.value is ModelPreparation.Downloading) {
                        mutableState.value = ModelPreparation.DownloadAvailable("다운로드를 중지했습니다. 다시 누르면 이어받습니다.")
                    }
                }
            }
        }
        job.start()
    }

    @Synchronized fun cancelDownload() {
        if (mutableState.value is ModelPreparation.Downloading) downloadJob?.cancel()
    }

    suspend fun awaitReady(context: Context) {
        prepare(context)
        val final = state.first { it == ModelPreparation.Ready || it is ModelPreparation.DownloadAvailable || it is ModelPreparation.Failed }
        check(final == ModelPreparation.Ready) {
            (final as? ModelPreparation.Failed)?.message ?: "카카오톡 연결 화면에서 기본 AI를 받아 주세요."
        }
    }

    private fun progress(status: (Int) -> ModelPreparation): (Long) -> Unit {
        var previous = -1
        return { bytes ->
            val percent = ((bytes * 100 / size).coerceIn(0, 99)).toInt()
            if (previous != percent) {
                previous = percent
                mutableState.value = status(percent)
            }
        }
    }

    private fun reason(e: Exception, fallback: String): String {
        // Avoid showing OS paths and time-limited download URLs in the UI.
        return e.message?.takeIf { msg -> msg.any { ch -> ch in '가'..'힣' } } ?: fallback
    }
}
