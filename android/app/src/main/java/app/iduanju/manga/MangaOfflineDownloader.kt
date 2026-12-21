package app.iduanju.manga

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Rect
import app.iduanju.IdjApp
import app.iduanju.core.manga.MangaHTTP
import app.iduanju.core.plugin.PluginImageHttp
import app.iduanju.core.plugin.PluginMedia
import app.iduanju.core.util.NetGuard
import app.iduanju.data.readCoverBytes
import java.io.ByteArrayOutputStream
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Byte-level page fetch for manga offline download (U10).
 *
 * iOS `MangaStore.download` fetches each page through `PluginMedia.load` for `idjimg://` refs
 * and `MangaHTTP.get` otherwise. This is the Android equivalent of that fetch, mirroring
 * [app.iduanju.plugin.PluginImageFetcher] (same allow-list, redirect, retry, challenge and
 * transform rules) but returning raw bytes instead of a Coil result — the fetcher itself is
 * Coil-bound and cannot be reused for writing files.
 *
 * Differences from the on-screen fetcher, all deliberate:
 * - No interactive domain-approval prompt: a download runs in the background, so an unapproved
 *   host fails with "图片域名未授权" instead of popping a dialog. Opening the chapter in the
 *   reader once approves the domain (the fetcher prompts there); retrying the download then works.
 * - `stripes` transforms are applied by unscrambling the bitmap and re-encoding it as PNG
 *   (the reader shows the unscrambled bitmap in memory; a download has to persist the result).
 * - Per-page cap is the same 30 MB as the fetcher (`MAX_COVER_BYTES`).
 */
object MangaOfflineDownloader {
    suspend fun fetchPageBytes(url: String, imageHeaders: Map<String, String>): ByteArray =
        if (url.startsWith(PluginMedia.scheme)) fetchPluginBytes(url) else MangaHTTP.getBytes(url, imageHeaders)

    private suspend fun fetchPluginBytes(ref: String): ByteArray {
        val r = PluginMedia.parse(ref) ?: error("图片地址无效")
        val store = IdjApp.instance.plugins
        val policy = store.mediaPolicy(r.plugin) ?: error("插件未启用")
        suspend fun check(u: okhttp3.HttpUrl) {
            if ((u.scheme != "https" && u.scheme != "http") ||
                u.encodedUsername.isNotEmpty() || u.encodedPassword.isNotEmpty() || NetGuard.isIPLiteral(u.host)
            ) {
                error("图片域名未授权：${u.host}")
            }
            if (!policy.allows(u.host) || NetGuard.resolvesToBlocked(u.host)) {
                error("图片域名未授权：${u.host}")
            }
        }
        var url = r.url.toHttpUrlOrNull() ?: error("图片地址无效")
        val direct = store.manifest(r.plugin)?.prefersDirect == true
        var bytes: ByteArray? = null
        for (hop in 0..5) {
            check(url)
            val http = PluginImageHttp.clientForAuthorizedUrl(url, direct)
            var next: String? = null
            var lastError: Exception? = null
            for (attempt in 0..2) {
                bytes = null
                try {
                    val b = okhttp3.Request.Builder().url(url)
                        .header("User-Agent", "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36")
                        .header("Accept", app.iduanju.data.CoverImageFormat.accept())
                    r.headers.forEach { (k, v) -> if (k.lowercase() in app.iduanju.core.plugin.PluginOut.allowedHeaders) b.header(k, v) }
                    var challenge = false
                    http.newCall(b.build()).execute().use { resp ->
                        if (resp.isRedirect) {
                            next = resp.header("Location")?.let { url.resolve(it)?.toString() } ?: error("跳转地址无效")
                            return@use
                        }
                        if (!resp.isSuccessful) error("图片 HTTP ${resp.code} · ${url.host}")
                        val body = resp.body ?: error("图片响应为空")
                        val data = body.readCoverBytes()
                        val type = resp.header("Content-Type").orEmpty().lowercase()
                        val head = data.take(64).toByteArray().toString(Charsets.UTF_8).lowercase()
                        challenge = type.contains("text/html") || head.contains("<!doctype") || head.contains("<html")
                        if (!challenge) bytes = data
                    }
                    if (next != null || bytes != null) break
                    if (challenge && attempt == 2) error("图片源返回验证页 · ${url.host}")
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    lastError = e
                    if (attempt == 2) throw e
                }
            }
            if (next != null) {
                url = next!!.toHttpUrlOrNull() ?: error("跳转地址无效")
                continue
            }
            if (bytes != null) break
            throw lastError ?: error("图片加载失败 · ${url.host}")
        }
        var data = bytes ?: error("跳转过多")
        val t = r.transform
        if (t != null) {
            when (t.optString("type")) {
                "aes" -> data = PluginMedia.aes(t, data)
                "xor" -> data = PluginMedia.xor(t, data)
                "stripes" -> data = unscrambleToPng(data, t.optInt("segments"))
            }
        } else {
            val ck = app.iduanju.core.huangguo.CoverCrypto.kind(r.url)
            if (ck != app.iduanju.core.huangguo.CoverCrypto.Kind.plain) {
                data = app.iduanju.core.huangguo.CoverCrypto.decrypt(data, ck)
            }
        }
        return data
    }

    /** Same stripe plan as the Coil fetcher; the result is re-encoded as PNG so it can be saved. */
    private fun unscrambleToPng(data: ByteArray, n: Int): ByteArray {
        if (n <= 1) return data
        val src = BitmapFactory.decodeByteArray(data, 0, data.size) ?: error("图片无法解码")
        val plan = PluginMedia.stripes(src.height, n)
        if (plan.isEmpty()) return data
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        for ((sy, dy, h) in plan) c.drawBitmap(src, Rect(0, sy, src.width, sy + h), Rect(0, dy, src.width, dy + h), null)
        src.recycle()
        return ByteArrayOutputStream().also { out.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray().also { out.recycle() }
    }
}
