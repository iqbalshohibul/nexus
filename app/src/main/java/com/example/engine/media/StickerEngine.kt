package com.example.engine.media

import android.graphics.Color
import com.example.data.model.StickerJobResult
import com.example.data.repository.NexusRepository
import java.io.File

/**
 * Priority Sticker Engine implementing:
 * - Static WebP stickers (1:1 crop, circle, transparent, <=100KB optimization)
 * - Animated Video -> WebP stickers with Adaptive FPS Controller (<=1MB target, zero-freeze monotonic timestamps)
 * - Dual output for videos with audio (Animated WebP + synchronized MP4 with audio)
 * - Text/meme stickers (.ttp / .meme) and WebP -> PNG conversion (.toimg)
 * - 1-time auto retry with lighter parameters and strict temporary file cleanup.
 */
class StickerEngine(
    private val media: MediaProcessingEngine,
    private val repo: NexusRepository
) {

    suspend fun createStaticSticker(
        imageFile: File,
        circleCrop: Boolean = false,
        centerCrop: Boolean = true,
        targetMaxKb: Int = 100
    ): StickerJobResult {
        val outFile = media.createTempFile("static_stk", "webp")
        return try {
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

            val check = AnimatedWebpEncoder.validateWebpFile(outFile)
            StickerJobResult(
                success = check.isValid,
                webpPath = outFile.absolutePath,
                webpSizeBytes = outFile.length(),
                frameCount = 1,
                appliedFps = 1,
                appliedDimension = 512,
                appliedQuality = quality,
                isAnimated = false,
                validWebpHeader = check.isValid,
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
            val bmp = media.renderTextSticker(text, size = 512, textColor = textColor)
            val bytes = media.encodeBitmapToWebpBytes(bmp, quality = 90, lossless = true)
            bmp.recycle()
            outFile.writeBytes(bytes)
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
            val decoded = media.decodeBitmapSafe(imageFile, maxDim = 1024)
            val memeBmp = media.renderMemeOverlay(decoded, topText, bottomText)
            if (decoded !== memeBmp) decoded.recycle()
            val bytes = media.encodeBitmapToWebpBytes(memeBmp, quality = 85, lossless = false)
            memeBmp.recycle()
            outFile.writeBytes(bytes)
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
     * Converts a video file into an animated WebP sticker (<=1MB target) and optionally
     * produces a synchronized MP4 with audio when the source contains audio.
     */
    suspend fun createAnimatedStickerFromVideo(
        videoFile: File,
        mode: String = "AUTO" // AUTO, MUTE, AUDIO, MP4, SPLIT, QUALITY
    ): StickerJobResult {
        val settings = repo.getSettings()
        val normalizedMode = mode.uppercase().ifBlank { settings.stickerOutputMode }
        val meta = try {
            media.readVideoMetadata(videoFile)
        } catch (e: Exception) {
            return StickerJobResult(success = false, error = "Gagal membaca metadata video: ${e.message}")
        }

        val wantsMp4 = normalizedMode == "MP4" ||
            (meta.hasAudio && (normalizedMode in setOf("AUTO", "AUDIO", "SPLIT") || settings.stickerIncludeAudioOpus))
        val wantsSticker = normalizedMode != "MP4"

        var mp4File: File? = null
        var warning: String? = null

        if (settings.stickerIncludeAudioOpus && meta.hasAudio) {
            warning = "Audio Opus disertakan melalui output MP4 pendamping karena format stiker WebP standar WhatsApp tidak mendukung audio tertanam."
        }

        if (wantsMp4) {
            val candidateMp4 = media.createTempFile("stk_audio", "mp4")
            try {
                mp4File = media.trimAndRemuxMp4WithAudio(
                    inputFile = videoFile,
                    outputFile = candidateMp4,
                    maxDurationMs = settings.stickerMaxDurationSec * 1000L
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
                durationMs = meta.durationMs.coerceAtMost(settings.stickerMaxDurationSec * 1000L),
                hasAudio = meta.hasAudio,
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
            maxFps = settings.stickerMaxFps,
            initialQuality = settings.stickerWebpQuality,
            highQualityMode = highQuality
        )

        var lastError: String? = null
        var retried = false
        var attempt = 0
        val outWebp = media.createTempFile("anim_stk", "webp")

        while (attempt <= 6) {
            try {
                val timestamps = AdaptiveFpsController.buildMonotonicTimestampsUs(plan.trimDurationMs, plan.targetFps)
                val frames = media.extractSequentialFramesAsWebp(
                    videoFile = videoFile,
                    timestampsUs = timestamps,
                    targetWidth = plan.targetWidth,
                    targetHeight = plan.targetHeight,
                    quality = plan.quality
                )
                if (frames.size < 2) {
                    throw IllegalStateException("Frame video tidak cukup (${frames.size}) untuk animasi.")
                }

                val report = AnimatedWebpEncoder.muxAnimatedWebp(
                    frames = frames,
                    canvasWidth = plan.targetWidth,
                    canvasHeight = plan.targetHeight,
                    outputFile = outWebp
                )

                if (!report.isValid) {
                    throw IllegalStateException(report.reason)
                }

                if (report.totalSizeBytes <= plan.maxBytes) {
                    repo.log(
                        "INFO",
                        "StickerEngine",
                        "Animated WebP selesai: ${report.totalSizeBytes / 1024}KB, ${report.frameCount}f @ ${plan.targetFps}fps, ${plan.targetWidth}x${plan.targetHeight} (batas ${plan.maxBytes / 1024}KB)"
                    )
                    if (meta.durationMs > plan.trimDurationMs) {
                        val trimMsg = "Video dipotong ke ${plan.trimDurationMs / 1000}s sesuai batas durasi."
                        warning = if (warning == null) trimMsg else "$warning | $trimMsg"
                    }
                    if (report.totalSizeBytes > AdaptiveFpsController.HARD_MAX_BYTES || plan.trimDurationMs > 10_000L) {
                        val compatMsg = "Peringatan kompatibilitas WhatsApp: ukuran > 1 MB atau durasi > 10 detik mungkin ditolak oleh WhatsApp."
                        warning = if (warning == null) compatMsg else "$warning | $compatMsg"
                    }
                    return StickerJobResult(
                        success = true,
                        webpPath = outWebp.absolutePath,
                        webpSizeBytes = report.totalSizeBytes,
                        mp4Path = mp4File?.absolutePath,
                        mp4SizeBytes = mp4File?.length() ?: 0L,
                        frameCount = report.frameCount,
                        appliedFps = plan.targetFps,
                        appliedDimension = maxOf(plan.targetWidth, plan.targetHeight),
                        appliedQuality = plan.quality,
                        durationMs = plan.trimDurationMs,
                        isAnimated = true,
                        hasAudio = meta.hasAudio,
                        validWebpHeader = true,
                        retriedWithLighterParams = retried,
                        warning = warning
                    )
                }

                // Over configured maxBytes: step down via Adaptive FPS Controller
                attempt++
                retried = true
                val next = AdaptiveFpsController.stepDownPlan(plan, report.totalSizeBytes, meta, attempt)
                    ?: run {
                        val limitMsg = "Ukuran hasil (${report.totalSizeBytes / 1024}KB) masih melebihi batas ${plan.maxBytes / 1024}KB pada kualitas minimum."
                        warning = if (warning == null) limitMsg else "$warning | $limitMsg"
                        return StickerJobResult(
                            success = true,
                            webpPath = outWebp.absolutePath,
                            webpSizeBytes = report.totalSizeBytes,
                            mp4Path = mp4File?.absolutePath,
                            mp4SizeBytes = mp4File?.length() ?: 0L,
                            frameCount = report.frameCount,
                            appliedFps = plan.targetFps,
                            appliedDimension = maxOf(plan.targetWidth, plan.targetHeight),
                            appliedQuality = plan.quality,
                            durationMs = plan.trimDurationMs,
                            isAnimated = true,
                            hasAudio = meta.hasAudio,
                            validWebpHeader = report.isValid,
                            retriedWithLighterParams = true,
                            warning = warning
                        )
                    }
                plan = next
            } catch (e: Exception) {
                lastError = e.message
                if (settings.stickerAutoRetry && !retried) {
                    retried = true
                    attempt++
                    val next = AdaptiveFpsController.stepDownPlan(plan, plan.maxBytes * 2, meta, attempt)
                    if (next != null) {
                        plan = next
                        continue
                    }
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
            hasAudio = meta.hasAudio,
            retriedWithLighterParams = retried,
            error = lastError ?: "Encoding animated WebP gagal."
        )
    }

    suspend fun convertStickerToPng(webpFile: File): File {
        val out = media.createTempFile("toimg", "png")
        return media.convertWebpToPng(webpFile, out)
    }
}
