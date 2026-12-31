package com.example.engine.core

import com.example.data.model.CommandCatalog
import com.example.data.repository.NexusRepository
import com.example.engine.features.*
import com.example.engine.media.StickerEngine
import com.example.security.SlidingWindowRateLimiter
import kotlinx.coroutines.flow.first

data class CommandExecutionResult(
    val handled: Boolean,
    val success: Boolean,
    val command: String,
    val replyText: String,
    val latencyMs: Long = 0L
)

/**
 * Modular Command Router executing real handlers with permission checks,
 * rate limiting, module switch enforcement, error handling, and Room stats logging.
 */
class CommandRouter(
    private val repo: NexusRepository,
    private val dispatcher: EventDispatcher,
    private val backend: WhatsAppBackendClient,
    private val antiDelete: AntiDeleteEngine,
    private val viewOnce: ViewOnceEngine,
    private val stickerEngine: StickerEngine,
    private val downloader: DownloaderEngine,
    private val groupEngine: GroupManagementEngine,
    private val aiEngine: AiEngine
) {
    private var rateLimiter = SlidingWindowRateLimiter(20, 60_000L)
    private var cachedRateLimit = 20

    suspend fun handleIncomingEvent(event: IncomingWaEvent): CommandExecutionResult? {
        dispatcher.recordMessageProcessed()

        when (event.type) {
            "revoke" -> {
                val res = antiDelete.handleRevokeEvent(event.messageId)
                return CommandExecutionResult(true, true, "revoke", res)
            }
            "view_once" -> {
                val res = viewOnce.handleViewOnceEvent(event)
                return CommandExecutionResult(true, true, "view_once", res)
            }
            "message" -> {
                val settings = repo.getSettings()
                if (event.isViewOnce) {
                    val res = viewOnce.handleViewOnceEvent(event)
                    return CommandExecutionResult(true, true, "view_once", res)
                }

                // Record Anti-Delete metadata FIRST so revoke never wins the race
                if (!event.isFromMe) {
                    antiDelete.captureMessageMetadata(event)
                }

                // Check group moderation rules on non-owner messages
                if (!event.isFromMe) {
                    val mod = groupEngine.evaluateMessage(event)
                    if (mod.violated && event.chatJid.isNotBlank()) {
                        backend.sendTextMessage(event.chatJid, "[MODERATION] ${mod.reason}", event.messageId)
                    }
                }

                val content = event.text.ifBlank { event.caption }.trim()
                if (!settings.botEnabled) {
                    return null
                }

                // Honor self-chat / owner command setting and avoid replying to bot's own formatted responses
                if (event.isFromMe) {
                    if (!settings.allowSelfChatCommands) return null
                    if (looksLikeBotReply(content)) return null
                }

                if (!content.startsWith(settings.prefix)) {
                    // Auto-sticker trigger for incoming media when enabled
                    if (settings.stickerEnabled && settings.autoSticker && !event.isFromMe &&
                        event.messageType in setOf("IMAGE", "VIDEO")
                    ) {
                        repo.log("INFO", "StickerEngine", "Auto-Sticker dipicu untuk ${event.messageType} (${event.messageId}).")
                        if (event.chatJid.isNotBlank() && event.chatJid != "local_console") {
                            backend.sendTextMessage(
                                event.chatJid,
                                "Auto-Sticker mendeteksi ${event.messageType}. Gunakan Sticker Lab / ${settings.prefix}s untuk hasil kustom (${settings.stickerMaxFps}fps, Q${settings.stickerWebpQuality}).",
                                event.messageId
                            )
                        }
                        return CommandExecutionResult(true, true, "auto_sticker", "Auto-Sticker dipicu.")
                    }
                    return null
                }
                return routeCommand(event, content)
            }
            else -> return null
        }
    }

    private fun looksLikeBotReply(text: String): Boolean {
        val prefixes = listOf(
            "[ANTI-DELETE]", "[VIEWONCE]", "[MODERATION]",
            "*NEXUS WHATSAPP BOT*", "Pong! Latensi", "Status WA:",
            "Auto-Sticker mendeteksi", "Uptime bot:", "Bot: ON", "Bot: OFF"
        )
        return prefixes.any { text.startsWith(it) }
    }

    suspend fun routeCommand(event: IncomingWaEvent, rawText: String): CommandExecutionResult {
        val start = System.currentTimeMillis()
        val settings = repo.getSettings()
        val withoutPrefix = rawText.removePrefix(settings.prefix).trim()
        val parts = withoutPrefix.split(Regex("\\s+"), limit = 2)
        val trigger = parts.firstOrNull().orEmpty().lowercase()
        val args = parts.getOrElse(1) { "" }.trim()

        val def = CommandCatalog.resolve(trigger)
            ?: return CommandExecutionResult(false, false, trigger, "Command '$trigger' tidak ditemukan. Ketik ${settings.prefix}menu.")

        if (cachedRateLimit != settings.commandRateLimitPerMin) {
            cachedRateLimit = settings.commandRateLimitPerMin
            rateLimiter = SlidingWindowRateLimiter(settings.commandRateLimitPerMin, 60_000L)
        }
        val senderKey = event.senderJid.ifBlank { "local_console" }
        if (!rateLimiter.allow(senderKey)) {
            return recordAndReturn(def.name, def.category, false, start, "Rate limit tercapai (${settings.commandRateLimitPerMin}/menit). Coba lagi sebentar.")
        }

        // Enforce module toggles persisted in SQLite
        val moduleDisabledMsg = when (def.category) {
            "Sticker" -> if (!settings.stickerEnabled) "Fitur Sticker sedang nonaktif di Pengaturan Fitur." else null
            "Anti-Delete" -> if (!settings.antiDeleteEnabled) "Fitur Anti-Delete sedang nonaktif." else null
            "ViewOnce" -> if (!settings.viewOnceEnabled) "Fitur ViewOnce sedang nonaktif." else null
            "Downloader" -> if (!settings.downloaderEnabled) "Fitur Downloader sedang nonaktif." else null
            "Group" -> if (!settings.groupEnabled) "Fitur Manajemen Grup sedang nonaktif." else null
            "AI" -> if (!settings.aiEnabled) "Fitur AI Assistant sedang nonaktif." else null
            else -> null
        }
        if (moduleDisabledMsg != null) {
            return recordAndReturn(def.name, def.category, false, start, moduleDisabledMsg)
        }

        val (ok, reply) = try {
            executeHandler(def.name, args, event, settings)
        } catch (e: Exception) {
            repo.log("ERROR", "CommandRouter", "Error command .${def.name}: ${e.message}")
            false to "Gagal menjalankan .${def.name}: ${e.message}"
        }

        if (ok && event.chatJid.isNotBlank() && event.chatJid != "local_console") {
            backend.sendTextMessage(event.chatJid, reply, event.messageId)
        }
        return recordAndReturn(def.name, def.category, ok, start, reply)
    }

    private suspend fun executeHandler(
        name: String,
        args: String,
        event: IncomingWaEvent,
        settings: com.example.data.model.BotSettings
    ): Pair<Boolean, String> {
        return when (name) {
            "menu", "help" -> {
                val grouped = CommandCatalog.all.groupBy { it.category }
                val text = buildString {
                    append("*NEXUS WHATSAPP BOT*\n")
                    append("Prefix: `${settings.prefix}` | Total: ${CommandCatalog.all.size} command\n\n")
                    grouped.forEach { (cat, cmds) ->
                        append("[$cat]\n")
                        append(cmds.joinToString(", ") { "${settings.prefix}${it.name}" })
                        append("\n\n")
                    }
                }.trim()
                true to text
            }
            "ping" -> {
                val ms = (System.currentTimeMillis() - event.timestamp).coerceAtLeast(1L)
                true to "Pong! Latensi dispatcher: ${ms}ms"
            }
            "alive", "status" -> {
                val t = dispatcher.telemetry.value
                val st = backend.status.value.label
                true to buildString {
                    append("Status WA: $st\n")
                    append("Uptime: ${formatDuration(t.uptimeMs)}\n")
                    append("RAM: ${t.usedRamMb}/${t.maxRamMb} MB\n")
                    append("Worker CMD: ${t.activeCommandWorkers}/${t.commandWorkersTotal} (Q:${t.commandQueueDepth})\n")
                    append("Worker Media: ${t.activeMediaWorkers}/${t.mediaWorkersTotal} (Q:${t.mediaQueueDepth})\n")
                    append("Pesan diproses: ${t.messagesProcessed}")
                }
            }
            "uptime" -> true to "Uptime bot: ${formatDuration(dispatcher.telemetry.value.uptimeMs)}"
            "settings" -> true to buildString {
                append("Bot: ${if (settings.botEnabled) "ON" else "OFF"} | Prefix: ${settings.prefix}\n")
                append("Sticker: ${onOff(settings.stickerEnabled)} (target ${settings.stickerTargetKb}KB)\n")
                append("Anti-Delete: ${onOff(settings.antiDeleteEnabled)}\n")
                append("ViewOnce: ${onOff(settings.viewOnceEnabled)}\n")
                append("Downloader: ${onOff(settings.downloaderEnabled)}\n")
                append("Group Mod: ${onOff(settings.groupEnabled)}\n")
                append("AI: ${onOff(settings.aiEnabled)} (${settings.aiProvider})")
            }
            "owner" -> {
                val owner = settings.ownerNumber.ifBlank { "Belum diatur di Pengaturan Fitur" }
                true to "Owner NEXUS Bot: $owner"
            }
            "lurk", "ghost" -> {
                val count = repo.deletedMessagesCountFlow.first()
                val latest = repo.deletedMessagesFlow.first().firstOrNull()
                if (latest == null) {
                    true to "Belum ada pesan terhapus yang tercatat (total: $count)."
                } else {
                    true to "Total terhapus: $count\nTerakhir: [${latest.messageType}] ${latest.senderName} - ${latest.textContent.ifBlank { latest.caption.ifBlank { "(media)" } }}"
                }
            }
            "peek" -> {
                val count = repo.viewOnceFlow.first().size
                true to "Event ViewOnce tercatat: $count. Konten hanya diproses bila tersedia secara sah."
            }
            "ttp", "attp" -> {
                if (args.isBlank()) return false to "Gunakan: ${settings.prefix}ttp <teks>"
                val res = stickerEngine.createTextSticker(args)
                if (res.success) {
                    true to "Sticker teks dibuat (${res.webpSizeBytes / 1024} KB, ${res.appliedDimension}x${res.appliedDimension} WebP)."
                } else {
                    false to (res.error ?: "Gagal membuat sticker teks.")
                }
            }
            "sticker", "scrop", "circle", "meme", "toimg", "tovideo", "take" -> {
                false to "Untuk memproses media via WhatsApp, pastikan backend Go whatsmeow terhubung (${backend.status.value.label}), atau gunakan Sticker Lab langsung di aplikasi Android."
            }
            "dl", "play", "ytv", "tiktok", "instagram", "facebook", "twitter", "reddit", "pinterest" -> {
                if (args.isBlank()) return false to "Gunakan: ${settings.prefix}$name <url>"
                val outcome = downloader.download(args, audioOnly = name == "play")
                outcome.success to outcome.message
            }
            "ai", "gemini", "chat", "tr" -> {
                val prompt = if (name == "tr") "Terjemahkan teks berikut secara natural: $args" else args
                val res = aiEngine.ask(event.chatJid.ifBlank { "local_console" }, prompt, forceProvider = if (name == "gemini") "GEMINI" else null)
                res.success to res.text
            }
            "resetai" -> {
                aiEngine.resetMemory(event.chatJid.ifBlank { "local_console" })
                true to "Memori percakapan AI di chat ini telah direset."
            }
            "ocr", "tts", "pdf", "qr", "barcode" -> {
                false to "Perintah .$name memerlukan input media/backend aktif atau diproses melalui aplikasi Android NEXUS."
            }
            "group" -> {
                val rule = repo.getGroupRule(event.chatJid)
                if (rule == null) {
                    true to "Belum ada aturan khusus tersimpan untuk grup ini."
                } else {
                    true to "Grup: ${rule.groupName}\nAnti-Link: ${onOff(rule.antiLink)}\nAnti-Spam: ${onOff(rule.antiSpam)}\nWelcome: ${onOff(rule.welcomeEnabled)}"
                }
            }
            "welcome", "goodbye", "antilink", "antispam" -> {
                if (!event.isGroup) return false to "Perintah ini hanya berlaku di dalam grup."
                if (!event.isSenderAdmin) return false to "Hanya Admin Grup yang dapat mengubah aturan grup."
                val enable = args.lowercase().startsWith("on")
                val existing = repo.getGroupRule(event.chatJid) ?: com.example.data.local.GroupRuleEntity(event.chatJid, "Grup WhatsApp")
                val updated = when (name) {
                    "welcome" -> existing.copy(welcomeEnabled = enable)
                    "goodbye" -> existing.copy(goodbyeEnabled = enable)
                    "antilink" -> existing.copy(antiLink = enable)
                    else -> existing.copy(antiSpam = enable)
                }
                groupEngine.upsertRule(updated)
                true to "Aturan $name diatur ke ${onOff(enable)}."
            }
            "tagall", "hidetag", "mute", "unmute", "kick", "add", "promote", "demote", "open", "close", "setname", "setdesc" -> {
                val targets = if (args.isNotBlank() && name in setOf("kick", "add", "promote", "demote", "mute", "unmute")) {
                    args.split(Regex("\\s+")).filter { it.isNotBlank() }
                } else emptyList()
                groupEngine.executeAdminAction(
                    action = name,
                    groupJid = event.chatJid,
                    targets = targets,
                    value = args,
                    isBotAdmin = event.isFromBotAdmin,
                    isCallerAdmin = event.isSenderAdmin
                )
            }
            else -> false to "Handler untuk .$name belum dikonfigurasi."
        }
    }

    private suspend fun recordAndReturn(
        command: String,
        category: String,
        success: Boolean,
        startMs: Long,
        reply: String
    ): CommandExecutionResult {
        val latency = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
        repo.recordCommandStat(command, category, success, latency)
        return CommandExecutionResult(true, success, command, reply, latency)
    }

    private fun onOff(v: Boolean) = if (v) "ON" else "OFF"

    private fun formatDuration(ms: Long): String {
        val totalSec = ms / 1000L
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return if (h > 0) "${h}j ${m}m ${s}d" else "${m}m ${s}d"
    }
}
