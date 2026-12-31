package com.example.engine.media

import com.example.data.model.AdaptiveFpsPlan
import com.example.data.model.VideoMetadata
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Adaptive FPS Controller designed to produce smooth animated WebP stickers
 * targeting 700-900 KB ideal size and strictly <= 1 MB (1,048,576 bytes) with safety margin.
 */
object AdaptiveFpsController {

    const val HARD_MAX_BYTES = 1_048_576L
    const val SAFETY_MARGIN_BYTES = 64 * 1024L
    const val IDEAL_MIN_BYTES = 700 * 1024L
    const val IDEAL_MAX_BYTES = 900 * 1024L

    private val DIMENSION_LADDER = listOf(512, 448, 384, 320, 256)
    private val MIN_SMOOTH_FPS = 4
    private val MAX_ALLOWED_FPS = 30

    /**
     * Computes the initial encoding plan before the first encode attempt.
     * Supports custom limits beyond WhatsApp's default 1 MB / 10 s guideline when requested.
     */
    fun createInitialPlan(
        meta: VideoMetadata,
        targetKb: Int = 850,
        maxKb: Int = 1000,
        maxDurationSec: Int = 8,
        maxFps: Int = 15,
        initialQuality: Int = 72,
        highQualityMode: Boolean = false
    ): AdaptiveFpsPlan {
        val requestedMaxBytes = maxKb.coerceIn(300, 5120).toLong() * 1024L
        val safeMaxBytes = if (requestedMaxBytes <= HARD_MAX_BYTES) {
            min(requestedMaxBytes, HARD_MAX_BYTES - SAFETY_MARGIN_BYTES)
        } else {
            requestedMaxBytes
        }
        val safeTargetBytes = min(targetKb.coerceIn(200, 4096).toLong() * 1024L, safeMaxBytes)

        val trimDurationMs = meta.durationMs.coerceIn(500L, maxDurationSec.coerceIn(2, 60) * 1000L)
        val durationSec = trimDurationMs / 1000.0
        val sourceFps = if (meta.fps in 1f..120f) meta.fps else 24f

        // Estimate motion/complexity factor from source bitrate per pixel
        val pixels = max(1L, meta.width.toLong() * meta.height.toLong())
        val bpp = if (meta.bitrateBps > 0) meta.bitrateBps.toDouble() / (pixels * sourceFps) else 0.08
        val complexityFactor = bpp.coerceIn(0.05, 0.25) / 0.08

        val startDim = when {
            highQualityMode -> 512
            durationSec <= 3.0 -> 512
            durationSec <= 6.0 -> 384
            else -> 320
        }
        val aspect = aspectSize(meta.width, meta.height, meta.rotationDegrees, startDim)
        val clampedQuality = initialQuality.coerceIn(20, 100)
        val startQuality = if (highQualityMode) max(clampedQuality, 80).coerceAtMost(100) else clampedQuality

        // Solve initial FPS that keeps estimated size near safeTargetBytes
        val rawBudgetPerSec = safeTargetBytes / max(0.5, durationSec)
        val estimatedBytesPerFrameAtStart = estimateFrameBytes(aspect.first, aspect.second, startQuality, complexityFactor)
        val computedFps = (rawBudgetPerSec / max(1.0, estimatedBytesPerFrameAtStart)).roundToInt()

        val ceilingFps = maxFps.coerceIn(MIN_SMOOTH_FPS, MAX_ALLOWED_FPS)
        val initialFps = computedFps.coerceIn(
            MIN_SMOOTH_FPS,
            min(ceilingFps, sourceFps.roundToInt().coerceAtLeast(MIN_SMOOTH_FPS))
        )

        val estimatedTotal = (estimatedBytesPerFrameAtStart * initialFps * durationSec).toLong()
        val rationale = buildString {
            append("Durasi ${"%.1f".format(durationSec)}s, ")
            append("sumber ${sourceFps.roundToInt()}fps, ")
            append("kompleksitas ${"%.2f".format(complexityFactor)}x -> ")
            append("${initialFps}fps @ ${aspect.first}x${aspect.second} Q$startQuality (max ${safeMaxBytes / 1024}KB)")
        }

        return AdaptiveFpsPlan(
            targetFps = initialFps,
            targetWidth = aspect.first,
            targetHeight = aspect.second,
            quality = startQuality,
            trimDurationMs = trimDurationMs,
            estimatedBytes = estimatedTotal,
            maxBytes = safeMaxBytes,
            rationale = rationale
        )
    }

    /**
     * Produces a lighter fallback plan when the previous animated WebP encode exceeded [maxBytes].
     * First lowers FPS smoothly, then reduces dimension, then reduces WebP quality.
     */
    fun stepDownPlan(
        previous: AdaptiveFpsPlan,
        actualBytes: Long,
        meta: VideoMetadata,
        attempt: Int
    ): AdaptiveFpsPlan? {
        if (attempt > 6) return null
        val ratio = actualBytes.toDouble() / max(1L, previous.maxBytes).toDouble()
        val currentDim = max(previous.targetWidth, previous.targetHeight)

        var nextFps = previous.targetFps
        var nextDim = currentDim
        var nextQuality = previous.quality

        when {
            nextFps > 8 && (ratio > 1.05 || attempt <= 2) -> {
                val drop = if (ratio > 1.45) 4 else 2
                nextFps = max(MIN_SMOOTH_FPS, nextFps - drop)
            }
            DIMENSION_LADDER.indexOfFirst { it < currentDim } != -1 && (attempt <= 4 || nextFps <= 8) -> {
                nextDim = DIMENSION_LADDER.firstOrNull { it < currentDim } ?: 256
            }
            nextQuality > 28 -> {
                nextQuality = max(28, nextQuality - 12)
            }
            nextFps > MIN_SMOOTH_FPS -> {
                nextFps = MIN_SMOOTH_FPS
            }
            else -> return null
        }

        val aspect = aspectSize(meta.width, meta.height, meta.rotationDegrees, nextDim)
        val estimatedNext = (actualBytes *
            (nextFps.toDouble() / max(1, previous.targetFps)) *
            ((aspect.first.toDouble() * aspect.second) / max(1.0, previous.targetWidth.toDouble() * previous.targetHeight)) *
            (nextQuality.toDouble() / max(1, previous.quality))
            ).toLong()

        return previous.copy(
            targetFps = nextFps,
            targetWidth = aspect.first,
            targetHeight = aspect.second,
            quality = nextQuality,
            estimatedBytes = max(1L, estimatedNext),
            rationale = "Retry #$attempt: ${actualBytes / 1024}KB melebihi batas ${previous.maxBytes / 1024}KB -> ${nextFps}fps @ ${aspect.first}x${aspect.second} Q$nextQuality"
        )
    }

    /**
     * Generates strictly monotonic presentation timestamps (in microseconds)
     * across [trimDurationMs] at [targetFps] so frames never duplicate or freeze.
     */
    fun buildMonotonicTimestampsUs(trimDurationMs: Long, targetFps: Int): List<Long> {
        val safeFps = targetFps.coerceIn(1, 30)
        val safeDurationMs = trimDurationMs.coerceAtLeast(100L)
        val frameIntervalUs = (1_000_000L / safeFps).coerceAtLeast(33_333L)
        val totalUs = safeDurationMs * 1000L
        val timestamps = mutableListOf<Long>()
        var current = 0L
        while (current < totalUs && timestamps.size < 900) {
            timestamps.add(current)
            current += frameIntervalUs
        }
        if (timestamps.isEmpty()) timestamps.add(0L)
        return timestamps
    }

    /**
     * Computes rotation-aware output dimensions keeping aspect ratio inside [maxSide]x[maxSide]
     * and even pixel dimensions required by video encoders / WebP.
     */
    fun aspectSize(srcWidth: Int, srcHeight: Int, rotationDegrees: Int, maxSide: Int): Pair<Int, Int> {
        val rotated = rotationDegrees == 90 || rotationDegrees == 270
        val w = max(1, if (rotated) srcHeight else srcWidth)
        val h = max(1, if (rotated) srcWidth else srcHeight)
        val scale = min(maxSide.toDouble() / w, maxSide.toDouble() / h)
        var outW = (w * scale).roundToInt().coerceIn(64, maxSide)
        var outH = (h * scale).roundToInt().coerceIn(64, maxSide)
        if (outW % 2 != 0) outW = max(2, outW - 1)
        if (outH % 2 != 0) outH = max(2, outH - 1)
        return outW to outH
    }

    private fun estimateFrameBytes(width: Int, height: Int, quality: Int, complexityFactor: Double): Double {
        val areaScale = sqrt((width.toDouble() * height.toDouble()) / (512.0 * 512.0))
        val qualityScale = (quality / 70.0).let { it * it }
        val baseFrameBytes = 14_500.0
        return baseFrameBytes * areaScale * qualityScale * complexityFactor.coerceIn(0.6, 2.2)
    }

    data class StickerPresetOption(
        val id: String,
        val label: String,
        val maxDimension: Int,
        val fps: Int,
        val quality: Int,
        val estimatedKb: Int,
        val fits500Kb: Boolean,
        val fits1Mb: Boolean,
        val recommended: Boolean
    )

    /**
     * Builds a Resolution x FPS options matrix (inspired by oktanon/stickers-audio)
     * so users can choose crisp presets or stay under 500 KB / 1 MB limits.
     */
    fun buildOptionsMatrix(
        meta: VideoMetadata,
        maxDurationSec: Int = 10,
        initialQuality: Int = 72
    ): List<StickerPresetOption> {
        val durSec = (meta.durationMs.coerceIn(500L, maxDurationSec.coerceIn(2, 60) * 1000L)) / 1000.0
        val pixels = max(1L, meta.width.toLong() * meta.height.toLong())
        val sourceFps = if (meta.fps in 1f..120f) meta.fps else 24f
        val bpp = if (meta.bitrateBps > 0) meta.bitrateBps.toDouble() / (pixels * sourceFps) else 0.08
        val complexity = bpp.coerceIn(0.05, 0.25) / 0.08

        val candidates = listOf(
            Triple(512, 15, initialQuality.coerceIn(55, 88)),
            Triple(512, 10, initialQuality.coerceIn(50, 82)),
            Triple(384, 12, initialQuality.coerceIn(50, 80)),
            Triple(384, 8, initialQuality.coerceIn(45, 76)),
            Triple(256, 10, initialQuality.coerceIn(45, 74)),
            Triple(256, 6, initialQuality.coerceIn(38, 68))
        )

        val options = candidates.map { (dim, fps, q) ->
            val aspect = aspectSize(meta.width, meta.height, meta.rotationDegrees, dim)
            val estBytes = estimateFrameBytes(aspect.first, aspect.second, q, complexity) * fps * durSec
            val estKb = (estBytes / 1024.0).roundToInt().coerceAtLeast(24)
            StickerPresetOption(
                id = "${dim}p_${fps}fps",
                label = "${dim}px • ${fps}fps",
                maxDimension = dim,
                fps = fps,
                quality = q,
                estimatedKb = estKb,
                fits500Kb = estKb <= 500,
                fits1Mb = estKb <= 1000,
                recommended = false
            )
        }
        val recIdx = options.indexOfFirst { it.fits1Mb }.let { if (it >= 0) it else options.lastIndex }
        return options.mapIndexed { idx, opt -> opt.copy(recommended = idx == recIdx) }
    }
}
