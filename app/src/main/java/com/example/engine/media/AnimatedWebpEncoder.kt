package com.example.engine.media

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

data class WebpFrameChunk(
    val webpBytes: ByteArray,
    val durationMs: Int
)

/**
 * Pure-Kotlin RIFF Animated WebP muxer and structural validator.
 * Wraps sequentially decoded single-frame WebP payloads (`VP8 ` / `VP8L`) into a compliant
 * `RIFF....WEBPVP8X...ANIM...ANMF...` animated WebP container with exact millisecond durations.
 */
object AnimatedWebpEncoder {

    data class ValidationReport(
        val isValid: Boolean,
        val isAnimated: Boolean,
        val width: Int,
        val height: Int,
        val frameCount: Int,
        val totalSizeBytes: Long,
        val reason: String
    )

    /**
     * Assembles [frames] into an animated WebP file at [outputFile].
     * Each frame must be a valid single-frame WebP byte array produced by Android Bitmap compression.
     */
    fun muxAnimatedWebp(
        frames: List<WebpFrameChunk>,
        canvasWidth: Int,
        canvasHeight: Int,
        outputFile: File,
        loopCount: Int = 0 // 0 = infinite loop for WhatsApp animated stickers
    ): ValidationReport {
        require(frames.isNotEmpty()) { "Tidak ada frame untuk di-encode menjadi animated WebP." }
        require(canvasWidth in 1..16383 && canvasHeight in 1..16383) { "Dimensi kanvas WebP tidak valid." }

        val chunkStream = ByteArrayOutputStream()

        // 1. VP8X header chunk (10 bytes payload)
        // Bit 1 (0x02): Animation flag, Bit 4 (0x10): Alpha flag
        var hasAlpha = false
        val extractedFrames = frames.map { frame ->
            val extracted = extractVp8Payload(frame.webpBytes)
            if (extracted.alphaChunk != null || extracted.isLossless) {
                hasAlpha = true
            }
            extracted to frame.durationMs.coerceIn(20, 10_000)
        }

        val vp8xFlags = 0x02 or if (hasAlpha) 0x10 else 0x00
        val vp8xPayload = ByteArray(10).apply {
            this[0] = vp8xFlags.toByte()
            writeUInt24LE(this, 4, canvasWidth - 1)
            writeUInt24LE(this, 7, canvasHeight - 1)
        }
        writeChunk(chunkStream, "VP8X", vp8xPayload)

        // 2. ANIM chunk (6 bytes: BGRA background + 16-bit loop count)
        val animPayload = ByteArray(6).apply {
            // Transparent background (0,0,0,0)
            writeUInt16LE(this, 4, loopCount.coerceIn(0, 65535))
        }
        writeChunk(chunkStream, "ANIM", animPayload)

        // 3. ANMF chunks for each frame with monotonic durations
        extractedFrames.forEach { (payload, durationMs) ->
            val anmfBody = ByteArrayOutputStream()
            val header = ByteArray(16).apply {
                // X=0, Y=0 (already scaled to canvas)
                writeUInt24LE(this, 0, 0)
                writeUInt24LE(this, 3, 0)
                writeUInt24LE(this, 6, canvasWidth - 1)
                writeUInt24LE(this, 9, canvasHeight - 1)
                writeUInt24LE(this, 12, durationMs)
                // Flags: bit 1 = blending off (do not blend over prev frame), bit 0 = dispose to bg
                // Using dispose=1, blend=1 prevents ghost artifacts across non-keyframe changes.
                this[15] = 0x03.toByte()
            }
            anmfBody.write(header)
            if (payload.alphaChunk != null) {
                writeChunk(anmfBody, "ALPH", payload.alphaChunk)
            }
            writeChunk(anmfBody, payload.fourCc, payload.frameData)
            writeChunk(chunkStream, "ANMF", anmfBody.toByteArray())
        }

        val inner = chunkStream.toByteArray()
        val riffSize = 4 + inner.size // "WEBP" + chunks

        outputFile.parentFile?.mkdirs()
        FileOutputStream(outputFile).use { out ->
            out.write("RIFF".toByteArray(Charsets.US_ASCII))
            out.write(intToLE(riffSize))
            out.write("WEBP".toByteArray(Charsets.US_ASCII))
            out.write(inner)
            out.flush()
        }

        return validateWebpFile(outputFile)
    }

    /**
     * Validates a static or animated WebP file by verifying RIFF/WEBP headers,
     * dimensions, animation flag, and ANMF frame count before sending.
     */
    fun validateWebpFile(file: File): ValidationReport {
        if (!file.exists() || file.length() < 20L) {
            return ValidationReport(false, false, 0, 0, 0, file.length(), "File WebP kosong atau terlalu kecil.")
        }
        val bytes = file.readBytes()
        if (String(bytes, 0, 4, Charsets.US_ASCII) != "RIFF" ||
            String(bytes, 8, 4, Charsets.US_ASCII) != "WEBP"
        ) {
            return ValidationReport(false, false, 0, 0, 0, file.length(), "Header RIFF/WEBP tidak valid.")
        }

        var offset = 12
        var isAnimated = false
        var width = 0
        var height = 0
        var frameCount = 0
        var hasAnimChunk = false

        while (offset + 8 <= bytes.size) {
            val fourCc = String(bytes, offset, 4, Charsets.US_ASCII)
            val size = readIntLE(bytes, offset + 4)
            if (size < 0 || offset + 8 + size > bytes.size) {
                return ValidationReport(false, isAnimated, width, height, frameCount, file.length(), "Chunk $fourCc terpotong.")
            }
            when (fourCc) {
                "VP8X" -> if (size >= 10) {
                    val flags = bytes[offset + 8].toInt() and 0xFF
                    isAnimated = (flags and 0x02) != 0
                    width = readUInt24LE(bytes, offset + 12) + 1
                    height = readUInt24LE(bytes, offset + 15) + 1
                }
                "ANIM" -> hasAnimChunk = true
                "ANMF" -> frameCount++
                "VP8 ", "VP8L" -> if (frameCount == 0) frameCount = 1
            }
            offset += 8 + size + (size and 1)
        }

        val validAnim = !isAnimated || (hasAnimChunk && frameCount >= 2)
        val ok = frameCount >= 1 && validAnim
        val reason = if (ok) {
            if (isAnimated) "Animated WebP valid ($frameCount frame, ${width}x$height)" else "Static WebP valid"
        } else {
            "Struktur animasi WebP tidak lengkap (frame=$frameCount, ANIM=$hasAnimChunk)."
        }
        return ValidationReport(ok, isAnimated, width, height, frameCount, file.length(), reason)
    }

    private data class ExtractedFrame(
        val fourCc: String,
        val frameData: ByteArray,
        val alphaChunk: ByteArray?,
        val isLossless: Boolean
    )

    private fun extractVp8Payload(webp: ByteArray): ExtractedFrame {
        require(webp.size >= 20) { "Payload frame WebP terlalu pendek." }
        require(
            String(webp, 0, 4, Charsets.US_ASCII) == "RIFF" &&
                String(webp, 8, 4, Charsets.US_ASCII) == "WEBP"
        ) { "Frame bukan format WebP valid." }

        var offset = 12
        var alphaData: ByteArray? = null
        while (offset + 8 <= webp.size) {
            val fourCc = String(webp, offset, 4, Charsets.US_ASCII)
            val size = readIntLE(webp, offset + 4)
            if (size < 0 || offset + 8 + size > webp.size) break
            val payload = webp.copyOfRange(offset + 8, offset + 8 + size)
            when (fourCc) {
                "ALPH" -> alphaData = payload
                "VP8 " -> return ExtractedFrame("VP8 ", payload, alphaData, isLossless = false)
                "VP8L" -> return ExtractedFrame("VP8L", payload, null, isLossless = true)
            }
            offset += 8 + size + (size and 1)
        }
        throw IllegalArgumentException("Chunk VP8/VP8L tidak ditemukan dalam frame WebP.")
    }

    private fun writeChunk(out: ByteArrayOutputStream, fourCc: String, data: ByteArray) {
        out.write(fourCc.toByteArray(Charsets.US_ASCII), 0, 4)
        out.write(intToLE(data.size))
        out.write(data)
        if (data.size and 1 == 1) out.write(0)
    }

    private fun intToLE(value: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array()

    private fun readIntLE(bytes: ByteArray, offset: Int): Int =
        ByteBuffer.wrap(bytes, offset, 4).order(ByteOrder.LITTLE_ENDIAN).int

    private fun writeUInt16LE(dst: ByteArray, offset: Int, value: Int) {
        dst[offset] = (value and 0xFF).toByte()
        dst[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    }

    private fun writeUInt24LE(dst: ByteArray, offset: Int, value: Int) {
        dst[offset] = (value and 0xFF).toByte()
        dst[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        dst[offset + 2] = ((value ushr 16) and 0xFF).toByte()
    }

    private fun readUInt24LE(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16)
}
