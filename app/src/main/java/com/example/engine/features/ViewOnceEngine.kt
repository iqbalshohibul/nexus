package com.example.engine.features

import com.example.data.local.ViewOnceRecordEntity
import com.example.data.repository.NexusRepository
import com.example.engine.core.IncomingWaEvent
import com.example.engine.core.WhatsAppBackendClient

/**
 * ViewOnce Management Engine.
 * Logs ViewOnce events received through the user's own linked session and coordinates
 * automatic media forwarding to the linked device's own WhatsApp number (self-chat)
 * or configured target JID.
 */
class ViewOnceEngine(
    private val repo: NexusRepository,
    private val backend: WhatsAppBackendClient
) {
    suspend fun handleViewOnceEvent(event: IncomingWaEvent): String {
        val settings = repo.getSettings()
        if (!settings.botEnabled || !settings.viewOnceEnabled) {
            return "ViewOnce manager nonaktif."
        }
        if (event.messageId.isBlank()) return "Message ID kosong."

        val maxBytes = settings.viewOnceMaxSizeMb.toLong() * 1024L * 1024L
        val tooLarge = event.mediaSizeBytes > maxBytes && event.mediaSizeBytes > 0L
        val status = when {
            event.alreadyForwarded && event.mediaAvailable -> "FORWARDED"
            !settings.autoPeekViewOnce -> "METADATA_ONLY"
            !event.mediaAvailable -> "UNAVAILABLE"
            tooLarge -> "EXPIRED"
            settings.viewOnceSaveMedia -> "AVAILABLE"
            else -> "METADATA_ONLY"
        }
        val targetDisplay = settings.viewOnceTargetJid.ifBlank {
            backend.resolveSelfJid().ifBlank { "WA Tertaut (self)" }
        }
        val note = when {
            event.alreadyForwarded && event.mediaAvailable ->
                "Media ViewOnce otomatis dikirim ke $targetDisplay."
            !settings.autoPeekViewOnce -> "Auto-Peek nonaktif; hanya metadata dicatat."
            !event.mediaAvailable -> "Konten media tidak tersedia dari protokol/pengirim."
            tooLarge -> "Ukuran melebihi batas ${settings.viewOnceMaxSizeMb} MB."
            !settings.viewOnceSaveMedia -> "Hanya metadata dicatat (penyimpanan media dinonaktifkan)."
            else -> "Auto-Peek aktif; media diproses untuk dikirim ke $targetDisplay."
        }

        val expiresAt = System.currentTimeMillis() + settings.viewOnceRetentionDays * 86_400_000L
        repo.saveViewOnceRecord(
            ViewOnceRecordEntity(
                messageId = event.messageId,
                chatJid = event.chatJid,
                senderName = event.senderName.ifBlank { "Pengirim" },
                mediaType = event.messageType.uppercase(),
                status = status,
                sizeBytes = event.mediaSizeBytes,
                note = note,
                timestamp = event.timestamp,
                expiresAt = expiresAt
            )
        )

        repo.log("INFO", "ViewOnce", "Event ${event.messageType} dicatat ($status, target=$targetDisplay).")

        // Send summary text only if Go backend did not already forward the actual media/summary
        if (!event.alreadyForwarded && settings.autoPeekViewOnce && settings.viewOnceNotify) {
            val target = settings.viewOnceTargetJid.ifBlank { backend.resolveSelfJid().ifBlank { "self" } }
            backend.sendTextMessage(
                target,
                "[VIEWONCE]\nPengirim: ${event.senderName}\nTipe: ${event.messageType}\nStatus: $status\n$note"
            )
        }
        return note
    }
}
