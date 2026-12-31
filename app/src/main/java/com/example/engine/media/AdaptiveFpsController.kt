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
    const val SAFETY_MARGIN_BYTES = 48 * 1024L
    const val EXIF_RESERVE_BYTES = 20 * 1024L
    const val IDEAL_MIN_BYTES = 650 * 1024L
    const val IDEAL_MAX_BYTES = 920 * 1024L

    private val DIMENSION_LADDER = listOf(512, 448, 384, 320, 256, 224, 192, 160)
    private const val MIN_SMOOTH_FPS = 1
    private const val MAX_ALLOWED_FPS = 30

    /**
     * Computes the initial encoding plan before the first encode attempt.
     * Enforces combined `(WebP + EXIF + OGG Audio) <= 1 MB` whenever maxKb <= 1024,
     * and supports clips up to 120 seconds (2 minutes).
     */
    fun createInitialPlan(
        meta: VideoMetadata,
        targetKb: Int = 850,
        maxKb: Int = 1000,
        maxDurationSec: Int = 120,
        maxFps: Int = 15,
        initialQuality: Int = 72,
        highQualityMode: Boolean = false,
        reservedAudioBytes: Long = 0L
    ): AdaptiveFpsPlan {
        val requestedMaxBytes = maxKb.coerceIn(300, 5120).toLong() * 1024L
        val safeAudio = reservedAudioBytes.coerceAtLeast(0L)
        val safeMaxBytes = if (requestedMaxBytes <= HARD_MAX_BYTES) {
            val combinedCeiling = (HARD_MAX_BYTES - safeAudio - EXIF_RESERVE_BYTES).coerceAtLeast(100_000L)
            if (safeAudio > 0L) {
                min(requestedMaxBytes, combinedCeiling)
            } else {
                min(requestedMaxBytes, HARD_MAX_BYTES - SAFETY_MARGIN_BYTES)
            }
        } else {
            (requestedMaxBytes - safeAudio).coerceAtLeast(150_000L)
        }
        val safeTargetBytes = min(targetKb.coerceIn(200, 4096).toLong() * 1024L, (safeMaxBytes * 0.90).toLong())

        val trimDurationMs = meta.durationMs.coerceIn(500L, maxDurationSec.coerceIn(2, 120) * 1000L)
        val durationSec = trimDurationMs / 1000.0
        val sourceFps = if (meta.fps in 1f..120f) meta.fps else 24f

        // Estimate motion/complexity factor from source bitrate per pixel
        val pixels = max(1L, meta.width.toLong() * meta.height.toLong())
        val bpp = if (meta.bitrateBps > 0) meta.bitrateBps.toDouble() / (pixels * sourceFps) else 0.08
        val complexityFactor = bpp.coerceIn(0.05, 0.25) / 0.08

        val startDim = when {
            highQualityMode && durationSec <= 12.0 -> 512
            durationSec <= 4.0 -> 512
            durationSec <= 10.0 -> 384
            durationSec <= 25.0 -> 320
            durationSec <= 60.0 -> 256
            else -> 224
        }
        val aspect = aspectSize(meta.width, meta.height, meta.rotationDegrees, startDim)
        val baseQuality = initialQuality.coerceIn(24, 100)
        val startQuality = when {
            highQualityMode -> max(baseQuality, 76).coerceAtMost(95)
            durationSec > 75.0 -> min(baseQuality, 44)
            durationSec > 35.0 -> min(baseQuality, 56)
            else -> baseQuality
        }

        // Solve initial FPS that keeps estimated size near safeTargetBytes
        val rawBudgetPerSec = safeTargetBytes / max(0.5, durationSec)
        val estimatedBytesPerFrameAtStart = estimateFrameBytes(aspect.first, aspect.second, startQuality, complexityFactor)
        val computedFps = (rawBudgetPerSec / max(1.0, estimatedBytesPerFrameAtStart)).roundToInt()

        val ceilingFps = maxFps.coerceIn(MIN_SMOOTH_FPS, MAX_ALLOWED_FPS)
        val minFpsForDuration = if (durationSec <= 20.0) 4 else if (durationSec <= 45.0) 2 else 1
        val initialFps = computedFps.coerceIn(
            min(minFpsForDuration, ceilingFps),
            min(ceilingFps, sourceFps.roundToInt().coerceAtLeast(1))
        )

        val estimatedTotal = (estimatedBytesPerFrameAtStart * initialFps * durationSec).toLong()
        val rationale = buildString {
            append("Durasi ${"%.1f".format(durationSec)}s, ")
            append("sumber ${sourceFps.roundToInt()}fps, ")
            append("audio ${safeAudio / 1024}KB -> ")
            append("${initialFps}fps @ ${aspect.first}x${aspect.second} Q$startQuality (max WebP ${safeMaxBytes / 1024}KB)")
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
     */
    fun stepDownPlan(
        previous: AdaptiveFpsPlan,
        actualBytes: Long,
        meta: VideoMetadata,
        attempt: Int
    ): AdaptiveFpsPlan? {
        if (attempt > 8) return null
        val ratio = actualBytes.toDouble() / max(1L, previous.maxBytes).toDouble()
        val currentDim = max(previous.targetWidth, previous.targetHeight)

        var nextFps = previous.targetFps
        var nextDim = currentDim
        var nextQuality = previous.quality

        when {
            nextFps > 4 && (ratio > 1.05 || attempt <= 2) -> {
                val drop = if (ratio > 1.5) 3 else 1
                nextFps = max(MIN_SMOOTH_FPS, nextFps - drop)
            }
            DIMENSION_LADDER.indexOfFirst { it < currentDim } != -1 && (attempt <= 5 || nextFps <= 4) -> {
                nextDim = DIMENSION_LADDER.firstOrNull { it < currentDim } ?: 160
            }
            nextQuality > 22 -> {
                nextQuality = max(22, nextQuality - 10)
            }
            nextFps > MIN_SMOOTH_FPS -> {
                nextFps = max(MIN_SMOOTH_FPS, nextFps - 1)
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
            rationale = "Retry #$attempt: ${actualBytes / 1024}KB > ${previous.maxBytes / 1024}KB -> ${nextFps}fps @ ${aspect.first}x${aspect.second} Q$nextQuality"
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
     * Computes exact integer millisecond durations for each decoded frame so that
     * `sum(durations) == trimDurationMs` (zero cumulative drift over up to 120 seconds!).
     */
    fun buildExactSyncedDurationsMs(decodedPtsUs: List<Long>, trimDurationMs: Long): List<Int> {
        val n = decodedPtsUs.size
        if (n == 0) return emptyList()
        if (n == 1) return listOf(trimDurationMs.toInt().coerceIn(20, 60_000))

        val totalMs = trimDurationMs.coerceAtLeast(n * 20L)
        val durations = MutableList(n) { 20 }
        var assignedMs = 0L

        for (i in 0 until n - 1) {
            val minRemaining = (n - 1 - i) * 20L
            val nextBoundaryMs = kotlin.math.round(decodedPtsUs[i + 1] / 1000.0).toLong()
            val minAllowedEnd = assignedMs + 20L
            val maxAllowedEnd = (totalMs - minRemaining).coerceAtLeast(minAllowedEnd)
            val endMs = nextBoundaryMs.coerceIn(minAllowedEnd, maxAllowedEnd)
            val dur = (endMs - assignedMs).toInt().coerceIn(20, 60_000)
            durations[i] = dur
            assignedMs += dur
        }
        val tailRemaining = (totalMs - assignedMs).coerceAtLeast(20L)
        durations[n - 1] = tailRemaining.toInt().coerceIn(20, 60_000)

        // If tail clamped at 60_000 on ultra-sparse frames, distribute excess across earlier frames.
        var deficit = totalMs - durations.sumOf { it.toLong() }
        var idx = 0
        while (deficit > 0L && idx < n) {
            val room = 60_000 - durations[idx]
            if (room > 0) {
                val add = min(deficit, room.toLong()).toInt()
                durations[idx] += add
                deficit -= add
            }
            idx++
        }
        return durations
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
     * Builds a Resolution x FPS options matrix (including long 60s-120s presets)
     * accounting for reserved OGG/Opus audio size so combined output <= 1 MB.
     */
    fun buildOptionsMatrix(
        meta: VideoMetadata,
        maxDurationSec: Int = 120,
        initialQuality: Int = 72,
        reservedAudioBytes: Long = 0L
    ): List<StickerPresetOption> {
        val durSec = (meta.durationMs.coerceIn(500L, maxDurationSec.coerceIn(2, 120) * 1000L)) / 1000.0
        val pixels = max(1L, meta.width.toLong() * meta.height.toLong())
        val sourceFps = if (meta.fps in 1f..120f) meta.fps else 24f
        val bpp = if (meta.bitrateBps > 0) meta.bitrateBps.toDouble() / (pixels * sourceFps) else 0.08
        val complexity = bpp.coerceIn(0.05, 0.25) / 0.08
        val estAudioBytes = if (reservedAudioBytes > 0L) reservedAudioBytes else {
            if (meta.hasAudio) min(240_000L, (durSec * 2_400).toLong().coerceAtLeast(16_000L)) else 0L
        }

        val candidates = if (durSec > 45.0) {
            listOf(
                Triple(320, 4, initialQuality.coerceIn(36, 62)),
                Triple(256, 3, initialQuality.coerceIn(34, 58)),
                Triple(256, 2, initialQuality.coerceIn(32, 54)),
                Triple(224, 2, initialQuality.coerceIn(30, 50)),
                Triple(224, 1, initialQuality.coerceIn(28, 48)),
                Triple(192, 1, initialQuality.coerceIn(26, 44))
            )
        } else {
            listOf(
                Triple(512, 15, initialQuality.coerceIn(55, 88)),
                Triple(512, 10, initialQuality.coerceIn(50, 82)),
                Triple(384, 12, initialQuality.coerceIn(50, 80)),
                Triple(384, 8, initialQuality.coerceIn(45, 76)),
                Triple(256, 6, initialQuality.coerceIn(40, 72)),
                Triple(224, 4, initialQuality.coerceIn(35, 64))
            )
        }

        val options = candidates.map { (dim, fps, q) ->
            val aspect = aspectSize(meta.width, meta.height, meta.rotationDegrees, dim)
            val estWebpBytes = estimateFrameBytes(aspect.first, aspect.second, q, complexity) * fps * durSec
            val estTotalBytes = estWebpBytes + estAudioBytes + 12_288.0
            val estKb = (estTotalBytes / 1024.0).roundToInt().coerceAtLeast(24)
            StickerPresetOption(
                id = "${dim}p_${fps}fps",
                label = "${dim}px • ${fps}fps",
                maxDimension = dim,
                fps = fps,
                quality = q,
                estimatedKb = estKb,
                fits500Kb = estTotalBytes <= 512_000.0,
                fits1Mb = estTotalBytes <= HARD_MAX_BYTES.toDouble(),
                recommended = false
            )
        }
        val recIdx = options.indexOfFirst { it.fits1Mb }.let { if (it >= 0) it else options.lastIndex }
        return options.mapIndexed { idx, opt -> opt.copy(recommended = idx == recIdx) }
    }
}
