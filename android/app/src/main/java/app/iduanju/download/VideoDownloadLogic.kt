package app.iduanju.download

import app.iduanju.core.hls.RoUdPng
import java.net.URI

/**
 * Pure logic for player video download (MP4): file naming, stream-format classification,
 * HLS playlist parsing, segment undisguising and Annex-B / ADTS helpers.
 * No Android APIs here so every rule is unit-testable on the JVM.
 */

// ── file naming ──────────────────────────────────────────────────────────────────────────────────

/** "剧名-第 3 集" with characters a file system / MediaStore rejects removed; never blank. */
internal fun downloadFileStem(title: String, episodeLabel: String): String {
    fun clean(s: String) = s.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001F]"), " ")
        .replace(Regex("\\s+"), " ").trim().trim('.', ' ')
    val t = clean(title)
    val e = clean(episodeLabel)
    val stem = when {
        t.isNotEmpty() && e.isNotEmpty() && e != t -> "$t-$e"
        t.isNotEmpty() -> t
        e.isNotEmpty() -> e
        else -> "视频"
    }
    return stem.take(80).trim().trim('.', ' ').ifEmpty { "视频" }
}

/** "x.mp4" → "x (1).mp4" → "x (2).mp4" … against the names already in the target folder. */
internal fun dedupeFileName(name: String, existing: Set<String>): String {
    if (name !in existing) return name
    val stem = name.substringBeforeLast('.', name)
    val ext = name.substringAfterLast('.', "")
    var n = 1
    while (true) {
        val candidate = if (ext.isEmpty()) "$stem ($n)" else "$stem ($n).$ext"
        if (candidate !in existing) return candidate
        n++
    }
}

// ── format classification ────────────────────────────────────────────────────────────────────────

internal enum class DownloadFormat { MP4, HLS, TS, UNSUPPORTED }

/** The container a direct address claims to be, from its path/query; null = only the bytes can tell. */
internal fun classifyByUrl(url: String): Pair<DownloadFormat, String>? {
    val path = url.substringBefore('#').substringBefore('?').lowercase()
    val ext = path.substringAfterLast('/').substringAfterLast('.', "")
    val query = url.substringAfter('?', "").lowercase()
    return when (ext) {
        "mp4", "m4v", "mov" -> DownloadFormat.MP4 to ext
        "m3u8", "m3u" -> DownloadFormat.HLS to ext
        "ts", "m2ts", "mts" -> DownloadFormat.TS to ext
        "mkv", "flv", "f4v", "webm", "avi", "wmv", "mpg", "mpeg", "3gp", "vob", "rmvb", "rm" ->
            DownloadFormat.UNSUPPORTED to ext
        "mpd" -> DownloadFormat.UNSUPPORTED to "DASH"
        "ism", "isml" -> DownloadFormat.UNSUPPORTED to "SmoothStreaming"
        else -> when {
            ".m3u8" in query || "type=m3u8" in query || "format=m3u8" in query -> DownloadFormat.HLS to "m3u8"
            ".mpd" in query -> DownloadFormat.UNSUPPORTED to "DASH"
            ".mp4" in query || "mime_type=video_mp4" in query -> DownloadFormat.MP4 to "mp4"
            ".flv" in query -> DownloadFormat.UNSUPPORTED to "flv"
            else -> null
        }
    }
}

/** What the first bytes of a stream actually are; null = unrecognised (treat as MP4 and let validation decide). */
internal fun sniffFormat(bytes: ByteArray, len: Int = bytes.size): Pair<DownloadFormat, String>? {
    if (len <= 0) return null
    val head = String(bytes, 0, minOf(len, 64), Charsets.ISO_8859_1)
        .trimStart('﻿', ' ', '\r', '\n', '\t')
    if (head.startsWith("#EXTM3U")) return DownloadFormat.HLS to "m3u8"
    if (head.startsWith("<MPD") || "<MPD" in head) return DownloadFormat.UNSUPPORTED to "DASH"
    if (len >= 8 && String(bytes, 4, 4, Charsets.ISO_8859_1) in setOf("ftyp", "styp", "moov", "mdat", "free", "skip"))
        return DownloadFormat.MP4 to "mp4"
    if (isTsSync(bytes, 0, len)) return DownloadFormat.TS to "ts"
    if (head.startsWith("FLV")) return DownloadFormat.UNSUPPORTED to "flv"
    if (len >= 4 && bytes[0] == 0x1A.toByte() && bytes[1] == 0x45.toByte() && bytes[2] == 0xDF.toByte() && bytes[3] == 0xA3.toByte())
        return DownloadFormat.UNSUPPORTED to "mkv"
    if (head.startsWith("<!DOCTYPE") || head.startsWith("<html") || head.startsWith("<HTML"))
        return DownloadFormat.UNSUPPORTED to "网页"
    return null
}

/** MPEG-TS sync byte repeated every 188 bytes (at least the first two packets when available). */
internal fun isTsSync(bytes: ByteArray, offset: Int, len: Int = bytes.size): Boolean {
    if (offset < 0 || offset >= len || bytes[offset] != 0x47.toByte()) return false
    if (offset + 188 < len && bytes[offset + 188] != 0x47.toByte()) return false
    if (offset + 376 < len && bytes[offset + 376] != 0x47.toByte()) return false
    return true
}

/**
 * Strips the disguises segment CDNs wrap media in: PNG `roUd` encapsulation (playlists and TS),
 * or a bare image header (PNG/JPG/GIF/BMP) prepended to TS / fMP4 bytes. Clean input is returned as-is.
 */
internal fun undisguiseSegment(raw: ByteArray): ByteArray {
    val unwrapped = RoUdPng.unwrap(raw)
    if (unwrapped !== raw && (isTsSync(unwrapped, 0) || sniffFormat(unwrapped)?.first == DownloadFormat.MP4)) return unwrapped
    // A GIF header starts with 'G' (0x47, the TS sync byte): never trust sync at offset 0 behind image magic.
    val imageMagic = raw.size >= 6 && (
        String(raw, 0, 4, Charsets.ISO_8859_1) in setOf("GIF8", "\u00FF\u00D8\u00FF\u00E0", "\u00FF\u00D8\u00FF\u00E1", "\u00FF\u00D8\u00FF\u00DB") ||
            (raw[0] == 'B'.code.toByte() && raw[1] == 'M'.code.toByte())
        )
    if (!imageMagic && (isTsSync(raw, 0) || sniffFormat(raw)?.first == DownloadFormat.MP4)) return raw
    // Search a bounded head for the real media start behind an image header.
    val limit = minOf(raw.size, 256 * 1024)
    var i = 1
    while (i < limit) {
        if (raw[i] == 0x47.toByte() && isTsSync(raw, i)) return raw.copyOfRange(i, raw.size)
        if (i + 8 <= raw.size) {
            val box = String(raw, i + 4, 4, Charsets.ISO_8859_1)
            if (box == "ftyp" || box == "styp") {
                // Box size must be sane so random bytes inside an image do not match.
                val size = ((raw[i].toInt() and 0xFF) shl 24) or ((raw[i + 1].toInt() and 0xFF) shl 16) or
                    ((raw[i + 2].toInt() and 0xFF) shl 8) or (raw[i + 3].toInt() and 0xFF)
                if (size in 8..4096) return raw.copyOfRange(i, raw.size)
            }
        }
        i++
    }
    return unwrapped
}

// ── HLS playlist parsing ─────────────────────────────────────────────────────────────────────────

internal data class HlsKey(
    val method: String,
    val uri: String?,
    val iv: ByteArray?,
    val keyFormat: String?,
) {
    override fun equals(other: Any?): Boolean =
        other is HlsKey && method == other.method && uri == other.uri && keyFormat == other.keyFormat &&
            ((iv == null && other.iv == null) || (iv != null && other.iv != null && iv.contentEquals(other.iv)))
    override fun hashCode(): Int = method.hashCode() * 31 + (uri?.hashCode() ?: 0)
}

internal data class HlsByteRange(val offset: Long, val length: Long)

internal data class HlsSegment(
    val uri: String,
    val durationSec: Double,
    val key: HlsKey?,
    val mediaSequence: Long,
    val byteRange: HlsByteRange?,
    val discontinuity: Boolean,
    val mapUri: String?,
    val mapByteRange: HlsByteRange?,
)

internal data class HlsVariant(
    val uri: String,
    val bandwidth: Long,
    val audioGroup: String?,
    val codecs: String?,
    val width: Int,
    val height: Int,
)

internal data class HlsRendition(val type: String, val groupId: String, val uri: String?, val isDefault: Boolean)

internal sealed interface HlsPlaylist {
    data class Master(val variants: List<HlsVariant>, val renditions: List<HlsRendition>) : HlsPlaylist
    data class Media(
        val segments: List<HlsSegment>,
        val endList: Boolean,
        val targetDurationSec: Double,
    ) : HlsPlaylist
}

/** Resolves [ref] against [base] (http(s) or file); returns [ref] unchanged when it cannot be resolved. */
internal fun resolveHlsUri(base: String, ref: String): String {
    val r = ref.trim()
    if (r.isEmpty()) return r
    return try {
        val resolved = URI(base).resolve(URI(r.replace(" ", "%20"))).toString()
        // URI.resolve collapses file:/// to file:/; keep the canonical triple-slash form.
        if (resolved.startsWith("file:/") && !resolved.startsWith("file://")) "file://" + resolved.substring(5)
        else resolved
    } catch (_: Exception) {
        r
    }
}

/** Parses an HLS attribute list: `BANDWIDTH=800000,CODECS="avc1.640028,mp4a.40.2",AUDIO="aud"`. */
internal fun parseHlsAttrs(s: String): Map<String, String> {
    val out = LinkedHashMap<String, String>()
    var i = 0
    while (i < s.length) {
        while (i < s.length && (s[i] == ',' || s[i] == ' ')) i++
        if (i >= s.length) break
        val eq = s.indexOf('=', i)
        if (eq < 0) break
        val name = s.substring(i, eq).trim().uppercase()
        i = eq + 1
        val value: String
        if (i < s.length && s[i] == '"') {
            val end = s.indexOf('"', i + 1)
            if (end < 0) { value = s.substring(i + 1); i = s.length }
            else { value = s.substring(i + 1, end); i = end + 1 }
        } else {
            val end = s.indexOf(',', i)
            if (end < 0) { value = s.substring(i).trim(); i = s.length }
            else { value = s.substring(i, end).trim(); i = end }
        }
        if (name.isNotEmpty()) out[name] = value
    }
    return out
}

internal fun parseHlsIv(hex: String?): ByteArray? {
    val clean = hex?.trim()?.removePrefix("0x")?.removePrefix("0X") ?: return null
    if (clean.isEmpty() || clean.length % 2 != 0 || clean.length > 32) return null
    val bytes = runCatching {
        ByteArray(clean.length / 2) { clean.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }.getOrNull() ?: return null
    if (bytes.size == 16) return bytes
    val iv = ByteArray(16)
    bytes.copyInto(iv, 16 - bytes.size)
    return iv
}

/** AES-128 IV for a segment: the tag's IV, else the media sequence number as a 128-bit big-endian integer. */
internal fun hlsSegmentIv(key: HlsKey, mediaSequence: Long): ByteArray {
    key.iv?.let { return it }
    val iv = ByteArray(16)
    var v = mediaSequence
    for (i in 15 downTo 8) { iv[i] = (v and 0xFF).toByte(); v = v ushr 8 }
    return iv
}

internal fun parseHlsPlaylist(text: String, baseUrl: String): HlsPlaylist {
    val lines = text.split('\n').map { it.trimEnd('\r').trim() }
    val isMaster = lines.any { it.uppercase().startsWith("#EXT-X-STREAM-INF") }
    if (isMaster) {
        val variants = ArrayList<HlsVariant>()
        val renditions = ArrayList<HlsRendition>()
        var pending: Map<String, String>? = null
        for (line in lines) {
            val upper = line.uppercase()
            when {
                upper.startsWith("#EXT-X-STREAM-INF") ->
                    pending = parseHlsAttrs(line.substringAfter(':', ""))
                upper.startsWith("#EXT-X-MEDIA:") -> {
                    val a = parseHlsAttrs(line.substringAfter(':', ""))
                    renditions += HlsRendition(
                        type = a["TYPE"]?.uppercase().orEmpty(),
                        groupId = a["GROUP-ID"].orEmpty(),
                        uri = a["URI"]?.let { resolveHlsUri(baseUrl, it) },
                        isDefault = a["DEFAULT"]?.uppercase() == "YES",
                    )
                }
                line.isNotEmpty() && !line.startsWith("#") && pending != null -> {
                    val a = pending!!
                    val res = a["RESOLUTION"]?.split('x', 'X')
                    variants += HlsVariant(
                        uri = resolveHlsUri(baseUrl, line),
                        bandwidth = a["BANDWIDTH"]?.toLongOrNull() ?: a["AVERAGE-BANDWIDTH"]?.toLongOrNull() ?: 0L,
                        audioGroup = a["AUDIO"],
                        codecs = a["CODECS"],
                        width = res?.getOrNull(0)?.toIntOrNull() ?: 0,
                        height = res?.getOrNull(1)?.toIntOrNull() ?: 0,
                    )
                    pending = null
                }
            }
        }
        return HlsPlaylist.Master(variants, renditions)
    }

    val segments = ArrayList<HlsSegment>()
    var mediaSequence = 0L
    var targetDuration = 0.0
    var endList = false
    var key: HlsKey? = null
    var mapUri: String? = null
    var mapRange: HlsByteRange? = null
    var duration = 0.0
    var byteRange: HlsByteRange? = null
    var nextByteOffset = 0L
    var discontinuity = false
    for (line in lines) {
        val upper = line.uppercase()
        when {
            upper.startsWith("#EXT-X-TARGETDURATION:") ->
                targetDuration = line.substringAfter(':').trim().toDoubleOrNull() ?: 0.0
            upper.startsWith("#EXT-X-MEDIA-SEQUENCE:") ->
                mediaSequence = line.substringAfter(':').trim().toLongOrNull() ?: 0L
            upper.startsWith("#EXT-X-ENDLIST") -> endList = true
            upper.startsWith("#EXT-X-DISCONTINUITY") && !upper.startsWith("#EXT-X-DISCONTINUITY-SEQUENCE") ->
                discontinuity = true
            upper.startsWith("#EXT-X-KEY:") -> {
                val a = parseHlsAttrs(line.substringAfter(':', ""))
                val method = a["METHOD"]?.uppercase().orEmpty()
                key = if (method.isEmpty() || method == "NONE") null else HlsKey(
                    method = method,
                    uri = a["URI"]?.let { resolveHlsUri(baseUrl, it) },
                    iv = parseHlsIv(a["IV"]),
                    keyFormat = a["KEYFORMAT"],
                )
            }
            upper.startsWith("#EXT-X-MAP:") -> {
                val a = parseHlsAttrs(line.substringAfter(':', ""))
                mapUri = a["URI"]?.let { resolveHlsUri(baseUrl, it) }
                mapRange = a["BYTERANGE"]?.let { parseByteRange(it, 0L) }
            }
            upper.startsWith("#EXTINF:") ->
                duration = line.substringAfter(':').substringBefore(',').trim().toDoubleOrNull() ?: 0.0
            upper.startsWith("#EXT-X-BYTERANGE:") -> {
                byteRange = parseByteRange(line.substringAfter(':').trim(), nextByteOffset)
                byteRange?.let { nextByteOffset = it.offset + it.length }
            }
            line.isNotEmpty() && !line.startsWith("#") -> {
                segments += HlsSegment(
                    uri = resolveHlsUri(baseUrl, line),
                    durationSec = duration,
                    key = key,
                    mediaSequence = mediaSequence,
                    byteRange = byteRange,
                    discontinuity = discontinuity,
                    mapUri = mapUri,
                    mapByteRange = mapRange,
                )
                mediaSequence++
                duration = 0.0
                byteRange = null
                discontinuity = false
            }
        }
    }
    return HlsPlaylist.Media(segments, endList, targetDuration)
}

private fun parseByteRange(s: String, defaultOffset: Long): HlsByteRange? {
    val parts = s.split('@')
    val length = parts.getOrNull(0)?.trim()?.toLongOrNull() ?: return null
    if (length <= 0) return null
    val offset = parts.getOrNull(1)?.trim()?.toLongOrNull() ?: defaultOffset
    return HlsByteRange(offset, length)
}
