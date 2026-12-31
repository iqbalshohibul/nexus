package com.example

import com.example.data.model.CommandCatalog
import com.example.data.model.VideoMetadata
import com.example.engine.media.AdaptiveFpsController
import com.example.security.SecurityUtils
import com.example.security.SlidingWindowRateLimiter
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class NexusCoreUnitTest {

    @Test
    fun phoneValidation_acceptsIndonesiaFormats() {
        val r1 = SecurityUtils.validateAndNormalizePhone("+62 812-3456-7890")
        assertTrue(r1.isValid)
        assertEquals("6281234567890", r1.normalizedDigits)
        assertEquals("+6281234567890", r1.formattedDisplay)

        val r2 = SecurityUtils.validateAndNormalizePhone("081234567890")
        assertTrue(r2.isValid)
        assertEquals("6281234567890", r2.normalizedDigits)

        val invalid = SecurityUtils.validateAndNormalizePhone("1234")
        assertFalse(invalid.isValid)
    }

    @Test
    fun logSanitizer_redactsKeysTokensAndPhones() {
        val raw = "Req Bearer superSecretToken12345 key=AIzaSyAbCdEfGhIjKlMnOpQrStUvWxYz123456 from +6281234567890"
        val safe = SecurityUtils.sanitizeLog(raw)
        assertFalse(safe.contains("superSecretToken"))
        assertFalse(safe.contains("AIzaSyAbCdEf"))
        assertFalse(safe.contains("6281234567890"))
        assertTrue(safe.contains("[REDACTED]"))
        assertTrue(safe.contains("[REDACTED_KEY]"))
    }

    @Test
    fun ssrfAndBackendUrlValidation_enforcesHttpsRemoteAndBlocksMetadata() {
        assertFalse(SecurityUtils.isValidExternalUrl("http://169.254.169.254/latest/meta-data"))
        assertFalse(SecurityUtils.isValidExternalUrl("javascript:alert(1)"))
        assertTrue(SecurityUtils.isValidBackendUrl("http://127.0.0.1:8765").first)
        assertFalse(SecurityUtils.isValidBackendUrl("http://example.com:8765").first)
        assertTrue(SecurityUtils.isValidBackendUrl("https://bot.example.com").first)
    }

    @Test
    fun pathTraversalGuard_keepsTargetInsideBaseDir() {
        val base = File(System.getProperty("java.io.tmpdir"), "nexus_safe_test").apply { mkdirs() }
        val safe = SecurityUtils.resolveSafeChild(base, "../../etc/passwd")
        assertTrue(safe.canonicalPath.startsWith(base.canonicalPath + File.separator))
        assertEquals("passwd", safe.name)
    }

    @Test
    fun adaptiveFpsController_producesMonotonicTimestampsAndStepsDown() {
        val meta = VideoMetadata(
            durationMs = 12_000L,
            width = 1080,
            height = 1920,
            rotationDegrees = 90,
            fps = 60f,
            bitrateBps = 8_000_000L,
            hasAudio = true,
            fileSizeBytes = 12_000_000L
        )
        val initial = AdaptiveFpsController.createInitialPlan(meta, targetKb = 850, maxKb = 1000, maxDurationSec = 8)
        assertTrue(initial.trimDurationMs <= 8_000L)
        assertTrue(initial.targetFps in 6..18)
        // Rotated 1080x1920@90 becomes landscape -> width >= height
        assertTrue(initial.targetWidth >= initial.targetHeight)
        assertEquals(0, initial.targetWidth % 2)
        assertEquals(0, initial.targetHeight % 2)

        val timestamps = AdaptiveFpsController.buildMonotonicTimestampsUs(initial.trimDurationMs, initial.targetFps)
        assertTrue(timestamps.size >= 2)
        for (i in 1 until timestamps.size) {
            assertTrue("Timestamps must be strictly increasing", timestamps[i] > timestamps[i - 1])
        }

        val lighter = AdaptiveFpsController.stepDownPlan(initial, 1_800_000L, meta, 1)
        assertNotNull(lighter)
        assertTrue(lighter!!.targetFps <= initial.targetFps)
    }

    @Test
    fun commandCatalog_resolvesAliases() {
        assertEquals("sticker", CommandCatalog.resolve("s")?.name)
        assertEquals("sticker", CommandCatalog.resolve("stiker")?.name)
        assertEquals("alive", CommandCatalog.resolve("status")?.name)
        assertEquals("ai", CommandCatalog.resolve("gemini")?.name)
        assertNull(CommandCatalog.resolve("nonexistent_cmd"))
    }

    @Test
    fun adaptiveFpsController_honorsCustomLimitsBeyondDefault() {
        val meta = VideoMetadata(
            durationMs = 25_000L,
            width = 720,
            height = 720,
            rotationDegrees = 0,
            fps = 30f,
            bitrateBps = 3_000_000L,
            hasAudio = true,
            fileSizeBytes = 9_000_000L
        )
        val customPlan = AdaptiveFpsController.createInitialPlan(
            meta = meta,
            targetKb = 2500,
            maxKb = 3072,
            maxDurationSec = 20,
            maxFps = 24,
            initialQuality = 88
        )
        assertEquals(20_000L, customPlan.trimDurationMs)
        assertEquals(3072L * 1024L, customPlan.maxBytes)
        assertEquals(88, customPlan.quality)
        assertTrue(customPlan.targetFps in 4..24)
    }

    @Test
    fun slidingWindowRateLimiter_throttlesExcessRequests() {
        val limiter = SlidingWindowRateLimiter(maxRequests = 3, windowMs = 10_000L)
        assertTrue(limiter.allow("user1", 1_000L))
        assertTrue(limiter.allow("user1", 2_000L))
        assertTrue(limiter.allow("user1", 3_000L))
        assertFalse(limiter.allow("user1", 4_000L))
        assertTrue(limiter.allow("user1", 12_000L))
    }

    @Test
    fun oggOpusWriter_producesValidRfc7845Container() {
        val packets = listOf(
            com.example.engine.media.OggOpusWriter.OpusPacket(byteArrayOf(0xFC.toByte(), 0x11, 0x22, 0x33), 960),
            com.example.engine.media.OggOpusWriter.OpusPacket(byteArrayOf(0xFC.toByte(), 0x44, 0x55), 960)
        )
        val ogg = com.example.engine.media.OggOpusWriter.muxOpusPackets(packets, inputSampleRateHz = 48_000, channels = 1)
        assertTrue(ogg.size > 70)
        assertEquals("OggS", String(ogg, 0, 4, Charsets.US_ASCII))
        val textRepr = String(ogg, Charsets.ISO_8859_1)
        assertTrue(textRepr.contains("OpusHead"))
        assertTrue(textRepr.contains("OpusTags"))
    }

    @Test
    fun animatedWebpEncoder_injectsWhatsAppExifWithSoundSha256() {
        // Minimal valid static VP8 WebP container (even-aligned 20-byte VP8 payload)
        val vp8Payload = ByteArray(20).apply {
            this[3] = 0x9D.toByte()
            this[4] = 0x01
            this[5] = 0x2A
            this[6] = 0x00 // 512 LE = 0x0200
            this[7] = 0x02
            this[8] = 0x00
            this[9] = 0x02
        }
        val innerSize = 4 + 8 + vp8Payload.size
        val webpBytes = java.io.ByteArrayOutputStream().apply {
            write("RIFF".toByteArray(Charsets.US_ASCII))
            write(byteArrayOf((innerSize and 0xFF).toByte(), ((innerSize ushr 8) and 0xFF).toByte(), 0, 0))
            write("WEBP".toByteArray(Charsets.US_ASCII))
            write("VP8 ".toByteArray(Charsets.US_ASCII))
            write(byteArrayOf(vp8Payload.size.toByte(), 0, 0, 0))
            write(vp8Payload)
        }.toByteArray()

        val tmpFile = File.createTempFile("nexus_exif_test", ".webp")
        try {
            tmpFile.writeBytes(webpBytes)
            val sha = com.example.engine.media.AnimatedWebpEncoder.computeSha256Base64("audio".toByteArray())
            com.example.engine.media.AnimatedWebpEncoder.injectWhatsAppExif(
                webpFile = tmpFile,
                packId = "nexus-test",
                packName = "NEXUS",
                publisher = "Bot",
                emojis = listOf("🔊"),
                soundSha256Base64 = sha
            )
            val out = tmpFile.readBytes()
            val str = String(out, Charsets.ISO_8859_1)
            assertTrue(str.contains("VP8X"))
            assertTrue(str.contains("EXIF"))
            assertTrue(str.contains("sound-sha256"))
            assertTrue(str.contains(sha))
            val report = com.example.engine.media.AnimatedWebpEncoder.validateWebpFile(tmpFile)
            assertTrue(report.isValid)
        } finally {
            tmpFile.delete()
        }
    }

    @Test
    fun adaptiveFpsController_buildsOptionsMatrix() {
        val meta = VideoMetadata(
            durationMs = 5_000L,
            width = 720,
            height = 1280,
            rotationDegrees = 0,
            fps = 30f,
            bitrateBps = 2_000_000L,
            hasAudio = true,
            fileSizeBytes = 3_000_000L
        )
        val matrix = AdaptiveFpsController.buildOptionsMatrix(meta, maxDurationSec = 10, initialQuality = 72)
        assertEquals(6, matrix.size)
        assertEquals(1, matrix.count { it.recommended })
        assertTrue(matrix.first().maxDimension >= matrix.last().maxDimension)
    }
}
