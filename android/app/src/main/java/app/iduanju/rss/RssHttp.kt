package app.iduanju.rss

import app.iduanju.core.plugin.PluginInstallHttp
import app.iduanju.core.util.NetGuard
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit

object RssHttp {
    private const val MAX_BYTES = 8 shl 20

    fun get(url: String): String {
        var target = checked(url.toHttpUrlOrNull())
        repeat(6) { redirect ->
            val request = Request.Builder().url(target)
                .header("User-Agent", "iDuanJuRSS/1.0")
                .header("Accept", "application/rss+xml, application/atom+xml, application/xml, text/xml, */*;q=0.5")
                .build()
            PluginInstallHttp.client.newBuilder().callTimeout(25, TimeUnit.SECONDS).build().newCall(request).execute().use { response ->
                if (response.code in 300..399) {
                    if (redirect == 5) throw IOException("RSS 跳转次数过多")
                    val location = response.header("Location") ?: throw IOException("RSS 跳转缺少地址")
                    target = checked(response.request.url.resolve(location))
                    return@use
                }
                if (!response.isSuccessful) throw IOException("RSS 请求失败：HTTP ${response.code}")
                val body = response.body ?: throw IOException("RSS 响应为空")
                val bytes = body.byteStream().use { it.readCapped(MAX_BYTES + 1) }
                if (bytes.size > MAX_BYTES) throw IOException("RSS 响应超过 8 MiB")
                return String(bytes, body.contentType()?.charset() ?: Charsets.UTF_8)
            }
        }
        throw IOException("RSS 跳转次数过多")
    }

    private fun checked(url: HttpUrl?): HttpUrl {
        if (url == null || (url.scheme != "http" && url.scheme != "https") || url.username.isNotEmpty() || url.password.isNotEmpty()) {
            throw IOException("RSS 只允许公网 http(s) 地址")
        }
        val host = url.host.lowercase()
        if (host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local") ||
            (if (NetGuard.isIPLiteral(host)) NetGuard.isBlockedIP(host) else NetGuard.resolvesToBlocked(host))) {
            throw IOException("RSS 地址被网络安全策略拦截")
        }
        return url
    }

    private fun InputStream.readCapped(limit: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream(minOf(limit, 32 * 1024))
        val buffer = ByteArray(16 * 1024)
        while (out.size() < limit) {
            val count = read(buffer, 0, minOf(buffer.size, limit - out.size()))
            if (count < 0) break
            if (count == 0) continue
            out.write(buffer, 0, count)
        }
        return out.toByteArray()
    }
}
