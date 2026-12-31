package com.example.engine.media

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure-JVM RFC 7845 / RFC 3533 Ogg/Opus muxer.
 * Wraps raw Opus TOC packets into a WhatsApp-compliant `audio/ogg; codecs=opus` container
 * with valid OpusHead, OpusTags, 255-lacing segment tables, and Ogg CRC-32 checksums.
 */
object OggOpusWriter {

    data class OpusPacket(
        val bytes: ByteArray,
        val samplesAt48k: Int = 960
    )

    private val OGG_CRC_TABLE: IntArray by lazy {
        IntArray(256) { i ->
            var r = i shl 24
            repeat(8) {
                r = if ((r and 0x80000000.toInt()) != 0) {
                    (r shl 1) xor 0x04C11DB7
                } else {
                    r shl 1
                }
            }
            r
        }
    }

    fun computeOggCrc32(data: ByteArray): Int {
        var crc = 0
        for (b in data) {
            val idx = ((crc ushr 24) xor (b.toInt() and 0xFF)) and 0xFF
            crc = (crc shl 8) xor OGG_CRC_TABLE[idx]
        }
        return crc
    }

    fun buildOpusHead(inputSampleRateHz: Int = 48_000, channels: Int = 1, preSkip: Int = 312): ByteArray {
        val buf = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("OpusHead".toByteArray(Charsets.US_ASCII))
        buf.put(1.toByte()) // Version 1
        buf.put(channels.coerceIn(1, 2).toByte())
        buf.putShort(preSkip.toShort())
        buf.putInt(inputSampleRateHz.coerceAtLeast(8000))
        buf.putShort(0.toShort()) // Output gain 0 dB
        buf.put(0.toByte()) // Channel mapping family 0 (mono/stereo)
        return buf.array()
    }

    fun buildOpusTags(vendor: String = "NEXUS"): ByteArray {
        val vBytes = vendor.toByteArray(Charsets.UTF_8)
        val buf = ByteBuffer.allocate(8 + 4 + vBytes.size + 4).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("OpusTags".toByteArray(Charsets.US_ASCII))
        buf.putInt(vBytes.size)
        buf.put(vBytes)
        buf.putInt(0) // user comment list length = 0
        return buf.array()
    }

    fun muxOpusPackets(
        packets: List<OpusPacket>,
        inputSampleRateHz: Int = 48_000,
        channels: Int = 1,
        serialNumber: Int = 0x4E455853
    ): ByteArray {
        val out = ByteArrayOutputStream()
        var seq = 0

        // Page 0: OpusHead (BOS)
        out.write(
            buildOggPage(
                headerType = 0x02,
                granulePos = 0L,
                serialNumber = serialNumber,
                pageSequence = seq++,
                packets = listOf(buildOpusHead(inputSampleRateHz, channels))
            )
        )
        // Page 1: OpusTags
        out.write(
            buildOggPage(
                headerType = 0x00,
                granulePos = 0L,
                serialNumber = serialNumber,
                pageSequence = seq++,
                packets = listOf(buildOpusTags("NEXUS"))
            )
        )

        if (packets.isEmpty()) {
            // Empty EOS audio page if no packets supplied
            out.write(
                buildOggPage(
                    headerType = 0x04,
                    granulePos = 0L,
                    serialNumber = serialNumber,
                    pageSequence = seq,
                    packets = emptyList()
                )
            )
            return out.toByteArray()
        }

        // Batch up to 20 Opus frames (~400ms) per Ogg page
        val chunkSize = 20
        var granule = 0L
        var idx = 0
        while (idx < packets.size) {
            val end = min(packets.size, idx + chunkSize)
            val slice = packets.subList(idx, end)
            for (pkt in slice) {
                granule += pkt.samplesAt48k.coerceAtLeast(120)
            }
            val isLast = end >= packets.size
            val headerType = if (isLast) 0x04 else 0x00
            out.write(
                buildOggPage(
                    headerType = headerType,
                    granulePos = granule,
                    serialNumber = serialNumber,
                    pageSequence = seq++,
                    packets = slice.map { it.bytes }
                )
            )
            idx = end
        }
        return out.toByteArray()
    }

    private fun buildOggPage(
        headerType: Int,
        granulePos: Long,
        serialNumber: Int,
        pageSequence: Int,
        packets: List<ByteArray>
    ): ByteArray {
        val segments = mutableListOf<Int>()
        for (pkt in packets) {
            var remaining = pkt.size
            while (remaining >= 255) {
                segments.add(255)
                remaining -= 255
            }
            segments.add(remaining)
        }
        val bodySize = packets.sumOf { it.size }
        val totalHeader = 27 + segments.size
        val page = ByteArray(totalHeader + bodySize)
        val bb = ByteBuffer.wrap(page).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("OggS".toByteArray(Charsets.US_ASCII))
        bb.put(0.toByte()) // stream_structure_version
        bb.put((headerType and 0xFF).toByte())
        bb.putLong(granulePos)
        bb.putInt(serialNumber)
        bb.putInt(pageSequence)
        bb.putInt(0) // CRC placeholder at offset 22
        bb.put((segments.size and 0xFF).toByte())
        for (seg in segments) {
            bb.put((seg and 0xFF).toByte())
        }
        var cursor = totalHeader
        for (pkt in packets) {
            System.arraycopy(pkt, 0, page, cursor, pkt.size)
            cursor += pkt.size
        }
        val crc = computeOggCrc32(page)
        ByteBuffer.wrap(page, 22, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(crc)
        return page
    }
}

/**
 * Transcodes any video/audio source (AAC, MP3, WAV, M4A, Opus, MP4) into a compact
 * WhatsApp-compliant `audio/ogg; codecs=opus` (Ogg/Opus 48kHz mono) file up to 60s.
 */
object OggOpusTranscoder {

    data class OggAudioResult(
        val file: File,
        val mimeType: String,
        val sizeBytes: Long,
        val durationSeconds: Int,
        val isOggOpus: Boolean
    )

    suspend fun transcodeToOggOpus(
        inputFile: File,
        outputOggFile: File,
        maxDurationMs: Long = 60_000L
    ): OggAudioResult? = withContext(Dispatchers.IO) {
        val clampedMaxMs = maxDurationMs.coerceIn(500L, 60_000L)
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(inputFile.absolutePath)
            var trackIndex = -1
            var trackFormat: MediaFormat? = null
            var trackMime = ""
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty().lowercase()
                if (mime.startsWith("audio/")) {
                    trackIndex = i
                    trackFormat = fmt
                    trackMime = mime
                    break
                }
            }
            if (trackIndex < 0 || trackFormat == null) return@withContext null

            val trackDurUs = if (trackFormat.containsKey(MediaFormat.KEY_DURATION)) {
                trackFormat.getLong(MediaFormat.KEY_DURATION)
            } else {
                clampedMaxMs * 1000L
            }
            val effectiveDurSec = ceil(min(trackDurUs, clampedMaxMs * 1000L) / 1_000_000.0)
                .toInt()
                .coerceIn(1, 60)

            // Fast remux if already Opus and API >= Q
            if (trackMime.contains("opus") && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                extractor.selectTrack(trackIndex)
                val muxer = MediaMuxer(outputOggFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG)
                var started = false
                try {
                    val outTrack = muxer.addTrack(trackFormat)
                    muxer.start()
                    started = true
                    val buf = ByteBuffer.allocate(256 * 1024)
                    val info = MediaCodec.BufferInfo()
                    val maxUs = clampedMaxMs * 1000L
                    var wrote = 0
                    while (true) {
                        if (extractor.sampleTrackIndex < 0) break
                        val ts = extractor.sampleTime
                        if (ts > maxUs) break
                        val sz = extractor.readSampleData(buf, 0)
                        if (sz < 0) break
                        info.offset = 0
                        info.size = sz
                        info.presentationTimeUs = ts.coerceAtLeast(0L)
                        info.flags = extractor.sampleFlags
                        muxer.writeSampleData(outTrack, buf, info)
                        wrote++
                        extractor.advance()
                    }
                    if (started) muxer.stop()
                    started = false
                    if (wrote > 0 && outputOggFile.exists() && outputOggFile.length() > 64L) {
                        return@withContext OggAudioResult(
                            file = outputOggFile,
                            mimeType = "audio/ogg; codecs=opus",
                            sizeBytes = outputOggFile.length(),
                            durationSeconds = effectiveDurSec,
                            isOggOpus = true
                        )
                    }
                } catch (_: Exception) {
                    if (started) try { muxer.stop() } catch (_: Exception) {}
                } finally {
                    try { muxer.release() } catch (_: Exception) {}
                }
            }

            // Full decode -> 48kHz mono PCM -> Opus MediaCodec -> RFC 7845 OggOpusWriter
            val pcm48kMono = decodeTrackTo48kMonoPcm(inputFile, trackIndex, trackFormat, trackMime, clampedMaxMs)
            if (pcm48kMono != null && pcm48kMono.isNotEmpty()) {
                val opusPackets = encodePcm48kMonoToOpus(pcm48kMono)
                if (opusPackets.isNotEmpty()) {
                    val oggBytes = OggOpusWriter.muxOpusPackets(
                        packets = opusPackets,
                        inputSampleRateHz = 48_000,
                        channels = 1
                    )
                    outputOggFile.parentFile?.mkdirs()
                    FileOutputStream(outputOggFile).use { it.write(oggBytes) }
                    val sec = ceil(pcm48kMono.size / 48_000.0).toInt().coerceIn(1, 60)
                    return@withContext OggAudioResult(
                        file = outputOggFile,
                        mimeType = "audio/ogg; codecs=opus",
                        sizeBytes = outputOggFile.length(),
                        durationSeconds = sec,
                        isOggOpus = true
                    )
                }
            }
            null
        } catch (_: Exception) {
            null
        } finally {
            try { extractor.release() } catch (_: Exception) {}
        }
    }

    private fun decodeTrackTo48kMonoPcm(
        inputFile: File,
        trackIndex: Int,
        trackFormat: MediaFormat,
        trackMime: String,
        maxDurationMs: Long
    ): ShortArray? {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        try {
            extractor.setDataSource(inputFile.absolutePath)
            extractor.selectTrack(trackIndex)
            decoder = MediaCodec.createDecoderByType(trackMime)
            decoder.configure(trackFormat, null, null, 0)
            decoder.start()

            var srcRate = if (trackFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                trackFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            } else {
                44100
            }
            var srcChannels = if (trackFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                trackFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            } else {
                1
            }

            val monoAccumulator = ShortArrayBuilder(initialCapacity = (maxDurationMs.toInt() * 48).coerceAtLeast(48_000))
            val info = MediaCodec.BufferInfo()
            val maxUs = maxDurationMs * 1000L
            var sawInputEos = false
            var sawOutputEos = false

            while (!sawOutputEos) {
                if (!sawInputEos) {
                    val inIdx = decoder.dequeueInputBuffer(10_000L)
                    if (inIdx >= 0) {
                        val inBuf = decoder.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            val ts = extractor.sampleTime
                            val sz = if (ts > maxUs) -1 else extractor.readSampleData(inBuf, 0)
                            if (sz < 0) {
                                decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                sawInputEos = true
                            } else {
                                decoder.queueInputBuffer(inIdx, 0, sz, max(0L, ts), extractor.sampleFlags)
                                extractor.advance()
                            }
                        }
                    }
                }

                val outIdx = decoder.dequeueOutputBuffer(info, 10_000L)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val fmt = decoder.outputFormat
                        if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            srcRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        }
                        if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            srcChannels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        }
                    }
                    outIdx >= 0 -> {
                        val outBuf = decoder.getOutputBuffer(outIdx)
                        if (outBuf != null && info.size > 0 && info.presentationTimeUs <= maxUs + 50_000L) {
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            val sb = outBuf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                            val sampleCount = sb.remaining()
                            val frameCount = sampleCount / max(1, srcChannels)
                            val temp = ShortArray(sampleCount)
                            sb.get(temp)
                            for (f in 0 until frameCount) {
                                if (srcChannels == 1) {
                                    monoAccumulator.add(temp[f])
                                } else {
                                    var sum = 0
                                    val base = f * srcChannels
                                    for (c in 0 until srcChannels) {
                                        sum += temp[base + c].toInt()
                                    }
                                    monoAccumulator.add((sum / srcChannels).toShort())
                                }
                            }
                        }
                        decoder.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            sawOutputEos = true
                        }
                    }
                }
            }

            val rawMono = monoAccumulator.toArray()
            if (rawMono.isEmpty()) return null
            return if (srcRate == 48_000) rawMono else resampleLinear(rawMono, srcRate, 48_000)
        } catch (_: Exception) {
            return null
        } finally {
            try { decoder?.stop() } catch (_: Exception) {}
            try { decoder?.release() } catch (_: Exception) {}
            try { extractor.release() } catch (_: Exception) {}
        }
    }

    private fun encodePcm48kMonoToOpus(pcm: ShortArray): List<OggOpusWriter.OpusPacket> {
        var encoder: MediaCodec? = null
        try {
            encoder = MediaCodec.createEncoderByType("audio/opus")
            val format = MediaFormat.createAudioFormat("audio/opus", 48_000, 1).apply {
                setInteger(MediaFormat.KEY_BIT_RATE, 24_000)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16 * 1024)
                }
                setInteger(MediaFormat.KEY_PCM_ENCODING, android.media.AudioFormat.ENCODING_PCM_16BIT)
            }
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()

            val packets = mutableListOf<OggOpusWriter.OpusPacket>()
            val info = MediaCodec.BufferInfo()
            val samplesPerChunk = 960 // 20 ms at 48 kHz
            var cursor = 0
            var inputDone = false
            var outputDone = false
            var lastPtsUs = 0L

            while (!outputDone) {
                if (!inputDone) {
                    val inIdx = encoder.dequeueInputBuffer(10_000L)
                    if (inIdx >= 0) {
                        val inBuf = encoder.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            inBuf.clear()
                            if (cursor >= pcm.size) {
                                encoder.queueInputBuffer(inIdx, 0, 0, (cursor * 1_000_000L) / 48_000L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                val maxSamples = min(samplesPerChunk, inBuf.remaining() / 2)
                                val take = min(maxSamples, pcm.size - cursor)
                                inBuf.order(ByteOrder.LITTLE_ENDIAN)
                                for (i in 0 until take) {
                                    inBuf.putShort(pcm[cursor + i])
                                }
                                val ptsUs = (cursor * 1_000_000L) / 48_000L
                                cursor += take
                                encoder.queueInputBuffer(inIdx, 0, take * 2, ptsUs, 0)
                            }
                        }
                    }
                }

                val outIdx = encoder.dequeueOutputBuffer(info, 10_000L)
                if (outIdx >= 0) {
                    val outBuf = encoder.getOutputBuffer(outIdx)
                    val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    if (outBuf != null && info.size > 0 && !isConfig) {
                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)
                        val bytes = ByteArray(info.size)
                        outBuf.get(bytes)
                        // Filter out empty or CSD frames masquerading without valid TOC byte
                        val deltaUs = (info.presentationTimeUs - lastPtsUs).coerceAtLeast(20_000L)
                        lastPtsUs = info.presentationTimeUs
                        val pktSamples = ((deltaUs * 48L) / 1_000L).toInt().coerceIn(480, 2880)
                        packets.add(OggOpusWriter.OpusPacket(bytes = bytes, samplesAt48k = if (packets.isEmpty()) 960 else pktSamples))
                    }
                    encoder.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outputDone = true
                    }
                }
            }
            return packets
        } catch (_: Exception) {
            return emptyList()
        } finally {
            try { encoder?.stop() } catch (_: Exception) {}
            try { encoder?.release() } catch (_: Exception) {}
        }
    }

    private fun resampleLinear(input: ShortArray, srcRate: Int, dstRate: Int): ShortArray {
        if (input.isEmpty() || srcRate <= 0 || srcRate == dstRate) return input
        val outLen = ((input.size.toLong() * dstRate) / srcRate).toInt().coerceAtLeast(1)
        val out = ShortArray(outLen)
        val ratio = srcRate.toDouble() / dstRate.toDouble()
        for (i in 0 until outLen) {
            val pos = i * ratio
            val idx0 = pos.toInt().coerceIn(0, input.lastIndex)
            val idx1 = (idx0 + 1).coerceIn(0, input.lastIndex)
            val frac = pos - idx0
            val sample = input[idx0] * (1.0 - frac) + input[idx1] * frac
            out[i] = sample.roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        return out
    }

    private class ShortArrayBuilder(initialCapacity: Int) {
        private var buf = ShortArray(initialCapacity.coerceAtLeast(1024))
        private var size = 0

        fun add(v: Short) {
            if (size == buf.size) {
                buf = buf.copyOf((buf.size * 3) / 2)
            }
            buf[size++] = v
        }

        fun toArray(): ShortArray = buf.copyOf(size)
    }
}
