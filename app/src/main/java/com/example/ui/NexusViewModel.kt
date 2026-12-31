package com.example.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.NexusApp
import com.example.data.local.*
import com.example.data.model.*
import com.example.engine.core.IncomingWaEvent
import com.example.security.SecureKeyStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import java.io.File

data class ActionBanner(
    val text: String,
    val isError: Boolean = false
)

class NexusViewModel(app: Application) : AndroidViewModel(app) {
    private val container = (app as NexusApp).container
    private val repo = container.repository
    private val backend = container.backendClient
    private val embedded = container.embeddedBackendManager
    private val dispatcher = container.dispatcher
    private val stickerEngine = container.stickerEngine
    private val mediaEngine = container.mediaEngine
    private val aiEngine = container.aiEngine
    private val downloaderEngine = container.downloaderEngine
    private val commandRouter = container.commandRouter

    val settings: StateFlow<BotSettings> = repo.settingsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), BotSettings())

    val session: StateFlow<WhatsAppSessionEntity> = repo.sessionFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), WhatsAppSessionEntity())

    val connectionStatus: StateFlow<ConnectionStatus> = backend.status
    val pairingCode: StateFlow<String> = backend.pairingCode
    val connectedJid: StateFlow<String> = backend.connectedJid
    val lastConnectionError: StateFlow<String?> = backend.lastError

    val embeddedStatus: StateFlow<EmbeddedProcessStatus> = embedded.status
    val embeddedError: StateFlow<String?> = embedded.lastError
    val embeddedRestartCount: StateFlow<Int> = embedded.restartCount
    fun isEmbeddedBinaryBundled(): Boolean = embedded.isBinaryBundled()

    val telemetry: StateFlow<WorkerTelemetry> = dispatcher.telemetry
    val totalMessagesCount: StateFlow<Int> = repo.totalMessagesCountFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)
    val deletedMessagesCount: StateFlow<Int> = repo.deletedMessagesCountFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)
    val totalCommandSuccess: StateFlow<Long> = repo.totalCommandSuccessFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0L)
    val totalCommandError: StateFlow<Long> = repo.totalCommandErrorFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0L)

    val deletedMessages: StateFlow<List<MessageRecordEntity>> = repo.deletedMessagesFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val antiDeleteFilters: StateFlow<List<AntiDeleteFilterEntity>> = repo.antiDeleteFiltersFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val viewOnceRecords: StateFlow<List<ViewOnceRecordEntity>> = repo.viewOnceFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val commandStats: StateFlow<List<CommandStatEntity>> = repo.commandStatsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val recentJobs: StateFlow<List<JobHistoryEntity>> = repo.recentJobsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val recentLogs: StateFlow<List<ActivityLogEntity>> = repo.recentLogsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val groupRules: StateFlow<List<GroupRuleEntity>> = repo.groupRulesFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _banner = MutableStateFlow<ActionBanner?>(null)
    val banner: StateFlow<ActionBanner?> = _banner.asStateFlow()

    private val _isPairingLoading = MutableStateFlow(false)
    val isPairingLoading: StateFlow<Boolean> = _isPairingLoading.asStateFlow()

    private val _stickerBusy = MutableStateFlow(false)
    val stickerBusy: StateFlow<Boolean> = _stickerBusy.asStateFlow()

    private val _stickerResult = MutableStateFlow<StickerJobResult?>(null)
    val stickerResult: StateFlow<StickerJobResult?> = _stickerResult.asStateFlow()

    private val _aiBusy = MutableStateFlow(false)
    val aiBusy: StateFlow<Boolean> = _aiBusy.asStateFlow()

    private val _aiResponse = MutableStateFlow<String?>(null)
    val aiResponse: StateFlow<String?> = _aiResponse.asStateFlow()

    private val _downloadBusy = MutableStateFlow(false)
    val downloadBusy: StateFlow<Boolean> = _downloadBusy.asStateFlow()

    private val _downloadProgress = MutableStateFlow(0f)
    val downloadProgress: StateFlow<Float> = _downloadProgress.asStateFlow()

    private val _downloadResult = MutableStateFlow<String?>(null)
    val downloadResult: StateFlow<String?> = _downloadResult.asStateFlow()

    private val _consoleOutput = MutableStateFlow<String?>(null)
    val consoleOutput: StateFlow<String?> = _consoleOutput.asStateFlow()

    private val _hasGeminiKey = MutableStateFlow(repo.secureStore.hasSecret(SecureKeyStore.KEY_GEMINI_API))
    val hasGeminiKey: StateFlow<Boolean> = _hasGeminiKey.asStateFlow()

    private val _hasCustomAiKey = MutableStateFlow(repo.secureStore.hasSecret(SecureKeyStore.KEY_CUSTOM_AI_API))
    val hasCustomAiKey: StateFlow<Boolean> = _hasCustomAiKey.asStateFlow()

    private val _hasBackendToken = MutableStateFlow(repo.secureStore.hasSecret(SecureKeyStore.KEY_BACKEND_TOKEN))
    val hasBackendToken: StateFlow<Boolean> = _hasBackendToken.asStateFlow()

    fun dismissBanner() {
        _banner.value = null
    }

    fun updateSetting(key: String, value: Any) {
        viewModelScope.launch {
            repo.updateSetting(key, value.toString())
            // Keep backend synced opportunistically when connected
            if (backend.status.value == ConnectionStatus.CONNECTED) {
                backend.syncConfigToBackend()
            }
        }
    }

    fun setBackendMode(mode: BackendMode) {
        viewModelScope.launch {
            repo.updateSetting("backendMode", mode.name)
            if (mode == BackendMode.EMBEDDED) {
                repo.updateSession(backendUrl = embedded.getLocalBaseUrl())
                embedded.start()
                _banner.value = ActionBanner("Mode Embedded aktif (tanpa Termux).")
            } else {
                embedded.stop()
                _banner.value = ActionBanner("Mode External aktif (Termux / VPS).")
            }
        }
    }

    fun startEmbeddedBackend() {
        embedded.start()
    }

    fun stopEmbeddedBackend() {
        embedded.stop()
        _banner.value = ActionBanner("Embedded backend dihentikan.")
    }

    fun checkBackendHealth(overrideUrl: String? = null) {
        viewModelScope.launch {
            val res = backend.healthCheck(overrideUrl)
            _banner.value = ActionBanner("Health check: ${res.message}", isError = !res.ok)
        }
    }

    fun requestPairing(phone: String, backendUrl: String) {
        viewModelScope.launch {
            _isPairingLoading.value = true
            try {
                val mode = BackendMode.fromRaw(repo.getSettings().backendMode)
                if (mode == BackendMode.EMBEDDED && embedded.status.value == EmbeddedProcessStatus.STOPPED) {
                    embedded.start()
                }
                val res = backend.requestPhonePairing(phone, backendUrl)
                _banner.value = ActionBanner(res.message, isError = !res.ok)
            } finally {
                _isPairingLoading.value = false
            }
        }
    }

    fun disconnect() {
        viewModelScope.launch {
            val res = backend.disconnect()
            if (BackendMode.fromRaw(repo.getSettings().backendMode) == BackendMode.EMBEDDED) {
                embedded.stop()
            }
            _banner.value = ActionBanner(res.message, isError = !res.ok)
        }
    }

    fun reconnect() {
        viewModelScope.launch {
            if (BackendMode.fromRaw(repo.getSettings().backendMode) == BackendMode.EMBEDDED &&
                embedded.status.value != EmbeddedProcessStatus.RUNNING
            ) {
                embedded.start()
            }
            val res = backend.reconnect()
            _banner.value = ActionBanner(res.message, isError = !res.ok)
        }
    }

    fun saveBackendToken(token: String) {
        viewModelScope.launch(Dispatchers.IO) {
            repo.secureStore.putSecret(SecureKeyStore.KEY_BACKEND_TOKEN, token.trim())
            _hasBackendToken.value = repo.secureStore.hasSecret(SecureKeyStore.KEY_BACKEND_TOKEN)
            repo.log("SECURITY", "Vault", "Token backend diperbarui (terenkripsi AES-256-GCM).")
            _banner.value = ActionBanner("Token backend disimpan terenkripsi.")
        }
    }

    fun saveBackendUrl(url: String) {
        viewModelScope.launch {
            repo.updateSession(backendUrl = url.trim())
            _banner.value = ActionBanner("URL backend disimpan.")
        }
    }

    fun saveGeminiKey(key: String) {
        viewModelScope.launch(Dispatchers.IO) {
            repo.secureStore.putSecret(SecureKeyStore.KEY_GEMINI_API, key.trim())
            _hasGeminiKey.value = repo.secureStore.hasSecret(SecureKeyStore.KEY_GEMINI_API)
            repo.log("SECURITY", "Vault", "Gemini API Key diperbarui (terenkripsi).")
            _banner.value = ActionBanner("Gemini API Key disimpan terenkripsi di Keystore.")
        }
    }

    fun saveCustomAiKey(key: String) {
        viewModelScope.launch(Dispatchers.IO) {
            repo.secureStore.putSecret(SecureKeyStore.KEY_CUSTOM_AI_API, key.trim())
            _hasCustomAiKey.value = repo.secureStore.hasSecret(SecureKeyStore.KEY_CUSTOM_AI_API)
            repo.log("SECURITY", "Vault", "Custom AI API Key diperbarui (terenkripsi).")
            _banner.value = ActionBanner("Custom AI API Key disimpan terenkripsi di Keystore.")
        }
    }

    // Real Sticker Lab processing via Android Photo Picker
    fun processImageUriToSticker(uri: Uri, circleCrop: Boolean = false) {
        viewModelScope.launch {
            _stickerBusy.value = true
            _stickerResult.value = null
            var tempInput: File? = null
            try {
                tempInput = mediaEngine.copyUriToTemp(uri, "src_img", "jpg")
                val res = stickerEngine.createStaticSticker(tempInput, circleCrop = circleCrop)
                _stickerResult.value = res
                _banner.value = if (res.success) {
                    ActionBanner("Static WebP siap: ${res.webpSizeBytes / 1024} KB (${res.appliedDimension}x${res.appliedDimension})")
                } else {
                    ActionBanner(res.error ?: "Gagal membuat sticker.", isError = true)
                }
            } catch (e: Exception) {
                _banner.value = ActionBanner("Gagal memproses gambar: ${e.message}", isError = true)
            } finally {
                tempInput?.delete()
                _stickerBusy.value = false
                dispatcher.refreshTelemetry()
            }
        }
    }

    fun processVideoUriToSticker(uri: Uri, mode: String) {
        viewModelScope.launch {
            _stickerBusy.value = true
            _stickerResult.value = null
            var tempInput: File? = null
            try {
                tempInput = mediaEngine.copyUriToTemp(uri, "src_vid", "mp4")
                val res = stickerEngine.createAnimatedStickerFromVideo(tempInput, mode = mode)
                _stickerResult.value = res
                _banner.value = if (res.success) {
                    ActionBanner("Selesai: ${res.webpSizeBytes / 1024} KB, ${res.frameCount} frame @ ${res.appliedFps}fps")
                } else {
                    ActionBanner(res.error ?: "Gagal encoding animated WebP.", isError = true)
                }
            } catch (e: Exception) {
                _banner.value = ActionBanner("Gagal memproses video: ${e.message}", isError = true)
            } finally {
                tempInput?.delete()
                _stickerBusy.value = false
                dispatcher.refreshTelemetry()
            }
        }
    }

    fun generateTextSticker(text: String) {
        viewModelScope.launch {
            _stickerBusy.value = true
            _stickerResult.value = null
            try {
                val res = stickerEngine.createTextSticker(text)
                _stickerResult.value = res
                _banner.value = if (res.success) {
                    ActionBanner("Sticker teks dibuat: ${res.webpSizeBytes / 1024} KB WebP")
                } else {
                    ActionBanner(res.error ?: "Gagal membuat sticker teks.", isError = true)
                }
            } finally {
                _stickerBusy.value = false
                dispatcher.refreshTelemetry()
            }
        }
    }

    fun testAiPrompt(prompt: String) {
        viewModelScope.launch {
            _aiBusy.value = true
            _aiResponse.value = "Menghubungkan ke Gemini..."
            try {
                val res = aiEngine.ask(
                    chatJid = "local_console",
                    userPrompt = prompt,
                    onStreamChunk = { partial ->
                        _aiResponse.value = partial
                    }
                )
                _aiResponse.value = if (res.success) {
                    "[${res.providerUsed} • ${res.modelUsed} • ${res.latencyMs}ms]\n${res.text}"
                } else {
                    "Gagal: ${res.text}"
                }
            } finally {
                _aiBusy.value = false
            }
        }
    }

    fun resetAiMemory() {
        viewModelScope.launch {
            aiEngine.resetMemory("local_console")
            _aiResponse.value = null
            _banner.value = ActionBanner("Memori percakapan AI direset.")
        }
    }

    fun testDownloadUrl(url: String, audioOnly: Boolean = false) {
        viewModelScope.launch {
            _downloadBusy.value = true
            _downloadProgress.value = 0f
            try {
                val out = downloaderEngine.download(url, audioOnly = audioOnly) { progress ->
                    _downloadProgress.value = progress
                }
                _downloadResult.value = "[${out.platform}] ${out.message}"
                _banner.value = ActionBanner(out.message, isError = !out.success)
            } finally {
                _downloadBusy.value = false
                dispatcher.refreshTelemetry()
            }
        }
    }

    fun runConsoleCommand(raw: String) {
        viewModelScope.launch {
            val res = commandRouter.routeCommand(
                IncomingWaEvent(
                    type = "message",
                    messageId = "console_${System.currentTimeMillis()}",
                    chatJid = "local_console",
                    senderJid = "owner_console",
                    senderName = "Owner",
                    text = raw.trim(),
                    isSenderAdmin = true,
                    isFromBotAdmin = false
                ),
                raw.trim()
            )
            _consoleOutput.value = "[.${res.command} • ${res.latencyMs}ms • ${if (res.success) "OK" else "ERR"}]\n${res.replyText}"
        }
    }

    fun addAntiDeleteFilter(jid: String, name: String, mode: String) {
        viewModelScope.launch {
            if (jid.isBlank()) return@launch
            repo.saveAntiDeleteFilter(AntiDeleteFilterEntity(jid.trim(), name.ifBlank { jid.trim() }, mode))
            _banner.value = ActionBanner("Filter Anti-Delete ditambahkan.")
        }
    }

    fun removeAntiDeleteFilter(jid: String) {
        viewModelScope.launch { repo.deleteAntiDeleteFilter(jid) }
    }

    fun clearDeletedMessages() {
        viewModelScope.launch {
            repo.clearDeletedMessages()
            _banner.value = ActionBanner("Riwayat pesan terhapus dibersihkan.")
        }
    }

    fun clearViewOnceRecords() {
        viewModelScope.launch {
            repo.clearViewOnceRecords()
            _banner.value = ActionBanner("Log ViewOnce dibersihkan.")
        }
    }

    fun saveGroupRule(rule: GroupRuleEntity) {
        viewModelScope.launch {
            repo.saveGroupRule(rule)
            _banner.value = ActionBanner("Aturan grup '${rule.groupName}' disimpan.")
        }
    }

    fun deleteGroupRule(groupJid: String) {
        viewModelScope.launch { repo.deleteGroupRule(groupJid) }
    }

    fun clearLogs() {
        viewModelScope.launch {
            repo.clearLogs()
            _banner.value = ActionBanner("Log aktivitas dibersihkan.")
        }
    }

    fun clearJobs() {
        viewModelScope.launch {
            repo.clearJobs()
            _banner.value = ActionBanner("Riwayat pekerjaan dibersihkan.")
        }
    }

    fun cleanupTempCache() {
        viewModelScope.launch(Dispatchers.IO) {
            val count = mediaEngine.cleanupTempFiles(0L)
            val purged = repo.runRetentionCleanup()
            dispatcher.refreshTelemetry()
            repo.log("INFO", "Maintenance", "Cleanup selesai: $count file temp, $purged record kedaluwarsa.")
            _banner.value = ActionBanner("Cleanup: $count file temp & $purged data lama dihapus.")
        }
    }

    fun exportBackup() {
        viewModelScope.launch {
            try {
                val file = repo.exportConfigBackup()
                _banner.value = ActionBanner("Backup tersimpan: ${file.name} (tanpa API key).")
            } catch (e: Exception) {
                _banner.value = ActionBanner("Gagal backup: ${e.message}", isError = true)
            }
        }
    }

    fun resetAllSettings() {
        viewModelScope.launch {
            repo.resetSettingsToDefault()
            _banner.value = ActionBanner("Semua pengaturan direset ke default.")
        }
    }
}
