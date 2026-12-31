package com.example.engine.features

import com.example.data.local.MessageRecordEntity
import com.example.data.repository.NexusRepository
import com.example.engine.core.IncomingWaEvent
import com.example.engine.core.WhatsAppBackendClient
import kotlinx.coroutines.flow.first

/**
 * Ghost Mode / Anti-Delete Engine.
 * Saves incoming message metadata IMMEDIATELY before any asynchronous media retrieval
 * so rapid revoke events never beat the database insert.
 * Defaults target chat to the linked device's own WhatsApp number (self-chat) when unset.
 */
class AntiDeleteEngine(
    private val repo: NexusRepository,
    private val backend: WhatsAppBackendClient
) {
    /**
     * Records metadata immediately upon event arrival.
     */
    suspend fun captureMessageMetadata(event: IncomingWaEvent): Boolean {
        val settings = repo.getSettings()
        if (!settings.botEnabled || !settings.antiDeleteEnabled) return false
        val isStatus = event.isStatus || event.chatJid == "status@broadcast"
        if (!isStatus && event.isGroup && !settings.antiDeleteGroup) return false
        if (!isStatus && !event.isGroup && !settings.antiDeletePrivate) return false
        if (isFilteredOut(event.chatJid, event.senderJid)) return false
        if (event.messageId.isBlank()) return false

        val sourceLabel = resolveSourceLabel(event)
        val rawSender = event.senderName.ifBlank { "Pengirim" }
        val labeledSender = if (rawSender.contains(sourceLabel)) rawSender else "$rawSender [$sourceLabel]"

        repo.saveMessageRecord(
            MessageRecordEntity(
                messageId = event.messageId,
                chatJid = event.chatJid,
                senderJid = event.senderJid,
                senderName = labeledSender,
                messageType = event.messageType.uppercase(),
                textContent = event.text,
                caption = event.caption,
                quotedText = event.quotedText,
                isGroup = event.isGroup,
                isViewOnce = event.isViewOnce,
                mediaSizeBytes = event.mediaSizeBytes,
                mediaAvailable = event.mediaAvailable && settings.antiDeleteSaveMedia,
                isDeleted = false,
                timestamp = event.timestamp
            )
        )
        return true
    }

    /**
     * Handles a message revoke event and dispatches recovery info (plus media via Go backend)
     * to the configured target chat or the linked device's own WhatsApp number.
     */
    suspend fun handleRevokeEvent(event: IncomingWaEvent): String {
        val settings = repo.getSettings()
        if (!settings.antiDeleteEnabled) return "Anti-Delete nonaktif."

        val messageId = event.messageId
        val deletedAt = System.currentTimeMillis()
        val marked = repo.markMessageDeleted(messageId, deletedAt)
        var original = repo.getMessageById(messageId)
        val sourceLabel = resolveSourceLabel(event)

        // Fallback to enriched persistent SQLite cache payload emitted by Go backend
        if (original == null && (event.text.isNotBlank() || event.caption.isNotBlank() || event.mediaAvailable)) {
            val rawSender = event.senderName.ifBlank { "Pengirim" }
            val labeledSender = if (rawSender.contains(sourceLabel)) rawSender else "$rawSender [$sourceLabel]"
            val origTs = if (event.originalTimestamp > 0L) event.originalTimestamp else event.timestamp
            val fallback = MessageRecordEntity(
                messageId = messageId,
                chatJid = event.chatJid,
                senderJid = event.senderJid,
                senderName = labeledSender,
                messageType = event.messageType.ifBlank { "TEXT" }.uppercase(),
                textContent = event.text,
                caption = event.caption,
                isGroup = event.isGroup,
                mediaSizeBytes = event.mediaSizeBytes,
                mediaAvailable = event.mediaAvailable,
                isDeleted = true,
                deletedAt = deletedAt,
                timestamp = origTs
            )
            repo.saveMessageRecord(fallback)
            original = fallback
        }

        if (original == null) {
            repo.log("WARN", "AntiDelete", "Pesan revoke diterima tetapi metadata belum tercatat ($messageId, sumber=$sourceLabel).")
            return "Metadata pesan asli tidak tersedia sebelum penghapusan."
        }
        if (!marked) {
            repo.markMessageDeleted(messageId, deletedAt)
        }

        val timeFmt = java.text.SimpleDateFormat("dd MMM HH:mm", java.util.Locale.getDefault())
        val clockFmt = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
        val sentStr = timeFmt.format(java.util.Date(original.timestamp))
        val delStr = clockFmt.format(java.util.Date(deletedAt))

        val summary = buildString {
            append("[ANTI-DELETE]\n")
            append("Sumber: $sourceLabel\n")
            append("Dari: ${original.senderName}\n")
            append("Tipe: ${original.messageType}\n")
            append("Dikirim: $sentStr | Dihapus: $delStr\n")
            if (original.textContent.isNotBlank()) {
                append("Pesan: ${original.textContent}\n")
            }
            if (original.caption.isNotBlank()) {
                append("Caption: ${original.caption}\n")
            }
            if (original.quotedText.isNotBlank()) {
                append("Kutipan: ${original.quotedText}\n")
            }
            if (original.messageType != "TEXT" && !original.mediaAvailable && !event.mediaAvailable) {
                append("Status media: Tidak tersedia / sudah tidak dapat diambil.\n")
            }
        }.trim()

        repo.log("INFO", "AntiDelete", "Pesan ${original.messageType} terhapus dicatat (${original.senderName}, sumber=$sourceLabel, forwarded=${event.alreadyForwarded}).")

        // Avoid double-sending when the Go backend already forwarded text + cached media
        if (!event.alreadyForwarded) {
            val target = settings.antiDeleteTargetJid.ifBlank { backend.resolveSelfJid().ifBlank { "self" } }
            backend.sendTextMessage(target, summary)
        }
        return summary
    }

    private fun resolveSourceLabel(event: IncomingWaEvent): String {
        if (event.sourceLabel.isNotBlank()) return event.sourceLabel
        return when {
            event.isStatus || event.chatJid == "status@broadcast" -> "Status WA (Story)"
            event.isGroup || event.chatJid.endsWith("@g.us") -> "Grup WhatsApp"
            else -> "Chat Pribadi"
        }
    }

    private suspend fun isFilteredOut(chatJid: String, senderJid: String): Boolean {
        val filters = repo.antiDeleteFiltersFlow.first()
        if (filters.isEmpty()) return false
        val ignoreMatch = filters.any { it.filterMode == "IGNORE" && (it.jid == chatJid || it.jid == senderJid) }
        if (ignoreMatch) return true
        val allowList = filters.filter { it.filterMode == "ALLOW" }
        if (allowList.isNotEmpty()) {
            return allowList.none { it.jid == chatJid || it.jid == senderJid }
        }
        return false
    }
}
