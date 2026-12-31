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
        if (event.isGroup && !settings.antiDeleteGroup) return false
        if (!event.isGroup && !settings.antiDeletePrivate) return false
        if (isFilteredOut(event.chatJid, event.senderJid)) return false
        if (event.messageId.isBlank()) return false

        repo.saveMessageRecord(
            MessageRecordEntity(
                messageId = event.messageId,
                chatJid = event.chatJid,
                senderJid = event.senderJid,
                senderName = event.senderName.ifBlank { "Pengirim" },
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
     * Handles a message revoke event and dispatches honest recovery info to the configured target chat.
     */
    suspend fun handleRevokeEvent(messageId: String): String {
        val settings = repo.getSettings()
        if (!settings.antiDeleteEnabled) return "Anti-Delete nonaktif."

        val marked = repo.markMessageDeleted(messageId, System.currentTimeMillis())
        val original = repo.getMessageById(messageId)
        if (!marked || original == null) {
            repo.log("WARN", "AntiDelete", "Pesan revoke diterima tetapi metadata belum tercatat.")
            return "Metadata pesan asli tidak tersedia sebelum penghapusan."
        }

        val summary = buildString {
            append("[ANTI-DELETE]\n")
            append("Pengirim: ${original.senderName}\n")
            append("Tipe: ${original.messageType}\n")
            if (original.textContent.isNotBlank()) {
                append("Pesan: ${original.textContent}\n")
            }
            if (original.caption.isNotBlank()) {
                append("Caption: ${original.caption}\n")
            }
            if (original.quotedText.isNotBlank()) {
                append("Kutipan: ${original.quotedText}\n")
            }
            if (original.messageType != "TEXT" && !original.mediaAvailable) {
                append("Status media: Tidak tersedia / sudah tidak dapat diambil.\n")
            }
        }.trim()

        repo.log("INFO", "AntiDelete", "Pesan ${original.messageType} terhapus dicatat (${original.senderName}).")

        val target = settings.antiDeleteTargetJid.ifBlank { original.chatJid }
        if (target.isNotBlank()) {
            backend.sendTextMessage(target, summary)
        }
        return summary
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
