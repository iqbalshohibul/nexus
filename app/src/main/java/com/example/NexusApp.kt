package com.example

import android.app.Application
import com.example.data.local.NexusDatabase
import com.example.data.model.ConnectionStatus
import com.example.data.model.EmbeddedProcessStatus
import com.example.data.repository.NexusRepository
import com.example.engine.core.*
import com.example.engine.features.*
import com.example.engine.media.MediaProcessingEngine
import com.example.engine.media.StickerEngine
import com.example.security.SecureKeyStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Manual dependency injection container holding singleton database, security vault,
 * media processor, worker dispatcher, backend client, and feature engines.
 */
class AppContainer(app: Application) {
    val database = NexusDatabase.getInstance(app)
    val secureKeyStore = SecureKeyStore(app)
    val repository = NexusRepository(app, database, secureKeyStore)
    val mediaEngine = MediaProcessingEngine(app)
    val stickerEngine = StickerEngine(mediaEngine, repository)
    val embeddedBackendManager = EmbeddedBackendManager(app, repository)
    val backendClient = WhatsAppBackendClient(repository)
    val dispatcher = EventDispatcher(repository) { mediaEngine.getCacheSizeBytes() }
    val antiDeleteEngine = AntiDeleteEngine(repository, backendClient)
    val viewOnceEngine = ViewOnceEngine(repository, backendClient)
    val downloaderEngine = DownloaderEngine(repository, mediaEngine, backendClient)
    val groupEngine = GroupManagementEngine(repository, backendClient)
    val aiEngine = AiEngine(repository)
    val commandRouter = CommandRouter(
        repo = repository,
        dispatcher = dispatcher,
        backend = backendClient,
        antiDelete = antiDeleteEngine,
        viewOnce = viewOnceEngine,
        stickerEngine = stickerEngine,
        mediaEngine = mediaEngine,
        downloader = downloaderEngine,
        groupEngine = groupEngine,
        aiEngine = aiEngine
    )

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    init {
        appScope.launch {
            val settings = repository.getSettings()
            dispatcher.start(
                commandWorkers = settings.commandWorkers,
                mediaWorkers = settings.mediaWorkers,
                queueCapacity = settings.queueCapacity
            )
            backendClient.restorePersistedState()
            repository.runRetentionCleanup()
            if (settings.backendMode == "EMBEDDED") {
                embeddedBackendManager.start()
            } else {
                // In external mode, opportunistically connect event stream if backend is already up
                launch { backendClient.ensureConnectedAndStreaming() }
            }
            repository.log("INFO", "Core", "NEXUS Bot runtime dimulai (mode=${settings.backendMode}, CMD=${settings.commandWorkers}, Media=${settings.mediaWorkers}).")

            // Auto-connect WebSocket & sync settings as soon as embedded backend reports RUNNING
            launch {
                embeddedBackendManager.status.collect { procStatus ->
                    if (procStatus == EmbeddedProcessStatus.RUNNING) {
                        var connected = backendClient.ensureConnectedAndStreaming()
                        var retries = 0
                        while (!connected && retries < 6) {
                            delay(2_000L)
                            connected = backendClient.ensureConnectedAndStreaming()
                            retries++
                        }
                    }
                }
            }

            // Sync settings automatically whenever WhatsApp backend reports CONNECTED
            launch {
                backendClient.status.collect { st ->
                    if (st == ConnectionStatus.CONNECTED) {
                        backendClient.syncConfigToBackend()
                    }
                }
            }

            // Route real incoming WebSocket events into the bounded EventDispatcher
            backendClient.events.collect { event ->
                val lane = if (event.messageType in setOf("IMAGE", "VIDEO", "AUDIO", "STICKER") || event.type == "view_once") {
                    JobLane.MEDIA
                } else {
                    JobLane.COMMAND
                }
                dispatcher.enqueue(
                    DispatchedJob(
                        dedupKey = event.messageId.takeIf { it.isNotBlank() }?.let { "${event.type}:$it" },
                        lane = lane,
                        jobType = event.type.uppercase(),
                        title = "${event.type} ${event.messageType}",
                        timeoutMs = if (lane == JobLane.MEDIA) 60_000L else 20_000L,
                        maxRetries = if (lane == JobLane.MEDIA) 1 else 0
                    ) {
                        val res = commandRouter.handleIncomingEvent(event)
                        res?.replyText ?: "OK"
                    }
                )
            }
        }
    }
}

class NexusApp : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
    }
}
