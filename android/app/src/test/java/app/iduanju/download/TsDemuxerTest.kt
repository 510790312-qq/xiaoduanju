package app.iduanju.download

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TsDemuxerTest {

    // Real SPS/PPS from an ffmpeg libx264 320x240 stream.
    private val sps = hex("6764000cacd94141fb011000000300100000030140f1429960")
    private val pps = hex("68ebe3cb22c0")

    private fun hex(s: String): ByteArray =
        ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    @Test
    fun spsDimensions() {
        assertEquals(320 to 240, parseH264SpsDimensions(sps, 0))
    }

    @Test
    fun splitAnnexBTrimsStartCodes() {
        val data = byteArrayOf(0, 0, 0, 1, 0x67, 1, 2, 0, 0, 1, 0x68, 3, 0, 0, 0)
        val nals = splitAnnexB(data)
        assertEquals(2, nals.size)
        assertEquals(4 to 3, nals[0])
        assertEquals(10 to 2, nals[1])
    }

    @Test
    fun adtsHeaderAndConfig() {
        // AAC LC, 48 kHz (index 3), stereo, frame length 20.
        val frame = adtsFrame(profile = 2, srIndex = 3, channels = 2, payload = ByteArray(13) { 0x55 })
        val header = parseAdtsHeader(frame, 0)
        assertNotNull(header)
        assertEquals(2, header!!.profile)
        assertEquals(48000, header.sampleRate)
        assertEquals(2, header.channels)
        assertEquals(20, header.frameLength)
        // AudioSpecificConfig: profile(5) | srIndex(4) | channels(4) | pad(3)
        assertArrayEquals(byteArrayOf(0x11, 0x90.toByte()), aacAudioSpecificConfig(2, 3, 2))
    }

    @Test
    fun mp3Header() {
        // MPEG1 Layer III, 128 kbps, 44.1 kHz, stereo: FF FB 90 00
        val header = parseMp3Header(byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0), 0)
        assertNotNull(header)
        assertEquals(44100, header!!.sampleRate)
        assertEquals(2, header.channels)
        assertEquals(417, header.frameLength)
    }

    @Test
    fun demuxesRealFfmpegTs() {
        val bytes = javaClass.getResourceAsStream("/download/h264-aac.ts")!!.readBytes()
        val samples = ArrayList<TsSample>()
        val demuxer = TsDemuxer { samples += it }
        // Feed in odd-sized chunks to exercise packet reassembly across boundaries.
        var pos = 0
        while (pos < bytes.size) {
            val end = minOf(bytes.size, pos + 1000)
            demuxer.feed(bytes.copyOfRange(pos, end))
            pos = end
        }
        demuxer.flush()
        assertTrue(demuxer.sawPmt)
        assertEquals(TsCodec.H264, demuxer.videoTrack?.codec)
        assertEquals(TsCodec.AAC, demuxer.audioTrack?.codec)
        val videoFormat = demuxer.videoFormat
        assertNotNull(videoFormat)
        assertEquals(320, videoFormat!!.width)
        assertEquals(240, videoFormat.height)
        val audioFormat = demuxer.audioFormat
        assertNotNull(audioFormat)
        assertEquals(44100, audioFormat!!.sampleRate)
        val video = samples.filter { it.isVideo }
        val audio = samples.filter { !it.isVideo }
        assertEquals(10, video.size) // 1 s at 10 fps
        assertTrue(video.first().keyFrame)
        assertTrue(audio.size in 40..50) // ~1 s of AAC frames
        // Video samples are length-prefixed NAL units without SPS/PPS/AUD.
        val first = video.first().data
        val nalLength = ((first[0].toInt() and 0xFF) shl 24) or ((first[1].toInt() and 0xFF) shl 16) or
            ((first[2].toInt() and 0xFF) shl 8) or (first[3].toInt() and 0xFF)
        assertTrue(nalLength > 0 && nalLength <= first.size - 4)
        // SEI may precede the IDR; SPS/PPS/AUD must be gone and an IDR present.
        val nalTypes = ArrayList<Int>()
        var offset = 0
        while (offset + 4 < first.size) {
            val length = ((first[offset].toInt() and 0xFF) shl 24) or
                ((first[offset + 1].toInt() and 0xFF) shl 16) or
                ((first[offset + 2].toInt() and 0xFF) shl 8) or (first[offset + 3].toInt() and 0xFF)
            if (length <= 0 || offset + 4 + length > first.size) break
            nalTypes += first[offset + 4].toInt() and 0x1F
            offset += 4 + length
        }
        assertTrue(5 in nalTypes)
        assertTrue(nalTypes.none { it == 7 || it == 8 || it == 9 })
        // Timestamps increase in decode order and span about a second.
        val dts = video.map { it.dtsUs }
        assertEquals(dts.sorted(), dts)
        assertTrue(video.last().ptsUs - video.first().ptsUs in 800_000..1_100_000)
        assertTrue(audio.all { it.data.isNotEmpty() })
    }

    @Test
    fun demuxesSyntheticTsWithDiscontinuityPids() {
        val samples = ArrayList<TsSample>()
        val demuxer = TsDemuxer { samples += it }
        demuxer.feed(patPmt(videoPid = 0x100, audioPid = 0x101))
        val idr = annexB(byteArrayOf(0x09, 0x10.toByte())) + annexB(sps) + annexB(pps) +
            annexB(byteArrayOf(0x65, 0x88.toByte(), 0x84.toByte(), 0x21))
        demuxer.feed(pesPackets(pid = 0x100, streamId = 0xE0, pts90k = 90_000, payload = idr))
        val aac = adtsFrame(2, 3, 2, ByteArray(20) { 1 }) + adtsFrame(2, 3, 2, ByteArray(20) { 2 })
        demuxer.feed(pesPackets(pid = 0x101, streamId = 0xC0, pts90k = 90_000, payload = aac))
        val pFrame = annexB(byteArrayOf(0x41, 0x9A.toByte(), 0x22))
        demuxer.feed(pesPackets(pid = 0x100, streamId = 0xE0, pts90k = 93_600, payload = pFrame))
        demuxer.flush()

        assertEquals(320, demuxer.videoFormat?.width)
        assertEquals(48000, demuxer.audioFormat?.sampleRate)
        val video = samples.filter { it.isVideo }
        val audio = samples.filter { !it.isVideo }
        assertEquals(2, video.size)
        assertTrue(video[0].keyFrame)
        assertFalse(video[1].keyFrame)
        assertEquals(1_000_000L, video[0].ptsUs)
        assertEquals(2, audio.size)
        assertEquals(1_000_000L, audio[0].ptsUs)
        // Second AAC frame advances by 1024 samples at 48 kHz.
        assertEquals(1_000_000L + 1024L * 1_000_000L / 48000L, audio[1].ptsUs)
        // SPS/PPS/AUD stripped: only the IDR NAL remains, length-prefixed.
        assertEquals(4 + 4, video[0].data.size)
        assertEquals(0x65.toByte(), video[0].data[4])
    }

    @Test
    fun unsupportedCodecsAreReported() {
        val demuxer = TsDemuxer { }
        demuxer.feed(patPmt(videoPid = 0x100, audioPid = 0x101, videoType = 0x10, audioType = 0x81))
        assertEquals(TsCodec.UNSUPPORTED, demuxer.videoTrack?.codec)
        assertEquals("MPEG-4 视频", demuxer.videoTrack?.label)
        assertEquals(TsCodec.UNSUPPORTED, demuxer.audioTrack?.codec)
        assertEquals("AC-3 音频", demuxer.audioTrack?.label)
    }

    // ── synthetic TS builders ────────────────────────────────────────────────────────────────────

    private fun annexB(nal: ByteArray): ByteArray = byteArrayOf(0, 0, 0, 1) + nal

    private fun adtsFrame(profile: Int, srIndex: Int, channels: Int, payload: ByteArray): ByteArray {
        val frameLength = 7 + payload.size
        val header = ByteArray(7)
        header[0] = 0xFF.toByte()
        header[1] = 0xF1.toByte() // no CRC
        header[2] = (((profile - 1) shl 6) or (srIndex shl 2) or (channels shr 2)).toByte()
        header[3] = (((channels and 0x3) shl 6) or (frameLength shr 11)).toByte()
        header[4] = (frameLength shr 3).toByte()
        header[5] = (((frameLength and 0x7) shl 5) or 0x1F).toByte()
        header[6] = 0xFC.toByte()
        return header + payload
    }

    private fun tsPacket(pid: Int, pusi: Boolean, payload: ByteArray, padToFull: Boolean = true): ByteArray {
        val packet = ByteArray(188) { 0xFF.toByte() }
        packet[0] = 0x47
        packet[1] = (((if (pusi) 0x40 else 0) or (pid shr 8))).toByte()
        packet[2] = (pid and 0xFF).toByte()
        val payloadCapacity = 184
        if (payload.size >= payloadCapacity) {
            packet[3] = 0x10 // payload only
            payload.copyInto(packet, 4, 0, payloadCapacity)
        } else {
            // Adaptation field stuffing so the payload ends exactly at the packet end.
            val stuffing = payloadCapacity - payload.size
            packet[3] = 0x30 // adaptation + payload
            packet[4] = (stuffing - 1).toByte()
            if (stuffing >= 2) packet[5] = 0
            payload.copyInto(packet, 4 + stuffing)
        }
        return packet
    }

    private fun section(tableId: Int, body: ByteArray): ByteArray {
        val sectionLength = body.size + 4 // + CRC
        val header = byteArrayOf(
            tableId.toByte(),
            (0xB0 or (sectionLength shr 8)).toByte(),
            (sectionLength and 0xFF).toByte(),
        )
        return byteArrayOf(0) + header + body + ByteArray(4) // pointer_field + section + CRC(ignored)
    }

    private fun patPmt(
        videoPid: Int,
        audioPid: Int,
        videoType: Int = 0x1B,
        audioType: Int = 0x0F,
    ): ByteArray {
        val pmtPid = 0x1000
        val patBody = byteArrayOf(
            0, 1, // ts id
            0xC1.toByte(), 0, 0, // version/current, section, last section
            0, 1, // program 1
            (0xE0 or (pmtPid shr 8)).toByte(), (pmtPid and 0xFF).toByte(),
        )
        val pmtBody = byteArrayOf(
            0, 1, 0xC1.toByte(), 0, 0,
            (0xE0 or (videoPid shr 8)).toByte(), (videoPid and 0xFF).toByte(), // PCR pid
            0xF0.toByte(), 0, // program info length
            videoType.toByte(),
            (0xE0 or (videoPid shr 8)).toByte(), (videoPid and 0xFF).toByte(),
            0xF0.toByte(), 0,
            audioType.toByte(),
            (0xE0 or (audioPid shr 8)).toByte(), (audioPid and 0xFF).toByte(),
            0xF0.toByte(), 0,
        )
        return tsPacket(0, true, section(0, patBody)) + tsPacket(pmtPid, true, section(2, pmtBody))
    }

    private fun pesPackets(pid: Int, streamId: Int, pts90k: Long, payload: ByteArray): ByteArray {
        val pes = java.io.ByteArrayOutputStream()
        pes.write(byteArrayOf(0, 0, 1, streamId.toByte(), 0, 0)) // length 0 (video) / ignored
        pes.write(0x80) // '10' flags
        pes.write(0x80) // PTS only
        pes.write(5) // header data length
        pes.write(encodeTimestamp(0x2, pts90k))
        pes.write(payload)
        val bytes = pes.toByteArray()
        val out = java.io.ByteArrayOutputStream()
        var pos = 0
        var first = true
        while (pos < bytes.size) {
            val chunk = bytes.copyOfRange(pos, minOf(bytes.size, pos + 184))
            out.write(tsPacket(pid, first, chunk))
            pos += chunk.size
            first = false
        }
        return out.toByteArray()
    }

    private fun encodeTimestamp(prefix: Int, value: Long): ByteArray = byteArrayOf(
        ((prefix shl 4) or (((value shr 30) and 0x7).toInt() shl 1) or 1).toByte(),
        (value shr 22).toByte(),
        ((((value shr 15) and 0x7F).toInt() shl 1) or 1).toByte(),
        (value shr 7).toByte(),
        (((value and 0x7F).toInt() shl 1) or 1).toByte(),
    )
}
