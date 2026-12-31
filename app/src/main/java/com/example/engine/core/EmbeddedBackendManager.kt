package com.example.engine.core

import android.content.Context
import com.example.data.model.EmbeddedProcessStatus
import com.example.data.repository.NexusRepository
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.TimeUnit

/**
 * Manages the lifecycle of the embedded Go `whatsmeow` backend binary (`libnexusbackend.so`)
 * packaged inside `applicationInfo.nativeLibraryDir` for 100% Standalone Single-APK execution
 * without requiring Termux.
 *
 * When running a preview build where `libnexusbackend.so` is not bundled, reports
 * [EmbeddedProcessStatus.UNAVAILABLE] cleanly so the user can build the full standalone APK
 * via GitHub Actions or switch to External mode (Termux/VPS).
 */
class EmbeddedBackendManager(
    private val context: Context,
    private val repo: NexusRepository
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _status = MutableStateFlow(EmbeddedProcessStatus.STOPPED)
    val status: StateFlow<EmbeddedProcessStatus> = _status.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private val _restartCount = MutableStateFlow(0)
    val restartCount: StateFlow<Int> = _restartCount.asStateFlow()

    @Volatile
    private var process: Process? = null

    @Volatile
    private var shouldRun = false

    private var supervisorJob: Job? = null

    fun resolveBackendBinary(): File {
        val nativeDir = context.applicationInfo.nativeLibraryDir.orEmpty()
        return File(nativeDir, BINARY_NAME)
    }

    fun isBinaryBundled(): Boolean {
        val bin = resolveBackendBinary()
        return bin.exists() && bin.isFile
    }

    fun getLocalBaseUrl(): String = "http://127.0.0.1:$DEFAULT_PORT"

    @Synchronized
    fun start() {
        val bin = resolveBackendBinary()
        if (!bin.exists() || !bin.isFile) {
            shouldRun = false
            _status.value = EmbeddedProcessStatus.UNAVAILABLE
            val msg = "Binary embedded ($BINARY_NAME) belum ada di APK ini. Build melalui GitHub Actions (build-standalone-apk.yml) agar backend Go otomatis dibundel, atau pilih mode External (Termux / VPS)."
            _lastError.value = msg
            scope.launch { repo.log("WARN", "BACKEND", msg) }
            return
        }

        if (shouldRun && process?.isAlive == true) {
            return
        }

        shouldRun = true
        _restartCount.value = 0
        _lastError.value = null
        supervisorJob?.cancel()
        supervisorJob = scope.launch { runSupervisorLoop(bin) }
    }

    @Synchronized
    fun stop() {
        shouldRun = false
        supervisorJob?.cancel()
        supervisorJob = null
        terminateCurrentProcess()
        if (_status.value != EmbeddedProcessStatus.UNAVAILABLE) {
            _status.value = EmbeddedProcessStatus.STOPPED
        }
        scope.launch { repo.log("INFO", "BACKEND", "Embedded backend dihentikan bersih.") }
    }

    fun shutdown() {
        stop()
        scope.cancel()
    }

    private suspend fun runSupervisorLoop(binary: File) {
        var attempt = 0
        while (shouldRun && currentCoroutineContext().isActive) {
            _status.value = EmbeddedProcessStatus.STARTING
            val dbFile = File(context.filesDir, "nexus_wa.db")
            val tempDir = File(context.cacheDir, "nexus_media_tmp").apply { mkdirs() }
            val authToken = repo.secureStore.getOrCreateBackendAuthToken()
            val optionalFfmpeg = detectOptionalFfmpegPath()

            val startedAt = System.currentTimeMillis()
            try {
                if (!binary.canExecute()) {
                    binary.setExecutable(true, true)
                }

                val pb = ProcessBuilder(binary.absolutePath)
                    .directory(context.filesDir)
                    .redirectErrorStream(false)

                val env = pb.environment()
                env["PORT"] = DEFAULT_PORT.toString()
                env["NEXUS_BIND_ADDR"] = "127.0.0.1:$DEFAULT_PORT"
                env["DB_PATH"] = dbFile.absolutePath
                env["TEMP_DIR"] = tempDir.absolutePath
                env["AUTH_TOKEN"] = authToken
                env["HOME"] = context.filesDir.absolutePath
                env["TMPDIR"] = tempDir.absolutePath
                if (optionalFfmpeg != null) {
                    env["FFMPEG_PATH"] = optionalFfmpeg
                }

                repo.log("INFO", "BACKEND", "Menjalankan embedded backend ${binary.name} di 127.0.0.1:$DEFAULT_PORT")
                val proc = pb.start()
                process = proc

                val stdoutJob = scope.launch { pipeStream(proc.inputStream, isStderr = false) }
                val stderrJob = scope.launch { pipeStream(proc.errorStream, isStderr = true) }

                // Wait briefly for loopback port to open before reporting RUNNING
                val ready = waitForPortReady(DEFAULT_PORT, timeoutMs = 6_000L, proc = proc)
                if (ready && proc.isAlive) {
                    _status.value = EmbeddedProcessStatus.RUNNING
                    _lastError.value = null
                    repo.log("INFO", "BACKEND", "Embedded backend siap melayani HTTP/WS di 127.0.0.1:$DEFAULT_PORT.")
                }

                val exitCode = proc.waitFor()
                stdoutJob.cancel()
                stderrJob.cancel()
                process = null

                if (!shouldRun) {
                    _status.value = EmbeddedProcessStatus.STOPPED
                    break
                }

                val ranForMs = System.currentTimeMillis() - startedAt
                if (ranForMs > 30_000L) {
                    attempt = 0
                }
                attempt++
                _restartCount.value = attempt

                val errMsg = "Embedded backend berhenti (exit=$exitCode)."
                _lastError.value = errMsg
                repo.log("WARN", "BACKEND", errMsg)

                if (attempt > MAX_AUTO_RESTARTS) {
                    _status.value = EmbeddedProcessStatus.ERROR
                    _lastError.value = "$errMsg Batas auto-restart ($MAX_AUTO_RESTARTS) tercapai."
                    repo.log("ERROR", "BACKEND", "Batas auto-restart tercapai; hentikan restart otomatis.")
                    shouldRun = false
                    break
                }

                val backoffMs = (2_000L * (1L shl (attempt - 1))).coerceAtMost(30_000L)
                _status.value = EmbeddedProcessStatus.STARTING
                repo.log("INFO", "BACKEND", "Auto-restart embedded backend #$attempt dalam ${backoffMs / 1000}s...")
                delay(backoffMs)
            } catch (ce: CancellationException) {
                terminateCurrentProcess()
                throw ce
            } catch (e: Exception) {
                terminateCurrentProcess()
                if (!shouldRun) break
                attempt++
                _restartCount.value = attempt
                val errMsg = "Gagal menjalankan $BINARY_NAME: ${e.javaClass.simpleName}: ${e.message}"
                _lastError.value = errMsg
                _status.value = EmbeddedProcessStatus.ERROR
                repo.log("ERROR", "BACKEND", errMsg)
                if (attempt > MAX_AUTO_RESTARTS) {
                    shouldRun = false
                    break
                }
                val backoffMs = (2_000L * (1L shl (attempt - 1))).coerceAtMost(30_000L)
                delay(backoffMs)
            }
        }
    }

    private suspend fun pipeStream(stream: java.io.InputStream, isStderr: Boolean) {
        try {
            BufferedReader(InputStreamReader(stream)).use { reader ->
                while (currentCoroutineContext().isActive) {
                    val line = reader.readLine() ?: break
                    val trimmed = line.trim()
                    if (trimmed.isEmpty()) continue
                    val level = classifyLogLevel(trimmed, isStderr)
                    repo.log(level, "BACKEND", trimmed)
                }
            }
        } catch (_: Exception) {
            // Stream closed on process termination
        }
    }

    private fun classifyLogLevel(line: String, isStderr: Boolean): String {
        val upper = line.uppercase()
        return when {
            upper.contains("FATAL") || upper.contains("PANIC") || upper.contains("ERROR") -> "ERROR"
            upper.contains("WARN") -> "WARN"
            isStderr && upper.contains("FAIL") -> "ERROR"
            else -> "INFO"
        }
    }

    private suspend fun waitForPortReady(port: Int, timeoutMs: Long, proc: Process): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline && proc.isAlive && shouldRun) {
            try {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress("127.0.0.1", port), 250)
                    return true
                }
            } catch (_: Exception) {
                delay(200L)
            }
        }
        return false
    }

    private fun detectOptionalFfmpegPath(): String? {
        val candidates = listOf(
            File(context.applicationInfo.nativeLibraryDir, "libffmpeg.so"),
            File(context.filesDir, "bin/ffmpeg")
        )
        return candidates.firstOrNull { it.exists() && it.canExecute() }?.absolutePath
    }

    private fun terminateCurrentProcess() {
        val proc = process ?: return
        process = null
        try {
            proc.destroy()
            if (!proc.waitFor(2, TimeUnit.SECONDS)) {
                proc.destroyForcibly()
            }
        } catch (_: Exception) {
            try {
                proc.destroyForcibly()
            } catch (_: Exception) {
            }
        }
    }

    companion object {
        const val BINARY_NAME = "libnexusbackend.so"
        const val DEFAULT_PORT = 8765
        private const val MAX_AUTO_RESTARTS = 5
    }
}
