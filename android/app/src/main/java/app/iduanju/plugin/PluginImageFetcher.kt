@file:OptIn(coil.annotation.ExperimentalCoilApi::class)

package app.iduanju.plugin

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import coil.ImageLoader
import coil.decode.DataSource
import coil.decode.ImageSource
import coil.fetch.DrawableResult
import coil.fetch.FetchResult
import coil.fetch.Fetcher
import coil.fetch.SourceResult
import coil.request.Options
import coil.size.Size
import coil.size.pxOrElse
import app.iduanju.IdjApp
import app.iduanju.data.readCoverBytes
import app.iduanju.core.plugin.PluginImageHttp
import app.iduanju.core.plugin.PluginMedia
import app.iduanju.core.util.NetGuard
import okio.Buffer
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Coil fetcher for `idjimg://` plugin image refs (iOS PluginMedia.load): allow-list per hop, allowed headers only, no cookies, ≤30 MB, transforms, disk-cached. */
class PluginImageFetcher(
    private val ref: String,
    private val options: Options,
    private val imageLoader: ImageLoader,
) : Fetcher {
    override suspend fun fetch(): FetchResult {
        val r = PluginMedia.parse(ref) ?: error("图片地址无效")
        val store = IdjApp.instance.plugins
        var policy = store.mediaPolicy(r.plugin) ?: error("插件未启用")

        val t = r.transform
        val stripesSegments = if (t?.optString("type") == "stripes") t.optInt("segments") else 0
        val isStripes = stripesSegments > 1
        val cacheKey = options.diskCacheKey ?: buildDiskCacheKey(r)
        val diskCache = imageLoader.diskCache

        // 1. Serve from Coil's DiskCache before DNS/NetGuard/OkHttp/decryption so scrolling back up never re-downloads or re-decrypts.
        if (diskCache != null && options.diskCachePolicy.readEnabled) {
            val snapshot = runCatching { diskCache.openSnapshot(cacheKey) }.getOrNull()
            if (snapshot != null) {
                if (isStripes) {
                    val cachedBytes = try {
                        diskCache.fileSystem.read(snapshot.data) { readByteArray() }
                    } catch (_: Throwable) {
                        null
                    } finally {
                        runCatching { snapshot.close() }
                    }
                    if (cachedBytes != null && cachedBytes.isNotEmpty()) {
                        val bmp = runCatching { unscrambleBitmap(cachedBytes, stripesSegments, options.size) }.getOrNull()
                        if (bmp != null) {
                            return DrawableResult(BitmapDrawable(options.context.resources, bmp), false, DataSource.DISK)
                        }
                    }
                } else {
                    return SourceResult(
                        source = ImageSource(
                            file = snapshot.data,
                            fileSystem = diskCache.fileSystem,
                            diskCacheKey = cacheKey,
                            closeable = snapshot,
                        ),
                        mimeType = null,
                        dataSource = DataSource.DISK,
                    )
                }
            }
        }
        suspend fun check(u: okhttp3.HttpUrl) {
            if ((u.scheme != "https" && u.scheme != "http") ||
                u.encodedUsername.isNotEmpty() || u.encodedPassword.isNotEmpty() || NetGuard.isIPLiteral(u.host)) {
                error("图片域名未授权：${u.host}")
            }
            if (!policy.allows(u.host)) {
                val pName = store.manifest(r.plugin)?.name ?: r.plugin
                val granted = app.iduanju.ui.components.DomainAuthHost.requestApprovalSuspend(
                    pluginId = r.plugin,
                    pluginName = pName,
                    rawHost = u.host,
                    isAlreadyAllowed = { store.mediaPolicy(r.plugin)?.allows(u.host) == true },
                    onGrant = { ruleText -> store.addDomain(r.plugin, ruleText) },
                )
                if (granted) {
                    policy = store.mediaPolicy(r.plugin) ?: policy
                }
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
        if (t != null) {
            when (t.optString("type")) {
                "aes" -> data = PluginMedia.aes(t, data)
                "xor" -> data = PluginMedia.xor(t, data)
            }
        } else {
            val ck = app.iduanju.core.huangguo.CoverCrypto.kind(r.url)
            if (ck != app.iduanju.core.huangguo.CoverCrypto.Kind.plain) {
                data = app.iduanju.core.huangguo.CoverCrypto.decrypt(data, ck)
            }
        }

        // 2. Persist resulting image bytes (decrypted bytes for aes/xor/CoverCrypto; raw bytes for stripes so different sizes decode cleanly).
        if (diskCache != null && options.diskCachePolicy.writeEnabled) {
            val editor = runCatching { diskCache.openEditor(cacheKey) }.getOrNull()
            if (editor != null) {
                val snapshot = try {
                    diskCache.fileSystem.write(editor.data) { write(data) }
                    editor.commitAndOpenSnapshot()
                } catch (_: Throwable) {
                    runCatching { editor.abort() }
                    null
                }
                if (snapshot != null) {
                    if (isStripes) {
                        runCatching { snapshot.close() }
                    } else {
                        return SourceResult(
                            source = ImageSource(
                                file = snapshot.data,
                                fileSystem = diskCache.fileSystem,
                                diskCacheKey = cacheKey,
                                closeable = snapshot,
                            ),
                            mimeType = null,
                            dataSource = DataSource.NETWORK,
                        )
                    }
                }
            }
        }

        if (isStripes) {
            val bmp = unscrambleBitmap(data, stripesSegments, options.size)
            if (bmp != null) {
                return DrawableResult(BitmapDrawable(options.context.resources, bmp), false, DataSource.NETWORK)
            }
        }
        return SourceResult(ImageSource(Buffer().write(data), options.context), null, DataSource.NETWORK)
    }

    private fun computeSampleSize(srcW: Int, srcH: Int, target: Size): Int {
        if (srcW <= 0 || srcH <= 0) return 1
        val dstW = target.width.pxOrElse { Int.MAX_VALUE }
        val dstH = target.height.pxOrElse { Int.MAX_VALUE }
        val hasW = dstW in 1 until Int.MAX_VALUE
        val hasH = dstH in 1 until Int.MAX_VALUE
        if (!hasW && !hasH) return 1
        var sample = 1
        while (sample < 16) {
            val next = sample * 2
            val wOk = !hasW || (srcW / next >= dstW)
            val hOk = !hasH || (srcH / next >= dstH)
            if (wOk && hOk) sample = next else break
        }
        return sample
    }

    private fun unscrambleBitmap(data: ByteArray, n: Int, targetSize: Size): Bitmap? {
        if (n <= 1) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
        val origW = bounds.outWidth
        val origH = bounds.outHeight
        if (origW <= 0 || origH <= 0) error("图片无法解码")
        val sampleSize = computeSampleSize(origW, origH, targetSize)
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val src = BitmapFactory.decodeByteArray(data, 0, data.size, decodeOpts) ?: error("图片无法解码")
        val plan = PluginMedia.stripes(origH, n)
        if (plan.isEmpty()) return src
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        if (src.height == origH) {
            for ((sy, dy, h) in plan) {
                c.drawBitmap(src, Rect(0, sy, src.width, sy + h), Rect(0, dy, src.width, dy + h), null)
            }
        } else {
            val scaleY = src.height.toFloat() / origH.toFloat()
            for ((sy, dy, h) in plan) {
                val srcTop = (sy * scaleY).toInt().coerceIn(0, src.height)
                val srcBot = ((sy + h) * scaleY).toInt().coerceIn(srcTop, src.height)
                val dstTop = (dy * scaleY).toInt().coerceIn(0, src.height)
                val dstBot = ((dy + h) * scaleY).toInt().coerceIn(dstTop, src.height)
                if (srcBot > srcTop && dstBot > dstTop) {
                    c.drawBitmap(src, Rect(0, srcTop, src.width, srcBot), Rect(0, dstTop, src.width, dstBot), null)
                }
            }
        }
        src.recycle()
        return out
    }

    class Factory : Fetcher.Factory<android.net.Uri> {
        override fun create(data: android.net.Uri, options: Options, imageLoader: ImageLoader): Fetcher? =
            if (data.scheme == "idjimg") PluginImageFetcher(data.toString(), options, imageLoader) else null
    }

    companion object {
        internal fun buildDiskCacheKey(r: PluginMedia.Ref): String {
            val transformPart = r.transform?.toString().orEmpty()
            return if (transformPart.isEmpty()) "idjimg|${r.plugin}|${r.url}" else "idjimg|${r.plugin}|${r.url}|$transformPart"
        }
    }
}
