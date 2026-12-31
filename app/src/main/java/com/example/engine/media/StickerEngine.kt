package com.example.engine.media

import android.graphics.Color
import com.example.data.model.StickerJobResult
import com.example.data.repository.NexusRepository
import java.io.File

/**
 * Priority Sticker Engine implementing:
 * - Static WebP stickers (1:1 crop, circle, transparent, <=100KB optimization)
 * - Animated Video -> WebP stickers with Adaptive FPS Controller & Options Matrix
 * - Native WhatsApp Sound Stickers (`oktanon/stickers-audio`: WebP WA EXIF `sound-sha256` + RFC 7845 Ogg/Opus)
 * - Supporting custom external audio files attached to static photos or videos (up to 60s)
 * - Text/meme stickers (.ttp / .meme) and WebP -> PNG conversion (.toimg)
 */
class StickerEngine(
    private val media: MediaProcessingEngine,
    private val repo: NexusRepository
) {

    suspend fun createStaticSticker(
        imageFile: File,
        circleCrop: Boolean = false,
        centerCrop: Boolean = true,
        targetMaxKb: Int = 100,
        customAudioFile: File? = null,
        emoji: String = "🔊"
    ): StickerJobResult {
        val outFile = media.createTempFile("static_stk", "webp")
        return try {
            val settings = repo.getSettings()
            val decoded = media.decodeBitmapSafe(imageFile, maxDim = 1024)
            val cropped = media.cropAndScaleSticker(decoded, 512, circleCrop = circleCrop, centerCrop = centerCrop)
            if (decoded !== cropped) decoded.recycle()

            var quality = 85
            var bytes = media.encodeBitmapToWebpBytes(cropped, quality = quality, lossless = false)
            val maxBytes = targetMaxKb.coerceIn(40, 500) * 1024
            while (bytes.size > maxBytes && quality > 30) {
                quality -= 10
                bytes = media.encodeBitmapToWebpBytes(cropped, quality = quality, lossless = false)
            }
            cropped.recycle()
            outFile.writeBytes(bytes)

            var extractedAudio: MediaProcessingEngine.ExtractedAudio? = null
            var soundSha256: String? = null
            var warning: String? = null
            if (customAudioFile != null && customAudioFile.exists()) {
                val maxAudioMs = settings.stickerMaxDurationSec.coerceIn(2, 60) * 1000L
                extractedAudio = media.extractAudioTrack(customAudioFile, maxDurationMs = maxAudioMs)
                if (extractedAudio != null && extractedAudio.isOggOpus) {
                    soundSha256 = AnimatedWebpEncoder.computeSha256Base64(extractedAudio.file.readBytes())
                } else if (extractedAudio == null) {
                    warning = "File audio tambahan tidak dapat di-decode; dikirim sebagai stiker biasa."
                }
            }

            AnimatedWebpEncoder.injectWhatsAppExif(
                webpFile = outFile,
                packId = "nexus-${settings.stickerPackName.lowercase().replace(Regex("[^a-z0-9]"), "")}",
                packName = settings.stickerPackName,
                publisher = settings.stickerAuthor,
                emojis = listOf(emoji.ifBlank { "🔊" }),
                soundSha256Base64 = soundSha256,
                fallbackWidth = 512,
                fallbackHeight = 512
            )

            val check = AnimatedWebpEncoder.validateWebpFile(outFile)
            StickerJobResult(
                success = check.isValid,
                webpPath = outFile.absolutePath,
                webpSizeBytes = outFile.length(),
                audioPath = extractedAudio?.file?.absolutePath,
                audioMimeType = extractedAudio?.mimeType,
                audioSizeBytes = extractedAudio?.sizeBytes ?: 0L,
                audioDurationSec = extractedAudio?.durationSeconds ?: 0,
                soundSha256 = soundSha256,
                emoji = emoji.ifBlank { "🔊" },
                isPtt = extractedAudio?.isPtt ?: false,
                frameCount = 1,
                appliedFps = 1,
                appliedDimension = 512,
                appliedQuality = quality,
                isAnimated = false,
                hasAudio = extractedAudio != null,
                validWebpHeader = check.isValid,
                warning = warning,
                error = if (check.isValid) null else check.reason
            )
        } catch (e: Exception) {
            outFile.delete()
            repo.log("ERROR", "StickerEngine", "Static sticker gagal: ${e.message}")
            StickerJobResult(success = false, error = e.message ?: "Gagal membuat static sticker.")
        }
    }

    suspend fun createTextSticker(text: String, textColor: Int = Color.WHITE): StickerJobResult {
        val outFile = media.createTempFile("ttp_stk", "webp")
        return try {
            val settings = repo.getSettings()
            val bmp = media.renderTextSticker(text, size = 512, textColor = textColor)
            val bytes = media.encodeBitmapToWebpBytes(bmp, quality = 90, lossless = true)
            bmp.recycle()
            outFile.writeBytes(bytes)
            AnimatedWebpEncoder.injectWhatsAppExif(
                webpFile = outFile,
                packId = "nexus-ttp",
                packName = settings.stickerPackName,
                publisher = settings.stickerAuthor,
                emojis = listOf("💬"),
                fallbackWidth = 512,
                fallbackHeight = 512
            )
            val check = AnimatedWebpEncoder.validateWebpFile(outFile)
            StickerJobResult(
                success = check.isValid,
                webpPath = outFile.absolutePath,
                webpSizeBytes = outFile.length(),
                frameCount = 1,
                appliedFps = 1,
                appliedDimension = 512,
                appliedQuality = 90,
                isAnimated = false,
                validWebpHeader = check.isValid,
                error = if (check.isValid) null else check.reason
            )
        } catch (e: Exception) {
            outFile.delete()
            StickerJobResult(success = false, error = e.message ?: "Gagal membuat text sticker.")
        }
    }

    suspend fun createMemeSticker(imageFile: File, topText: String, bottomText: String): StickerJobResult {
        val outFile = media.createTempFile("meme_stk", "webp")
        return try {
            val settings = repo.getSettings()
            val decoded = media.decodeBitmapSafe(imageFile, maxDim = 1024)
            val memeBmp = media.renderMemeOverlay(decoded, topText, bottomText)
            if (decoded !== memeBmp) decoded.recycle()
            val bytes = media.encodeBitmapToWebpBytes(memeBmp, quality = 85, lossless = false)
            memeBmp.recycle()
            outFile.writeBytes(bytes)
            AnimatedWebpEncoder.injectWhatsAppExif(
                webpFile = outFile,
                packId = "nexus-meme",
                packName = settings.stickerPackName,
                publisher = settings.stickerAuthor,
                emojis = listOf("😂"),
                fallbackWidth = 512,
                fallbackHeight = 512
            )
            val check = AnimatedWebpEncoder.validateWebpFile(outFile)
            StickerJobResult(
                success = check.isValid,
                webpPath = outFile.absolutePath,
                webpSizeBytes = outFile.length(),
                frameCount = 1,
                appliedFps = 1,
                appliedDimension = 512,
                appliedQuality = 85,
                isAnimated = false,
                validWebpHeader = check.isValid,
                error = if (check.isValid) null else check.reason
            )
        } catch (e: Exception) {
            outFile.delete()
            StickerJobResult(success = false, error = e.message ?: "Gagal membuat meme sticker.")
        }
    }

    /**
     * Converts a video file into an animated WebP sticker (with optional Resolution x FPS preset)
     * and extracts/transcodes Ogg/Opus audio (from [customAudioFile] or [videoFile]) plus
     * `sound-sha256` WA EXIF metadata so it can be sent as a native WhatsApp Sound Sticker.
     */
    suspend fun createAnimatedStickerFromVideo(
        videoFile: File,
        mode: String = "AUTO", // AUTO, MUTE, AUDIO, MP4, SPLIT, QUALITY
        customAudioFile: File? = null,
        overridePreset: AdaptiveFpsController.StickerPresetOption? = null,
        emoji: String = "🔊"
    ): StickerJobResult {
        val settings = repo.getSettings()
        val normalizedMode = mode.uppercase().ifBlank { settings.stickerOutputMode }
        val meta = try {
            media.readVideoMetadata(videoFile)
        } catch (e: Exception) {
            return StickerJobResult(success = false, error = "Gagal membaca metadata video: ${e.message}")
        }

        val wantsMp4 = normalizedMode == "MP4" || normalizedMode == "SPLIT"
        val wantsSticker = normalizedMode != "MP4"
        val hasAnyAudioInput = (customAudioFile != null && customAudioFile.exists()) || meta.hasAudio
        val wantsAudio = hasAnyAudioInput && normalizedMode != "MUTE"
        val maxDurationMs = settings.stickerMaxDurationSec.coerceIn(2, 60) * 1000L

        var mp4File: File? = null
        var extractedAudio: MediaProcessingEngine.ExtractedAudio? = null
        var soundSha256: String? = null
        var warning: String? = null

        if (wantsAudio) {
            val audioSource = customAudioFile?.takeIf { it.exists() } ?: videoFile
            extractedAudio = media.extractAudioTrack(audioSource, maxDurationMs = maxDurationMs)
            if (extractedAudio != null && extractedAudio.isOggOpus) {
                soundSha256 = AnimatedWebpEncoder.computeSha256Base64(extractedAudio.file.readBytes())
            } else if (extractedAudio != null) {
                warning = "Codec audio perangkat tidak mendukung Opus encoder; audio M4A disiapkan sebagai pendamping."
            }
        }

        if (wantsMp4) {
            val candidateMp4 = media.createTempFile("stk_audio", "mp4")
            try {
                mp4File = media.trimAndRemuxMp4WithAudio(
                    inputFile = videoFile,
                    outputFile = candidateMp4,
                    maxDurationMs = maxDurationMs
                )
            } catch (e: Exception) {
                candidateMp4.delete()
                val err = "Output MP4 bersuara gagal dibuat: ${e.message}"
                warning = if (warning == null) err else "$warning | $err"
            }
        }

        if (!wantsSticker) {
            return StickerJobResult(
                success = mp4File != null,
                mp4Path = mp4File?.absolutePath,
                mp4SizeBytes = mp4File?.length() ?: 0L,
                audioPath = extractedAudio?.file?.absolutePath,
                audioMimeType = extractedAudio?.mimeType,
                audioSizeBytes = extractedAudio?.sizeBytes ?: 0L,
                audioDurationSec = extractedAudio?.durationSeconds ?: 0,
                soundSha256 = soundSha256,
                emoji = emoji.ifBlank { "🔊" },
                isPtt = extractedAudio?.isPtt ?: false,
                durationMs = meta.durationMs.coerceAtMost(maxDurationMs),
                hasAudio = hasAnyAudioInput,
                warning = warning,
                error = if (mp4File == null) warning else null
            )
        }

        val highQuality = normalizedMode == "QUALITY"
        var plan = AdaptiveFpsController.createInitialPlan(
            meta = meta,
            targetKb = settings.stickerTargetKb,
            maxKb = settings.stickerMaxKb,
            maxDurationSec = settings.stickerMaxDurationSec,
            maxFps = overridePreset?.fps ?: settings.stickerMaxFps,
            initialQuality = overridePreset?.quality ?: settings.stickerWebpQuality,
            highQualityMode = highQuality
        )
        if (overridePreset != null) {
            val aspect = AdaptiveFpsController.aspectSize(meta.width, meta.height, meta.rotationDegrees, overridePreset.maxDimension)
            plan = plan.copy(
                targetWidth = aspect.first,
                targetHeight = aspect.second,
                targetFps = overridePreset.fps,
                quality = overridePreset.quality
            )
        }

        val outWebp = media.createTempFile("anim_stk", "webp")
        var retried = false
        var lastError: String? = null

        for (pass in 0..1) {
            try {
                val rawTimestamps = AdaptiveFpsController.buildMonotonicTimestampsUs(plan.trimDurationMs, plan.targetFps)
                val maxFramesCap = if (pass == 0) 48 else 28
                val timestamps = downsampleTimestamps(rawTimestamps, maxFramesCap)

                val decodedFrames = media.extractSequentialFramesAsWebp(
                    videoFile = videoFile,
                    timestampsUs = timestamps,
                    targetWidth = plan.targetWidth,
                    targetHeight = plan.targetHeight,
                    quality = plan.quality
                )
                if (decodedFrames.size < 2) {
                    throw IllegalStateException("Frame video tidak cukup (${decodedFrames.size}) untuk animasi.")
                }

                var activeFrames = decodedFrames
                var effectiveFps = ((activeFrames.size * 1000.0) / plan.trimDurationMs.coerceAtLeast(100L)).toInt().coerceAtLeast(1)

                var subAttempt = 0
                var report = AnimatedWebpEncoder.muxAnimatedWebp(
                    frames = activeFrames,
                    canvasWidth = plan.targetWidth,
                    canvasHeight = plan.targetHeight,
                    outputFile = outWebp
                )
                while (report.isValid && report.totalSizeBytes > plan.maxBytes && activeFrames.size > 10 && subAttempt < 4) {
                    subAttempt++
                    retried = true
                    val ratio = plan.maxBytes.toDouble() / report.totalSizeBytes.toDouble()
                    val targetCount = (activeFrames.size * ratio * 0.90).toInt().coerceIn(8, activeFrames.size - 1)
                    activeFrames = subsampleFramesPreservingDuration(activeFrames, targetCount)
                    effectiveFps = ((activeFrames.size * 1000.0) / plan.trimDurationMs.coerceAtLeast(100L)).toInt().coerceAtLeast(1)
                    report = AnimatedWebpEncoder.muxAnimatedWebp(
                        frames = activeFrames,
                        canvasWidth = plan.targetWidth,
                        canvasHeight = plan.targetHeight,
                        outputFile = outWebp
                    )
                }

                if (!report.isValid) {
                    throw IllegalStateException(report.reason)
                }

                if (report.totalSizeBytes <= plan.maxBytes || pass == 1) {
                    // Embed WhatsApp EXIF chunk ("WA") with pack metadata + sound-sha256
                    AnimatedWebpEncoder.injectWhatsAppExif(
                        webpFile = outWebp,
                        packId = "nexus-${settings.stickerPackName.lowercase().replace(Regex("[^a-z0-9]"), "")}",
                        packName = settings.stickerPackName,
                        publisher = settings.stickerAuthor,
                        emojis = listOf(emoji.ifBlank { "🔊" }),
                        soundSha256Base64 = soundSha256,
                        fallbackWidth = plan.targetWidth,
                        fallbackHeight = plan.targetHeight
                    )
                    report = AnimatedWebpEncoder.validateWebpFile(outWebp)

                    repo.log(
                        "INFO",
                        "StickerEngine",
                        "Animated WebP selesai: ${report.totalSizeBytes / 1024}KB, ${report.frameCount}f @ ${effectiveFps}fps, ${plan.targetWidth}x${plan.targetHeight} (ogg=${extractedAudio?.isOggOpus == true})"
                    )
                    if (meta.durationMs > plan.trimDurationMs) {
                        val trimMsg = "Video dipotong ke ${plan.trimDurationMs / 1000}s sesuai batas durasi."
                        warning = if (warning == null) trimMsg else "$warning | $trimMsg"
                    }
                    if (report.totalSizeBytes > plan.maxBytes) {
                        val limitMsg = "Ukuran hasil (${report.totalSizeBytes / 1024}KB) sedikit di atas target ${plan.maxBytes / 1024}KB."
                        warning = if (warning == null) limitMsg else "$warning | $limitMsg"
                    } else if (report.totalSizeBytes > AdaptiveFpsController.HARD_MAX_BYTES) {
                        val compatMsg = "Peringatan kompatibilitas WhatsApp: ukuran WebP > 1 MB mungkin ditolak server stiker."
                        warning = if (warning == null) compatMsg else "$warning | $compatMsg"
                    }
                    return StickerJobResult(
                        success = true,
                        webpPath = outWebp.absolutePath,
                        webpSizeBytes = report.totalSizeBytes,
                        mp4Path = mp4File?.absolutePath,
                        mp4SizeBytes = mp4File?.length() ?: 0L,
                        audioPath = extractedAudio?.file?.absolutePath,
                        audioMimeType = extractedAudio?.mimeType,
                        audioSizeBytes = extractedAudio?.sizeBytes ?: 0L,
                        audioDurationSec = extractedAudio?.durationSeconds ?: 0,
                        soundSha256 = soundSha256,
                        emoji = emoji.ifBlank { "🔊" },
                        isPtt = extractedAudio?.isPtt ?: false,
                        frameCount = report.frameCount,
                        appliedFps = effectiveFps,
                        appliedDimension = maxOf(plan.targetWidth, plan.targetHeight),
                        appliedQuality = plan.quality,
                        durationMs = plan.trimDurationMs,
                        isAnimated = true,
                        hasAudio = hasAnyAudioInput,
                        validWebpHeader = true,
                        retriedWithLighterParams = retried,
                        warning = warning
                    )
                }

                retried = true
                val nextDim = (maxOf(plan.targetWidth, plan.targetHeight) * 2 / 3).coerceIn(220, 320)
                val aspect = AdaptiveFpsController.aspectSize(meta.width, meta.height, meta.rotationDegrees, nextDim)
                plan = plan.copy(
                    targetWidth = aspect.first,
                    targetHeight = aspect.second,
                    quality = (plan.quality - 20).coerceAtLeast(32),
                    targetFps = plan.targetFps.coerceAtMost(8)
                )
            } catch (e: Exception) {
                lastError = e.message
                if (pass == 0 && settings.stickerAutoRetry) {
                    retried = true
                    val aspect = AdaptiveFpsController.aspectSize(meta.width, meta.height, meta.rotationDegrees, 256)
                    plan = plan.copy(targetWidth = aspect.first, targetHeight = aspect.second, quality = 42, targetFps = 6)
                    continue
                }
                break
            }
        }

        outWebp.delete()
        repo.log("ERROR", "StickerEngine", "Animated sticker gagal: $lastError")
        return StickerJobResult(
            success = false,
            mp4Path = mp4File?.absolutePath,
            mp4SizeBytes = mp4File?.length() ?: 0L,
            audioPath = extractedAudio?.file?.absolutePath,
            audioMimeType = extractedAudio?.mimeType,
            audioSizeBytes = extractedAudio?.sizeBytes ?: 0L,
            audioDurationSec = extractedAudio?.durationSeconds ?: 0,
            soundSha256 = soundSha256,
            isPtt = extractedAudio?.isPtt ?: false,
            hasAudio = hasAnyAudioInput,
            retriedWithLighterParams = retried,
            error = lastError ?: "Encoding animated WebP gagal."
        )
    }

    private fun downsampleTimestamps(timestamps: List<Long>, maxCount: Int): List<Long> {
        if (timestamps.size <= maxCount || maxCount < 2) return timestamps
        val step = (timestamps.size - 1).toDouble() / (maxCount - 1).toDouble()
        return (0 until maxCount).map { i -> timestamps[(i * step).toInt().coerceIn(0, timestamps.lastIndex)] }
            .distinct()
    }

    private fun subsampleFramesPreservingDuration(frames: List<WebpFrameChunk>, targetCount: Int): List<WebpFrameChunk> {
        if (frames.size <= targetCount || targetCount < 2) return frames
        val result = mutableListOf<WebpFrameChunk>()
        val keepIndices = (0 until targetCount).map { i ->
            ((i.toDouble() * (frames.size - 1)) / (targetCount - 1)).toInt().coerceIn(0, frames.lastIndex)
        }.toSet().sorted()

        for (k in keepIndices.indices) {
            val start = keepIndices[k]
            val end = if (k + 1 < keepIndices.size) keepIndices[k + 1] else frames.size
            val totalDur = (start until end).sumOf { frames[it].durationMs }.coerceIn(33, 1000)
            result.add(WebpFrameChunk(webpBytes = frames[start].webpBytes, durationMs = totalDur))
        }
        return result
    }

    suspend fun convertStickerToPng(webpFile: File): File {
        val out = media.createTempFile("toimg", "png")
        return media.convertWebpToPng(webpFile, out)
    }
}
