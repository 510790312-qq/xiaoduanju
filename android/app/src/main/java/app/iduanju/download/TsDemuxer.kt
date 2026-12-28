package app.iduanju.download

/**
 * Minimal MPEG-TS demuxer for remuxing HLS segments into MP4 with MediaMuxer.
 * Pure JVM (no Android APIs): feed segment bytes in order, receive elementary-stream samples.
 *
 * Supported: H.264 (0x1B), H.265 (0x24) video; AAC-ADTS (0x0F) and MP3 (0x03/0x04) audio.
 * Anything else is reported through [TsTrackInfo.unsupported] so the caller can fail with a
 * clear message instead of producing a silent or broken file.
 */

internal enum class TsCodec { H264, H265, AAC, MP3, UNSUPPORTED }

internal data class TsTrackInfo(
    val pid: Int,
    val streamType: Int,
    val codec: TsCodec,
    val isVideo: Boolean,
    /** Human-readable codec name for unsupported-codec messages. */
    val label: String,
)

internal class TsSample(
    val isVideo: Boolean,
    /** Presentation time in microseconds, unwrapped 33-bit 90 kHz clock, not yet rebased. */
    val ptsUs: Long,
    /** Decode time in microseconds (== pts for audio and for video without B-frame reorder). */
    val dtsUs: Long,
    val keyFrame: Boolean,
    /** Length-prefixed NAL units for video (SPS/PPS/AUD stripped), raw frames for audio. */
    val data: ByteArray,
)

internal class VideoFormatInfo(
    val codec: TsCodec,
    val width: Int,
    val height: Int,
    /** SPS (H.264) or VPS+SPS+PPS (H.265), each with Annex-B start code, for MediaFormat csd-0. */
    val csd0: ByteArray,
    /** PPS with start code for H.264, null for H.265. */
    val csd1: ByteArray?,
)

internal class AudioFormatInfo(
    val codec: TsCodec,
    val sampleRate: Int,
    val channels: Int,
    /** AudioSpecificConfig for AAC, null for MP3. */
    val csd0: ByteArray?,
)

private fun streamTypeInfo(pid: Int, type: Int): TsTrackInfo? = when (type) {
    0x1B -> TsTrackInfo(pid, type, TsCodec.H264, true, "H.264")
    0x24 -> TsTrackInfo(pid, type, TsCodec.H265, true, "H.265")
    0x10 -> TsTrackInfo(pid, type, TsCodec.UNSUPPORTED, true, "MPEG-4 视频")
    0x02, 0x01 -> TsTrackInfo(pid, type, TsCodec.UNSUPPORTED, true, "MPEG-2 视频")
    0x42 -> TsTrackInfo(pid, type, TsCodec.UNSUPPORTED, true, "AVS 视频")
    0xD1 -> TsTrackInfo(pid, type, TsCodec.UNSUPPORTED, true, "AVS2 视频")
    0x0F -> TsTrackInfo(pid, type, TsCodec.AAC, false, "AAC")
    0x11 -> TsTrackInfo(pid, type, TsCodec.UNSUPPORTED, false, "AAC-LATM 音频")
    0x03, 0x04 -> TsTrackInfo(pid, type, TsCodec.MP3, false, "MP3")
    0x81, 0x87 -> TsTrackInfo(pid, type, TsCodec.UNSUPPORTED, false, "AC-3 音频")
    0x8A -> TsTrackInfo(pid, type, TsCodec.UNSUPPORTED, false, "DTS 音频")
    0x06 -> TsTrackInfo(pid, type, TsCodec.UNSUPPORTED, false, "私有流音频")
    else -> null // subtitles / data / DSM-CC etc. are not carried into the MP4
}

internal class TsDemuxer(private val onSample: (TsSample) -> Unit) {
    var videoTrack: TsTrackInfo? = null
        private set
    var audioTrack: TsTrackInfo? = null
        private set
    var videoFormat: VideoFormatInfo? = null
        private set
    var audioFormat: AudioFormatInfo? = null
        private set
    /** True once a PAT/PMT pair was seen. */
    var sawPmt: Boolean = false
        private set

    private var pmtPid = -1
    private var packetSize = 0 // 188, or 192/204 with a prefix/suffix
    private var syncOffset = 0
    private var leftover = ByteArray(0)

    private class PesAssembly {
        var pts90k: Long = -1
        var dts90k: Long = -1
        val buf = java.io.ByteArrayOutputStream()
        var started = false
    }

    private val assemblies = HashMap<Int, PesAssembly>()
    // 33-bit timestamp unwrap state per pid
    private val lastRawPts = HashMap<Int, Long>()
    private val ptsWrapBase = HashMap<Int, Long>()

    fun feed(data: ByteArray) {
        if (data.isEmpty()) return
        val bytes = if (leftover.isEmpty()) data else leftover + data
        if (packetSize == 0) detectPacketSize(bytes)
        if (packetSize == 0) { leftover = bytes; return }
        var pos = syncOffset
        // Resync if the stream lost alignment (e.g. a segment boundary cut mid-packet).
        if (pos + packetSize <= bytes.size && bytes[pos] != 0x47.toByte()) {
            var found = -1
            var i = 0
            while (i + packetSize <= bytes.size) {
                if (isTsSync(bytes, i, bytes.size)) { found = i; break }
                i++
            }
            if (found < 0) { leftover = bytes.copyOfRange(maxOf(0, bytes.size - packetSize), bytes.size); return }
            pos = found
        }
        while (pos + packetSize <= bytes.size) {
            if (bytes[pos] == 0x47.toByte()) handlePacket(bytes, pos)
            pos += packetSize
        }
        leftover = if (pos < bytes.size) bytes.copyOfRange(pos, bytes.size) else ByteArray(0)
    }

    /** Emits any PES still being assembled (end of stream). */
    fun flush() {
        for ((pid, asm) in assemblies) if (asm.started && asm.buf.size() > 0) emitPes(pid, asm)
        assemblies.clear()
    }

    private fun detectPacketSize(bytes: ByteArray) {
        for ((size, off) in listOf(188 to 0, 192 to 4, 204 to 0)) {
            if (bytes.size >= off + size * 2 && bytes[off] == 0x47.toByte() &&
                bytes[off + size] == 0x47.toByte()
            ) {
                packetSize = size; syncOffset = off; return
            }
        }
        if (bytes.size >= 188 && bytes[0] == 0x47.toByte()) { packetSize = 188; syncOffset = 0 }
    }

    private fun handlePacket(b: ByteArray, off: Int) {
        val pusi = (b[off + 1].toInt() and 0x40) != 0
        val pid = ((b[off + 1].toInt() and 0x1F) shl 8) or (b[off + 2].toInt() and 0xFF)
        val adaptation = (b[off + 3].toInt() shr 4) and 0x3
        var payloadOff = off + 4
        val packetEnd = off + 188
        if (adaptation == 0 || adaptation == 2) return // no payload
        if (adaptation == 3) {
            val afl = b[payloadOff].toInt() and 0xFF
            payloadOff += 1 + afl
            if (payloadOff >= packetEnd) return
        }
        when {
            pid == 0 -> parsePat(b, payloadOff, packetEnd, pusi)
            pid == pmtPid -> parsePmt(b, payloadOff, packetEnd, pusi)
            pid == videoTrack?.pid || pid == audioTrack?.pid ->
                handlePesPacket(pid, b, payloadOff, packetEnd, pusi)
        }
    }

    private fun sectionStart(b: ByteArray, off: Int, end: Int, pusi: Boolean): Int {
        if (!pusi) return -1 // sections we care about fit in one packet in practice
        val pointer = b[off].toInt() and 0xFF
        val start = off + 1 + pointer
        return if (start < end) start else -1
    }

    private fun parsePat(b: ByteArray, off: Int, end: Int, pusi: Boolean) {
        val s = sectionStart(b, off, end, pusi)
        if (s < 0 || s + 12 > end || b[s].toInt() != 0) return
        val sectionLength = ((b[s + 1].toInt() and 0x0F) shl 8) or (b[s + 2].toInt() and 0xFF)
        val sectionEnd = minOf(end, s + 3 + sectionLength - 4) // minus CRC
        var p = s + 8
        while (p + 4 <= sectionEnd) {
            val program = ((b[p].toInt() and 0xFF) shl 8) or (b[p + 1].toInt() and 0xFF)
            val pid = ((b[p + 2].toInt() and 0x1F) shl 8) or (b[p + 3].toInt() and 0xFF)
            if (program != 0) { pmtPid = pid; return }
            p += 4
        }
    }

    private fun parsePmt(b: ByteArray, off: Int, end: Int, pusi: Boolean) {
        val s = sectionStart(b, off, end, pusi)
        if (s < 0 || s + 12 > end || b[s].toInt() != 2) return
        val sectionLength = ((b[s + 1].toInt() and 0x0F) shl 8) or (b[s + 2].toInt() and 0xFF)
        val sectionEnd = minOf(end, s + 3 + sectionLength - 4)
        val programInfoLength = ((b[s + 10].toInt() and 0x0F) shl 8) or (b[s + 11].toInt() and 0xFF)
        var p = s + 12 + programInfoLength
        var video: TsTrackInfo? = null
        var audio: TsTrackInfo? = null
        while (p + 5 <= sectionEnd) {
            val type = b[p].toInt() and 0xFF
            val pid = ((b[p + 1].toInt() and 0x1F) shl 8) or (b[p + 2].toInt() and 0xFF)
            val esInfoLength = ((b[p + 3].toInt() and 0x0F) shl 8) or (b[p + 4].toInt() and 0xFF)
            val info = streamTypeInfo(pid, type)
            if (info != null) {
                if (info.isVideo) { if (video == null) video = info }
                else if (audio == null || (audio.codec == TsCodec.UNSUPPORTED && info.codec != TsCodec.UNSUPPORTED)) audio = info
            }
            p += 5 + esInfoLength
        }
        if (video != null || audio != null) {
            sawPmt = true
            // A discontinuity may renumber PIDs; follow the newest PMT, dropping stale assemblies.
            if (video?.pid != videoTrack?.pid) videoTrack?.let { assemblies.remove(it.pid) }
            if (audio?.pid != audioTrack?.pid) audioTrack?.let { assemblies.remove(it.pid) }
            if (video != null) videoTrack = video
            if (audio != null) audioTrack = audio
        }
    }

    private fun handlePesPacket(pid: Int, b: ByteArray, off: Int, end: Int, pusi: Boolean) {
        val asm = assemblies.getOrPut(pid) { PesAssembly() }
        if (pusi) {
            if (asm.started && asm.buf.size() > 0) emitPes(pid, asm)
            asm.buf.reset(); asm.started = false; asm.pts90k = -1; asm.dts90k = -1
            // PES header: 00 00 01 stream_id length(2) flags(2) header_data_length(1) [PTS/DTS]
            if (end - off < 9 || b[off].toInt() != 0 || b[off + 1].toInt() != 0 || b[off + 2].toInt() != 1) return
            val streamId = b[off + 3].toInt() and 0xFF
            if (streamId == 0xBC || streamId == 0xBE || streamId == 0xBF || streamId == 0xF0 ||
                streamId == 0xF1 || streamId == 0xFF || streamId == 0xF2 || streamId == 0xF8
            ) return // no PES header extension / no media payload we carry
            val ptsDtsFlags = (b[off + 7].toInt() shr 6) and 0x3
            val headerDataLength = b[off + 8].toInt() and 0xFF
            var p = off + 9
            if (ptsDtsFlags == 0x2 || ptsDtsFlags == 0x3) {
                if (p + 5 <= end) asm.pts90k = parseTimestamp(b, p)
                p += 5
                if (ptsDtsFlags == 0x3) {
                    if (p + 5 <= end) asm.dts90k = parseTimestamp(b, p)
                    p += 5
                }
            }
            val payloadStart = off + 9 + headerDataLength
            if (payloadStart >= end) { asm.started = true; return }
            asm.started = true
            asm.buf.write(b, payloadStart, end - payloadStart)
        } else if (asm.started) {
            asm.buf.write(b, off, end - off)
        }
    }

    private fun parseTimestamp(b: ByteArray, off: Int): Long {
        val v0 = b[off].toLong() and 0xFF
        val v1 = b[off + 1].toLong() and 0xFF
        val v2 = b[off + 2].toLong() and 0xFF
        val v3 = b[off + 3].toLong() and 0xFF
        val v4 = b[off + 4].toLong() and 0xFF
        return (((v0 shr 1) and 0x7) shl 30) or (v1 shl 22) or (((v2 shr 1) and 0x7F) shl 15) or
            (v3 shl 7) or ((v4 shr 1) and 0x7F)
    }

    private fun unwrap(pid: Int, raw: Long): Long {
        if (raw < 0) return -1
        val last = lastRawPts[pid]
        var base = ptsWrapBase[pid] ?: 0L
        if (last != null && raw < last - (1L shl 32)) base += 1L shl 33
        lastRawPts[pid] = raw
        ptsWrapBase[pid] = base
        return base + raw
    }

    private fun emitPes(pid: Int, asm: PesAssembly) {
        val data = asm.buf.toByteArray()
        val pts90k = unwrap(pid, asm.pts90k)
        val dts90k = if (asm.dts90k >= 0) unwrap(pid, asm.dts90k) else pts90k
        when (pid) {
            videoTrack?.pid -> emitVideo(data, pts90k, dts90k)
            audioTrack?.pid -> emitAudio(data, pts90k)
        }
    }

    private fun emitVideo(data: ByteArray, pts90k: Long, dts90k: Long) {
        val track = videoTrack ?: return
        if (track.codec != TsCodec.H264 && track.codec != TsCodec.H265) return
        val nals = splitAnnexB(data)
        if (nals.isEmpty()) return
        var keyFrame = false
        val out = java.io.ByteArrayOutputStream(data.size)
        for ((off, len) in nals) {
            if (len <= 0) continue
            val type = if (track.codec == TsCodec.H264) data[off].toInt() and 0x1F
            else (data[off].toInt() shr 1) and 0x3F
            when {
                track.codec == TsCodec.H264 && type == 7 -> captureSps(data, off, len)
                track.codec == TsCodec.H264 && type == 8 -> capturePps(data, off, len)
                track.codec == TsCodec.H264 && type == 9 -> Unit // AUD
                track.codec == TsCodec.H265 && type in 32..34 -> captureHevcParam(data, off, len, type)
                track.codec == TsCodec.H265 && type == 35 -> Unit // AUD
                else -> {
                    if (track.codec == TsCodec.H264 && type == 5) keyFrame = true
                    if (track.codec == TsCodec.H265 && type in 16..21) keyFrame = true
                    out.write((len ushr 24) and 0xFF); out.write((len ushr 16) and 0xFF)
                    out.write((len ushr 8) and 0xFF); out.write(len and 0xFF)
                    out.write(data, off, len)
                }
            }
        }
        if (out.size() == 0) return
        val ptsUs = if (pts90k >= 0) pts90k * 100 / 9 else 0L
        val dtsUs = if (dts90k >= 0) dts90k * 100 / 9 else ptsUs
        onSample(TsSample(true, ptsUs, dtsUs, keyFrame, out.toByteArray()))
    }

    // Parameter-set capture; the format is complete once SPS+PPS (H.264) or VPS+SPS+PPS (H.265) are known.
    private var sps: ByteArray? = null
    private var pps: ByteArray? = null
    private var vps: ByteArray? = null

    private fun withStartCode(data: ByteArray, off: Int, len: Int): ByteArray =
        byteArrayOf(0, 0, 0, 1) + data.copyOfRange(off, off + len)

    private fun captureSps(data: ByteArray, off: Int, len: Int) {
        if (sps == null) sps = withStartCode(data, off, len)
        publishH264Format()
    }

    private fun capturePps(data: ByteArray, off: Int, len: Int) {
        if (pps == null) pps = withStartCode(data, off, len)
        publishH264Format()
    }

    private fun publishH264Format() {
        val s = sps ?: return
        val p = pps ?: return
        if (videoFormat != null) return
        val dims = parseH264SpsDimensions(s, 4) ?: (0 to 0)
        videoFormat = VideoFormatInfo(TsCodec.H264, dims.first, dims.second, s, p)
    }

    private fun captureHevcParam(data: ByteArray, off: Int, len: Int, type: Int) {
        when (type) {
            32 -> if (vps == null) vps = withStartCode(data, off, len)
            33 -> if (sps == null) sps = withStartCode(data, off, len)
            34 -> if (pps == null) pps = withStartCode(data, off, len)
        }
        val v = vps; val s = sps; val p = pps
        if (v != null && s != null && p != null && videoFormat == null) {
            // Width/height come from the caller's stream metadata hint; the SPS in csd-0 carries them too.
            videoFormat = VideoFormatInfo(TsCodec.H265, 0, 0, v + s + p, null)
        }
    }

    private fun emitAudio(data: ByteArray, pts90k: Long) {
        val track = audioTrack ?: return
        var ptsUs = if (pts90k >= 0) pts90k * 100 / 9 else 0L
        when (track.codec) {
            TsCodec.AAC -> {
                var pos = 0
                while (pos + 7 <= data.size) {
                    val header = parseAdtsHeader(data, pos) ?: break
                    if (pos + header.frameLength > data.size) break
                    if (audioFormat == null) {
                        audioFormat = AudioFormatInfo(
                            TsCodec.AAC, header.sampleRate, header.channels,
                            aacAudioSpecificConfig(header.profile, header.sampleRateIndex, header.channels),
                        )
                    }
                    val payloadOff = pos + header.headerLength
                    val payloadLen = header.frameLength - header.headerLength
                    if (payloadLen > 0) {
                        onSample(TsSample(false, ptsUs, ptsUs, true, data.copyOfRange(payloadOff, payloadOff + payloadLen)))
                    }
                    ptsUs += 1024L * 1_000_000L / header.sampleRate
                    pos += header.frameLength
                }
            }
            TsCodec.MP3 -> {
                var pos = 0
                while (pos + 4 <= data.size) {
                    val header = parseMp3Header(data, pos) ?: break
                    if (pos + header.frameLength > data.size) break
                    if (audioFormat == null) {
                        audioFormat = AudioFormatInfo(TsCodec.MP3, header.sampleRate, header.channels, null)
                    }
                    onSample(TsSample(false, ptsUs, ptsUs, true, data.copyOfRange(pos, pos + header.frameLength)))
                    ptsUs += header.samplesPerFrame.toLong() * 1_000_000L / header.sampleRate
                    pos += header.frameLength
                }
            }
            else -> Unit
        }
    }
}

// ── elementary-stream helpers (pure, unit-tested) ────────────────────────────────────────────────

/** Annex-B NAL units as (offset, length) pairs, start codes excluded, trailing zero bytes trimmed. */
internal fun splitAnnexB(data: ByteArray): List<Pair<Int, Int>> {
    val starts = ArrayList<Pair<Int, Int>>() // start-code offset, payload offset
    var i = 0
    while (i + 3 <= data.size) {
        if (data[i].toInt() == 0 && data[i + 1].toInt() == 0) {
            if (data[i + 2].toInt() == 1) { starts += i to i + 3; i += 3; continue }
            if (i + 4 <= data.size && data[i + 2].toInt() == 0 && data[i + 3].toInt() == 1) {
                starts += i to i + 4; i += 4; continue
            }
        }
        i++
    }
    return starts.mapIndexed { index, (_, payloadOff) ->
        val nextStart = starts.getOrNull(index + 1)?.first ?: data.size
        var end = nextStart
        while (end > payloadOff && data[end - 1].toInt() == 0) end--
        payloadOff to (end - payloadOff)
    }.filter { it.second > 0 }
}

internal class AdtsHeader(
    val profile: Int, // AudioObjectType (AAC LC = 2)
    val sampleRateIndex: Int,
    val sampleRate: Int,
    val channels: Int,
    val frameLength: Int,
    val headerLength: Int,
)

private val AAC_SAMPLE_RATES = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)

internal fun parseAdtsHeader(data: ByteArray, off: Int): AdtsHeader? {
    if (off + 7 > data.size) return null
    val b0 = data[off].toInt() and 0xFF
    val b1 = data[off + 1].toInt() and 0xFF
    if (b0 != 0xFF || (b1 and 0xF0) != 0xF0) return null
    if ((b1 shr 1) and 0x3 != 0) return null // layer must be 0
    val protectionAbsent = b1 and 0x1
    val profile = ((data[off + 2].toInt() shr 6) and 0x3) + 1
    val srIndex = (data[off + 2].toInt() shr 2) and 0xF
    if (srIndex >= AAC_SAMPLE_RATES.size) return null
    val channels = ((data[off + 2].toInt() and 0x1) shl 2) or ((data[off + 3].toInt() shr 6) and 0x3)
    if (channels == 0) return null
    val frameLength = ((data[off + 3].toInt() and 0x3) shl 11) or
        ((data[off + 4].toInt() and 0xFF) shl 3) or ((data[off + 5].toInt() shr 5) and 0x7)
    val headerLength = if (protectionAbsent == 1) 7 else 9
    if (frameLength < headerLength) return null
    return AdtsHeader(profile, srIndex, AAC_SAMPLE_RATES[srIndex], channels, frameLength, headerLength)
}

internal fun aacAudioSpecificConfig(profile: Int, sampleRateIndex: Int, channels: Int): ByteArray {
    val v = (profile shl 11) or (sampleRateIndex shl 7) or (channels shl 3)
    return byteArrayOf((v shr 8).toByte(), v.toByte())
}

internal class Mp3Header(val sampleRate: Int, val channels: Int, val frameLength: Int, val samplesPerFrame: Int)

internal fun parseMp3Header(data: ByteArray, off: Int): Mp3Header? {
    if (off + 4 > data.size) return null
    val h = ((data[off].toInt() and 0xFF) shl 24) or ((data[off + 1].toInt() and 0xFF) shl 16) or
        ((data[off + 2].toInt() and 0xFF) shl 8) or (data[off + 3].toInt() and 0xFF)
    if ((h ushr 21) and 0x7FF != 0x7FF) return null
    val version = (h ushr 19) and 0x3 // 3=MPEG1, 2=MPEG2, 0=MPEG2.5
    if (version == 1) return null
    val layer = (h ushr 17) and 0x3 // 1=Layer III
    if (layer != 1) return null
    val bitrateIndex = (h ushr 12) and 0xF
    val srIndex = (h ushr 10) and 0x3
    if (bitrateIndex == 0 || bitrateIndex == 15 || srIndex == 3) return null
    val padding = (h ushr 9) and 0x1
    val channelMode = (h ushr 6) and 0x3
    val bitratesV1 = intArrayOf(0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320)
    val bitratesV2 = intArrayOf(0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160)
    val bitrateKbps = if (version == 3) bitratesV1[bitrateIndex] else bitratesV2[bitrateIndex]
    val sampleRate = when (version) {
        3 -> intArrayOf(44100, 48000, 32000)[srIndex]
        2 -> intArrayOf(22050, 24000, 16000)[srIndex]
        else -> intArrayOf(11025, 12000, 8000)[srIndex]
    }
    val coefficient = if (version == 3) 144 else 72
    val frameLength = coefficient * bitrateKbps * 1000 / sampleRate + padding
    if (frameLength < 4) return null
    return Mp3Header(sampleRate, if (channelMode == 3) 1 else 2, frameLength, if (version == 3) 1152 else 576)
}

/** Width/height from an H.264 SPS NAL unit (payload at [off], emulation-prevention bytes handled). */
internal fun parseH264SpsDimensions(data: ByteArray, off: Int): Pair<Int, Int>? {
    // Remove emulation prevention (00 00 03 → 00 00).
    val rbsp = java.io.ByteArrayOutputStream()
    var zeros = 0
    for (i in off until data.size) {
        val byte = data[i].toInt() and 0xFF
        if (zeros >= 2 && byte == 3) { zeros = 0; continue }
        rbsp.write(byte)
        zeros = if (byte == 0) zeros + 1 else 0
    }
    val bytes = rbsp.toByteArray()
    if (bytes.size < 4) return null
    val reader = BitReader(bytes, 4) // skip NAL header + profile/compat/level
    return runCatching {
        reader.ue() // sps id
        val profileIdc = bytes[1].toInt() and 0xFF
        var chromaFormat = 1
        if (profileIdc in intArrayOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)) {
            chromaFormat = reader.ue()
            if (chromaFormat == 3) reader.bit() // separate colour plane
            reader.ue() // bit depth luma - 8
            reader.ue() // bit depth chroma - 8
            reader.bit() // qpprime y zero transform bypass
            if (reader.bit() == 1) { // seq scaling matrix present
                val count = if (chromaFormat != 3) 8 else 12
                repeat(count) { if (reader.bit() == 1) skipScalingList(reader, if (it < 6) 16 else 64) }
            }
        }
        reader.ue() // log2 max frame num - 4
        val pocType = reader.ue()
        if (pocType == 0) reader.ue()
        else if (pocType == 1) {
            reader.bit(); reader.se(); reader.se()
            repeat(reader.ue()) { reader.se() }
        }
        reader.ue() // max num ref frames
        reader.bit() // gaps in frame num allowed
        val widthMbs = reader.ue() + 1
        val heightMapUnits = reader.ue() + 1
        val frameMbsOnly = reader.bit()
        if (frameMbsOnly == 0) reader.bit() // mb adaptive frame field
        reader.bit() // direct 8x8 inference
        var cropLeft = 0; var cropRight = 0; var cropTop = 0; var cropBottom = 0
        if (reader.bit() == 1) {
            cropLeft = reader.ue(); cropRight = reader.ue(); cropTop = reader.ue(); cropBottom = reader.ue()
        }
        val subWidth = if (chromaFormat == 1 || chromaFormat == 2) 2 else 1
        val subHeight = if (chromaFormat == 1) 2 else 1
        val cropUnitX = if (chromaFormat == 0) 1 else subWidth
        val cropUnitY = if (chromaFormat == 0) 2 - frameMbsOnly else subHeight * (2 - frameMbsOnly)
        val width = widthMbs * 16 - (cropLeft + cropRight) * cropUnitX
        val height = (2 - frameMbsOnly) * heightMapUnits * 16 - (cropTop + cropBottom) * cropUnitY
        if (width > 0 && height > 0) width to height else null
    }.getOrNull()
}

private fun skipScalingList(reader: BitReader, size: Int) {
    var lastScale = 8
    var nextScale = 8
    repeat(size) {
        if (nextScale != 0) {
            val delta = reader.se()
            nextScale = (lastScale + delta + 256) % 256
        }
        lastScale = if (nextScale == 0) lastScale else nextScale
    }
}

private class BitReader(private val data: ByteArray, private var bytePos: Int) {
    private var bitPos = 0
    fun bit(): Int {
        if (bytePos >= data.size) throw IndexOutOfBoundsException()
        val v = (data[bytePos].toInt() shr (7 - bitPos)) and 1
        if (++bitPos == 8) { bitPos = 0; bytePos++ }
        return v
    }
    fun ue(): Int {
        var zeros = 0
        while (bit() == 0) { zeros++; if (zeros > 31) throw IllegalStateException() }
        var value = 1
        repeat(zeros) { value = (value shl 1) or bit() }
        return value - 1
    }
    fun se(): Int {
        val v = ue()
        return if (v % 2 == 0) -(v / 2) else (v + 1) / 2
    }
}
