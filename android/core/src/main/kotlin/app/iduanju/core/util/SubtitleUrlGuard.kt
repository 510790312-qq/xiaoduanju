package app.iduanju.core.util

import java.net.URI

/**
 * Only pass public HTTPS subtitle URLs to the player. A DNS failure or an invalid
 * address drops the track without failing playback. The player transport remains
 * responsible for validating redirects and the actual connection.
 */
object SubtitleUrlGuard {
    private const val MAX_URL_LENGTH = 2000

    /** The cleaned URL when it passes the SSRF guard, `null` when the track must be dropped. */
    fun clean(raw: String?): String? {
        val u = raw?.trim().orEmpty()
        if (u.isEmpty() || u.length > MAX_URL_LENGTH) return null
        if (u.any { it.code < 0x20 || it.code == 0x7f }) return null
        val uri = runCatching { URI(u) }.getOrNull() ?: return null
        val host = uri.host ?: return null
        if (uri.scheme?.lowercase() != "https") return null
        if (uri.rawUserInfo != null) return null
        val port = uri.port
        if (port != -1 && port != 443) return null
        if (NetGuard.isIPLiteral(host)) {
            if (NetGuard.isBlockedIP(host.trim('[', ']'))) return null
        } else if (NetGuard.resolvesToBlocked(host)) return null
        return u
    }

    fun isAllowed(raw: String?): Boolean = clean(raw) != null
}
