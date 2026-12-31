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
        val isLockedUnavailable = event.messageType.equals("VIEW_ONCE_LOCKED", ignoreCase = true)
        val status = when {
            isLockedUnavailable -> "UNAVAILABLE"
            event.alreadyForwarded && event.mediaAvailable -> "FORWARDED"
            !settings.autoPeekViewOnce -> "METADATA_ONLY"
            !event.mediaAvailable -> "UNAVAILABLE"
            tooLarge -> "EXPIRED"
            settings.viewOnceSaveMedia -> "AVAILABLE"
            else -> "METADATA_ONLY"
        }
        val targetDisplay = when {
            settings.viewOnceTargetJid.equals("chat", ignoreCase = true) -> "Chat Asal (${event.chatJid})"
            settings.viewOnceTargetJid.isBlank() || settings.viewOnceTargetJid.equals("owner", ignoreCase = true) ->
                backend.resolveSelfJid().ifBlank { "WA Tertaut (self)" }
            else -> settings.viewOnceTargetJid
        }
        val sourceLabel = event.sourceLabel.ifBlank {
            when {
                event.isStatus || event.chatJid == "status@broadcast" -> "Status WA (Story)"
                event.isGroup || event.chatJid.endsWith("@g.us") -> "Grup WhatsApp"
                else -> "Chat Pribadi"
            }
        }
        val rawSender = event.senderName.ifBlank { "Pengirim" }
        val labeledSender = if (rawSender.contains(sourceLabel)) rawSender else "$rawSender [$sourceLabel]"
        val note = when {
            isLockedUnavailable -> "[$sourceLabel] ${event.reason.ifBlank { "Diblokir server WA (<unavailable type='view_once'/>)." }}"
            event.alreadyForwarded && event.mediaAvailable ->
                "[$sourceLabel] Media ViewOnce otomatis dikirim ke $targetDisplay."
            !settings.autoPeekViewOnce -> "[$sourceLabel] Auto-Peek nonaktif; hanya metadata dicatat."
            !event.mediaAvailable -> "[$sourceLabel] ${event.reason.ifBlank { "Konten media tidak tersedia dari protokol/pengirim." }}"
            tooLarge -> "[$sourceLabel] Ukuran melebihi batas ${settings.viewOnceMaxSizeMb} MB."
            !settings.viewOnceSaveMedia -> "[$sourceLabel] Hanya metadata dicatat (penyimpanan media dinonaktifkan)."
            else -> "[$sourceLabel] Auto-Peek aktif; media diproses untuk dikirim ke $targetDisplay."
        }

        val expiresAt = System.currentTimeMillis() + settings.viewOnceRetentionDays * 86_400_000L
        repo.saveViewOnceRecord(
            ViewOnceRecordEntity(
                messageId = event.messageId,
                chatJid = event.chatJid,
                senderName = labeledSender,
                mediaType = event.messageType.uppercase(),
                status = status,
                sizeBytes = event.mediaSizeBytes,
                note = note,
                timestamp = event.timestamp,
                expiresAt = expiresAt
            )
        )

        repo.log(
            if (isLockedUnavailable) "WARN" else "INFO",
            "ViewOnce",
            "Event ${event.messageType} dicatat ($status, sumber=$sourceLabel, target=$targetDisplay)."
        )

        if (!event.alreadyForwarded && settings.autoPeekViewOnce && settings.viewOnceNotify) {
            val target = when {
                settings.viewOnceTargetJid.equals("chat", ignoreCase = true) && event.chatJid.isNotBlank() -> event.chatJid
                settings.viewOnceTargetJid.isBlank() || settings.viewOnceTargetJid.equals("owner", ignoreCase = true) ->
                    backend.resolveSelfJid().ifBlank { "self" }
                else -> settings.viewOnceTargetJid
            }
            backend.sendTextMessage(
                target,
                "[VIEWONCE]\nSumber: $sourceLabel\nPengirim: $rawSender\nTipe: ${event.messageType}\nStatus: $status\n$note"
            )
        }
        return note
    }
}
