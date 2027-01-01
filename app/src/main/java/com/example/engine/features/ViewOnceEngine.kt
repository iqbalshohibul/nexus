package com.example.engine.features

import android.content.Context
import com.example.data.local.ViewOnceRecordEntity
import com.example.data.model.WibTime
import com.example.data.repository.NexusRepository
import com.example.engine.core.IncomingWaEvent
import com.example.engine.core.WhatsAppBackendClient
import java.io.File

/**
 * ViewOnce Management Engine.
 * Logs ViewOnce events received through the user's own linked session, downloads cached media
 * from the Go backend (`/api/v1/media/{id}` / `/api/v1/viewonce/media/{id}`) into persistent
 * local storage (`filesDir/viewonce_cache`), and coordinates automatic forwarding with WIB timestamps.
 */
class ViewOnceEngine(
    private val context: Context,
    private val repo: NexusRepository,
    private val backend: WhatsAppBackendClient
) {
    private val cacheFolder: File by lazy {
        File(context.filesDir, "viewonce_cache").apply { mkdirs() }
    }

    suspend fun handleViewOnceEvent(event: IncomingWaEvent): String {
        val settings = repo.getSettings()
        if (!settings.botEnabled || !settings.viewOnceEnabled) {
            return "ViewOnce manager nonaktif."
        }
        if (event.messageId.isBlank()) return "Message ID kosong."

        val maxBytes = settings.viewOnceMaxSizeMb.toLong() * 1024L * 1024L
        val tooLarge = event.mediaSizeBytes > maxBytes && event.mediaSizeBytes > 0L
        val isLockedUnavailable = event.messageType.equals("VIEW_ONCE_LOCKED", ignoreCase = true)

        val resolvedMime = event.mimeType.ifBlank {
            when (event.messageType.uppercase()) {
                "VIDEO" -> "video/mp4"
                "AUDIO" -> "audio/ogg; codecs=opus"
                "STICKER" -> "image/webp"
                else -> "image/jpeg"
            }
        }

        // Download actual decrypted media from backend cache whenever available
        var localSavedPath: String? = null
        var resolvedMediaId = event.mediaId
        var actualSize = event.mediaSizeBytes
        if (!isLockedUnavailable && !tooLarge && (event.mediaId.isNotBlank() || event.mediaAvailable)) {
            val ext = extensionForMime(resolvedMime, event.messageType)
            val safeName = event.messageId.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(36)
            val destFile = File(cacheFolder, "vo_${safeName}.$ext")
            val okByMedia = if (event.mediaId.isNotBlank()) backend.downloadCachedMedia(event.mediaId, destFile) else false
            if (okByMedia && destFile.exists() && destFile.length() > 0L) {
                localSavedPath = destFile.absolutePath
                actualSize = destFile.length()
            } else {
                val dl = backend.downloadViewOnceById(event.messageId, destFile)
                if (dl.ok && destFile.exists() && destFile.length() > 0L) {
                    localSavedPath = destFile.absolutePath
                    actualSize = destFile.length()
                    if (dl.mediaId.isNotBlank()) resolvedMediaId = dl.mediaId
                } else {
                    destFile.delete()
                }
            }
        }

        val status = when {
            isLockedUnavailable -> "UNAVAILABLE"
            event.alreadyForwarded && (event.mediaAvailable || localSavedPath != null) -> "FORWARDED"
            localSavedPath != null -> "SAVED"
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
        val wibTime = WibTime.formatDateTime(event.timestamp)
        val rawSender = event.senderName.ifBlank { "Pengirim" }
        val labeledSender = if (rawSender.contains(sourceLabel)) rawSender else "$rawSender [$sourceLabel]"
        val note = when {
            isLockedUnavailable -> "[$sourceLabel • $wibTime] ${event.reason.ifBlank { "Diblokir server WA (<unavailable type='view_once'/>)." }}"
            event.alreadyForwarded && localSavedPath != null ->
                "[$sourceLabel • $wibTime] Media ViewOnce diambil dari cache (${actualSize / 1024} KB) & otomatis dikirim ke $targetDisplay."
            event.alreadyForwarded && event.mediaAvailable ->
                "[$sourceLabel • $wibTime] Media ViewOnce otomatis dikirim ke $targetDisplay."
            localSavedPath != null ->
                "[$sourceLabel • $wibTime] Media ViewOnce berhasil diunduh dari cache backend (${actualSize / 1024} KB)."
            !settings.autoPeekViewOnce -> "[$sourceLabel • $wibTime] Auto-Peek nonaktif; hanya metadata dicatat."
            !event.mediaAvailable -> "[$sourceLabel • $wibTime] ${event.reason.ifBlank { "Konten media tidak tersedia dari protokol/pengirim." }}"
            tooLarge -> "[$sourceLabel • $wibTime] Ukuran melebihi batas ${settings.viewOnceMaxSizeMb} MB."
            !settings.viewOnceSaveMedia -> "[$sourceLabel • $wibTime] Hanya metadata dicatat (penyimpanan media dinonaktifkan)."
            else -> "[$sourceLabel • $wibTime] Auto-Peek aktif; media diproses untuk dikirim ke $targetDisplay."
        }

        val expiresAt = System.currentTimeMillis() + settings.viewOnceRetentionDays * 86_400_000L
        repo.saveViewOnceRecord(
            ViewOnceRecordEntity(
                messageId = event.messageId,
                chatJid = event.chatJid,
                senderName = labeledSender,
                mediaType = event.messageType.uppercase(),
                status = status,
                sizeBytes = actualSize,
                localPath = localSavedPath,
                mediaId = resolvedMediaId,
                mimeType = resolvedMime,
                note = note,
                timestamp = event.timestamp,
                expiresAt = expiresAt
            )
        )

        repo.log(
            if (isLockedUnavailable) "WARN" else "INFO",
            "ViewOnce",
            "Event ${event.messageType} dicatat ($status, local=${localSavedPath != null}, sumber=$sourceLabel, waktu=$wibTime)."
        )

        if (!event.alreadyForwarded && settings.autoPeekViewOnce && settings.viewOnceNotify) {
            val target = when {
                settings.viewOnceTargetJid.equals("chat", ignoreCase = true) && event.chatJid.isNotBlank() -> event.chatJid
                settings.viewOnceTargetJid.isBlank() || settings.viewOnceTargetJid.equals("owner", ignoreCase = true) ->
                    backend.resolveSelfJid().ifBlank { "self" }
                else -> settings.viewOnceTargetJid
            }
            if (localSavedPath != null) {
                val file = File(localSavedPath)
                if (file.exists() && file.length() > 0L) {
                    val sent = backend.sendMediaFile(
                        chatJid = target,
                        file = file,
                        mimeType = resolvedMime,
                        caption = "[VIEWONCE]\nSumber: $sourceLabel\nPengirim: $rawSender\nTipe: ${event.messageType}\nWaktu: $wibTime",
                        fileName = file.name
                    )
                    if (sent.ok) return note
                }
            }
            backend.sendTextMessage(
                target,
                "[VIEWONCE]\nSumber: $sourceLabel\nPengirim: $rawSender\nTipe: ${event.messageType}\nWaktu: $wibTime\nStatus: $status\n$note"
            )
        }
        return note
    }

    suspend fun fetchFromBackendCache(record: ViewOnceRecordEntity): Pair<Boolean, String> {
        val ext = extensionForMime(record.mimeType, record.mediaType)
        val safeName = record.messageId.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(36)
        val destFile = File(cacheFolder, "vo_${safeName}.$ext")

        var resolvedMediaId = record.mediaId
        var resolvedMime = record.mimeType.ifBlank { defaultMime(record.mediaType) }
        var downloaded = false

        if (record.mediaId.isNotBlank()) {
            downloaded = backend.downloadCachedMedia(record.mediaId, destFile)
        }
        if (!downloaded) {
            val dl = backend.downloadViewOnceById(record.messageId, destFile)
            downloaded = dl.ok
            if (dl.mediaId.isNotBlank()) resolvedMediaId = dl.mediaId
            if (dl.mimeType.isNotBlank()) resolvedMime = dl.mimeType
        }

        if (!downloaded || !destFile.exists() || destFile.length() == 0L) {
            destFile.delete()
            return false to "Media ViewOnce belum tersedia di cache backend (mungkin terkunci server WA atau sudah kedaluwarsa)."
        }

        val updated = record.copy(
            status = if (record.status == "FORWARDED") "FORWARDED" else "SAVED",
            sizeBytes = destFile.length(),
            localPath = destFile.absolutePath,
            mediaId = resolvedMediaId,
            mimeType = resolvedMime
        )
        repo.saveViewOnceRecord(updated)
        return true to "Media ViewOnce diambil dari backend cache (${destFile.length() / 1024} KB)."
    }

    private fun defaultMime(mediaType: String): String = when (mediaType.uppercase()) {
        "VIDEO" -> "video/mp4"
        "AUDIO" -> "audio/ogg; codecs=opus"
        "STICKER" -> "image/webp"
        else -> "image/jpeg"
    }

    private fun extensionForMime(mime: String, mediaType: String): String {
        val m = mime.lowercase()
        return when {
            m.contains("mp4") || mediaType.equals("VIDEO", true) -> "mp4"
            m.contains("ogg") || m.contains("opus") || mediaType.equals("AUDIO", true) -> "ogg"
            m.contains("webp") -> "webp"
            m.contains("png") -> "png"
            else -> "jpg"
        }
    }
}
