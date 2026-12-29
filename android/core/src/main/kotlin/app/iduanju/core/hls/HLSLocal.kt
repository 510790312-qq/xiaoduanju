package app.iduanju.core.hls

import java.net.URI

/**
 * Prepares a media playlist for local playback (iOS serves the filtered playlist through its loopback proxy;
 * Android writes it to a file): master → best variant, every URI absolutised, then [HLSAdFilter].
 */
object HLSLocal {
    data class Prepared(val text: String, val variantUrl: String, val removed: Int, val removedSeconds: Double)

    private val uriAttr = Regex("""URI="([^"]+)"""")

    fun absolutize(text: String, base: URI): String = text.split("\n").joinToString("\n") { raw ->
        val line = raw.trimEnd('\r')
        when {
            line.isBlank() -> line
            line.startsWith("#") -> uriAttr.replace(line) { m -> "URI=\"" + (resolve(base, m.groupValues[1]) ?: m.groupValues[1]) + "\"" }
            else -> resolve(base, line.trim()) ?: line
        }
    }

    private fun resolve(base: URI, s: String): String? = try { base.resolve(URI(s.replace(" ", "%20"))).toString() } catch (_: Exception) { null }

    // Attribute order is arbitrary. A quoted NAME can itself contain commas and "TYPE=".
    private val mediaAttribute = Regex("""(?:^|,)\s*([A-Z0-9-]+)\s*=\s*("[^"]*"|[^,]*)""")
    fun hasSeparateRenditions(text: String): Boolean = text.lineSequence().any { raw ->
        val line = raw.trim()
        if (!line.startsWith("#EXT-X-MEDIA:")) return@any false
        var separate = false
        var uri = false
        for (m in mediaAttribute.findAll(line.substringAfter(':'))) {
            val value = m.groupValues[2].trim().trim('"')
            when (m.groupValues[1]) {
                "TYPE" -> separate = value == "AUDIO" || value == "SUBTITLES"
                "URI" -> uri = value.isNotEmpty()
            }
        }
        separate && uri
    }

    /** Picks the highest-BANDWIDTH variant of a master playlist, or null for a media playlist. */
    fun bestVariant(text: String, base: URI): String? {
        val lines = text.split("\n").map { it.trim() }
        var best: String? = null; var bw = -1L
        for ((i, l) in lines.withIndex()) {
            if (!l.uppercase().startsWith("#EXT-X-STREAM-INF")) continue
            val b = Regex("""BANDWIDTH=(\d+)""", RegexOption.IGNORE_CASE).find(l)?.groupValues?.get(1)?.toLongOrNull() ?: 0
            val u = lines.drop(i + 1).firstOrNull { it.isNotEmpty() && !it.startsWith("#") } ?: continue
            if (b > bw) { bw = b; best = resolve(base, u) }
        }
        return best
    }

    fun prepare(url: String, fetch: (String) -> String): Prepared {
        var u = url
        var text = fetch(u)
        for (level in 0..2) {
            // Keep the master itself: inline playlists may have no working remote equivalent.
            if (hasSeparateRenditions(text)) return Prepared(absolutize(text, URI(u)), u, 0, 0.0)
            if (level == 2) break
            u = bestVariant(text, URI(u)) ?: break
            text = fetch(u)
        }
        val abs = absolutize(text, URI(u))
        val r = if (HLSAdFilter.enabled) HLSAdFilter.filter(abs, URI(u)) else HLSAdFilter.Result(abs, 0, 0.0, emptyList())
        return Prepared(r.text, u, r.removed, r.removedSeconds)
    }
}
