@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package app.iduanju.ui.player

import android.content.Context
import android.graphics.Bitmap
import android.view.TextureView
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.languageid.LanguageIdentificationOptions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import org.json.JSONArray
import org.json.JSONObject
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.ArrayBlockingQueue
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.roundToInt

/**
 * 字幕 / 声音翻译: two ways to get Chinese subtitles over foreign audio or burned-in subtitles.
 *
 * - [TranslateMode.Voice]: system playback audio is captured via AudioPlaybackCapture
 *   ([SystemAudioCapture], never the microphone and never inside the player's audio chain, so
 *   playback cannot be dragged down and the mode toggles mid-playback), recognised on-device
 *   by sherpa-onnx SenseVoice (zh/en/ja/ko/yue) or Whisper base (es/fr/de), models
 *   downloaded on first use and SHA-256 verified, then translated. The old Vosk small
 *   models misheard most colloquial dialogue, which is why the engine was replaced.
 * - [TranslateMode.Screen]: the bottom strip of the video frame is captured from the TextureView
 *   a few times a second and OCR'd on-device (ML Kit, bundled models), then translated online.
 *
 * Translation itself is online (keyless endpoints, cached); the panel says so. The translation is
 * shown as Chinese subtitles only — nothing is read aloud.
 */
internal enum class TranslateMode(val id: String, val label: String) {
    Off("off", "关闭"), Voice("voice", "原声识别"), Mic("mic", "麦克风"), Screen("screen", "屏幕字幕");

    companion object { fun of(id: String?) = entries.firstOrNull { it.id == id } ?: Off }
}

internal enum class TranslateLang(val id: String, val label: String) {
    Auto("auto", "自动"), En("en", "英语"), Ja("ja", "日语"), Ko("ko", "韩语"),
    Es("es", "西班牙语"), Fr("fr", "法语"), De("de", "德语");

    companion object { fun of(id: String?) = entries.firstOrNull { it.id == id } ?: Auto }
}

internal object TranslatePrefs {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("idj_player_prefs", Context.MODE_PRIVATE)

    /**
     * The last manually chosen mode, kept only as a preference. The translation switch
     * itself is NEVER persisted on: every entry into the player (and every app restart)
     * starts with translation off, and only a manual tap in the panel turns it on.
     */
    fun preferredMode(ctx: Context): TranslateMode =
        TranslateMode.of(prefs(ctx).getString("translate_mode", null))
    fun setPreferredMode(ctx: Context, m: TranslateMode) {
        if (m != TranslateMode.Off) prefs(ctx).edit().putString("translate_mode", m.id).apply()
    }
    fun lang(ctx: Context) = TranslateLang.of(prefs(ctx).getString("translate_lang", null))
    fun setLang(ctx: Context, l: TranslateLang) = prefs(ctx).edit().putString("translate_lang", l.id).apply()
    fun fontSp(ctx: Context) = prefs(ctx).getFloat("translate_font_sp", 18f).coerceIn(14f, 26f)
    fun setFontSp(ctx: Context, sp: Float) = prefs(ctx).edit().putFloat("translate_font_sp", sp.coerceIn(14f, 26f)).apply()
    fun showOriginal(ctx: Context) = prefs(ctx).getBoolean("translate_show_original", true)
    fun setShowOriginal(ctx: Context, on: Boolean) = prefs(ctx).edit().putBoolean("translate_show_original", on).apply()
    /** Subtitle box background opacity 0..0.92 (text itself always stays opaque). */
    fun bgAlpha(ctx: Context) = prefs(ctx).getFloat("translate_bg_alpha", 0.62f).coerceIn(0f, 0.92f)
    fun setBgAlpha(ctx: Context, a: Float) = prefs(ctx).edit().putFloat("translate_bg_alpha", a.coerceIn(0f, 0.92f)).apply()
    /** Subtitle box position as fractions of the free space; -1 = default bottom-centre. */
    fun posX(ctx: Context) = prefs(ctx).getFloat("translate_pos_x", -1f)
    fun posY(ctx: Context) = prefs(ctx).getFloat("translate_pos_y", -1f)
    fun setPos(ctx: Context, x: Float, y: Float) =
        prefs(ctx).edit().putFloat("translate_pos_x", x.coerceIn(0f, 1f))
            .putFloat("translate_pos_y", y.coerceIn(0f, 1f)).apply()
}

private suspend fun <T> com.google.android.gms.tasks.Task<T>.awaitTask(): T =
    suspendCancellableCoroutine { cont ->
        addOnSuccessListener { if (cont.isActive) cont.resume(it) }
        addOnFailureListener { if (cont.isActive) cont.resumeWithException(it) }
    }

/** Script guess for a recognised line, used when the source language is 自动. */
internal fun detectLang(text: String): TranslateLang = when {
    text.any { it in '\u3040'..'\u30FF' } -> TranslateLang.Ja
    text.any { it in '\uAC00'..'\uD7AF' } -> TranslateLang.Ko
    text.any { it in "ñ¡¿" } -> TranslateLang.Es
    text.any { it in "ß" } -> TranslateLang.De
    text.any { it in "àâçèêëîïôùûÿœ" } -> TranslateLang.Fr
    text.any { it in "áéíóúü" } -> TranslateLang.Es
    text.any { it in "äöü" } -> TranslateLang.De
    else -> TranslateLang.En
}

/**
 * Scales a PCM16 chunk toward a target RMS so quiet playback still recognises well
 * (recognition models are level-sensitive). Gain is capped and samples hard-limited;
 * near-silent chunks pass through untouched so noise is not amplified into words.
 */
internal fun normalizePcm16(chunk: ByteArray, targetRms: Double = 0.12, maxGain: Double = 5.0): ByteArray {
    val rms = pcm16Rms(chunk)
    if (rms < 0.004 || rms >= targetRms) return chunk
    val gain = minOf(targetRms / rms, maxGain)
    if (gain <= 1.05) return chunk
    val out = ByteArray(chunk.size)
    var i = 0
    while (i + 1 < chunk.size) {
        val v = ((chunk[i].toInt() and 0xFF) or (chunk[i + 1].toInt() shl 8)).toShort().toInt()
        val scaled = (v * gain).toInt().coerceIn(-32768, 32767)
        out[i] = (scaled and 0xFF).toByte()
        out[i + 1] = ((scaled shr 8) and 0xFF).toByte()
        i += 2
    }
    return out
}

/** Splits long lines at sentence boundaries so no single request/model call chokes. */
internal fun splitForTranslate(text: String, maxChars: Int = 350): List<String> {
    val clean = text.trim()
    if (clean.length <= maxChars) return listOf(clean)
    val parts = mutableListOf<String>()
    var rest = clean
    while (rest.length > maxChars) {
        val window = rest.substring(0, maxChars)
        var cut = maxOf(window.lastIndexOf(". "), window.lastIndexOf("。"), window.lastIndexOf("! "),
            window.lastIndexOf("? "), window.lastIndexOf("; "), window.lastIndexOf(", "))
        if (cut < maxChars / 3) cut = window.lastIndexOf(' ')
        if (cut <= 0) cut = maxChars - 1
        parts += rest.substring(0, cut + 1).trim()
        rest = rest.substring(cut + 1).trim()
    }
    if (rest.isNotEmpty()) parts += rest
    return parts.filter { it.isNotEmpty() }
}

internal fun isMostlyChinese(text: String): Boolean {
    val letters = text.filter { it.isLetter() }
    if (letters.isEmpty()) return false
    val han = letters.count { it in '\u4E00'..'\u9FFF' }
    val kanaHangul = letters.count { it in '\u3040'..'\u30FF' || it in '\uAC00'..'\uD7AF' }
    return kanaHangul == 0 && han.toFloat() / letters.length > 0.6f
}

/** Normalised similarity in 0..1 (1 = same line), for OCR de-duplication. */
internal fun textSimilarity(a: String, b: String): Float {
    fun norm(s: String) = s.lowercase().filter { it.isLetterOrDigit() }
    val x = norm(a); val y = norm(b)
    if (x.isEmpty() || y.isEmpty()) return 0f
    if (x == y) return 1f
    if (x.contains(y) || y.contains(x)) return minOf(x.length, y.length).toFloat() / maxOf(x.length, y.length)
    // Dice coefficient over character bigrams: cheap and stable for subtitle lines.
    fun bigrams(s: String) = if (s.length < 2) setOf(s) else (0 until s.length - 1).map { s.substring(it, it + 2) }.toSet()
    val bx = bigrams(x); val by = bigrams(y)
    return 2f * bx.intersect(by).size / (bx.size + by.size)
}

/**
 * Translation to Chinese, fastest first:
 * 1. ML Kit Translate on-device (model downloads once per language, then offline and
 *    near-instant — this is what fixed the "太慢 / 翻译不了" online-only path);
 * 2. keyless online endpoints (Google with auto-detect retry, MyMemory) while the model
 *    is still downloading or if the on-device call fails.
 * Long lines are split at sentence boundaries; results are LRU-cached.
 */
internal object FastTranslator {
    private val cache = object : LinkedHashMap<String, String>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>) = size > 400
    }
    private val clients = mutableMapOf<TranslateLang, Translator>()
    private val modelReady = mutableSetOf<TranslateLang>()
    private val downloading = mutableSetOf<TranslateLang>()
    private val modelFailUntil = mutableMapOf<TranslateLang, Long>()
    @Volatile var onModelStatus: ((String?) -> Unit)? = null
    private val langId by lazy {
        LanguageIdentification.getClient(
            LanguageIdentificationOptions.Builder().setConfidenceThreshold(0.45f).build())
    }

    private fun client(lang: TranslateLang): Translator = synchronized(clients) {
        clients.getOrPut(lang) {
            Translation.getClient(
                TranslatorOptions.Builder()
                    .setSourceLanguage(TranslateLanguage.fromLanguageTag(lang.id) ?: TranslateLanguage.ENGLISH)
                    .setTargetLanguage(TranslateLanguage.CHINESE)
                    .build())
        }
    }

    /** Kicks off the one-time model download in the background; online covers meanwhile. */
    private fun ensureModel(lang: TranslateLang) {
        synchronized(downloading) {
            if (lang in modelReady || lang in downloading) return
            if ((modelFailUntil[lang] ?: 0L) > System.currentTimeMillis()) return
            downloading += lang
        }
        val translator = client(lang)
        val model = TranslateRemoteModel.Builder(
            TranslateLanguage.fromLanguageTag(lang.id) ?: TranslateLanguage.ENGLISH).build()
        RemoteModelManager.getInstance().isModelDownloaded(model)
            .addOnSuccessListener { downloaded ->
                if (downloaded) {
                    synchronized(downloading) { downloading -= lang; modelReady += lang }
                } else {
                    onModelStatus?.invoke("正在下载${lang.label}本机翻译模型（约 30MB，下载后离线秒翻）…")
                    translator.downloadModelIfNeeded(DownloadConditions.Builder().build())
                        .addOnSuccessListener {
                            synchronized(downloading) { downloading -= lang; modelReady += lang }
                            onModelStatus?.invoke(null)
                        }
                        .addOnFailureListener {
                            synchronized(downloading) {
                                downloading -= lang
                                modelFailUntil[lang] = System.currentTimeMillis() + 10 * 60_000
                            }
                            onModelStatus?.invoke("本机翻译模型下载失败，暂用联网翻译")
                        }
                }
            }
            .addOnFailureListener { synchronized(downloading) { downloading -= lang } }
    }

    @Volatile private var lastAutoLang: TranslateLang? = null
    @Volatile private var lastAutoAt = 0L

    private suspend fun resolveLang(text: String, lang: TranslateLang): TranslateLang {
        if (lang != TranslateLang.Auto) return lang
        // Same programme, same language: reuse the last identification for 15 s instead of
        // paying language-id on every growing partial.
        lastAutoLang?.let {
            if (System.currentTimeMillis() - lastAutoAt < 15_000) return it
        }
        val byScript = detectLang(text)
        if (byScript == TranslateLang.Ja || byScript == TranslateLang.Ko) {
            lastAutoLang = byScript; lastAutoAt = System.currentTimeMillis()
            return byScript
        }
        // Latin script: let ML Kit language-id tell en/es/fr/de apart instead of guessing English
        // (wrong source language was a main cause of "有些翻译不了").
        val tag = runCatching { withTimeoutOrNull(1_500) { langId.identifyLanguage(text).awaitTask() } }
            .getOrNull()
        val resolved = TranslateLang.of(tag?.substringBefore('-'))
            .takeIf { it != TranslateLang.Auto } ?: byScript
        lastAutoLang = resolved; lastAutoAt = System.currentTimeMillis()
        return resolved
    }

    /** Returns the Chinese translation, or null when every channel failed (caller shows original). */
    suspend fun translate(text: String, lang: TranslateLang): String? {
        if (isMostlyChinese(text)) return text
        val src = resolveLang(text, lang)
        val key = "${src.id}|$text"
        synchronized(cache) { cache[key] }?.let { return it }
        ensureModel(src)
        val chunks = splitForTranslate(text)
        val out = StringBuilder()
        for (chunk in chunks) {
            val piece = translateChunk(chunk, src) ?: return null
            out.append(piece)
        }
        val result = out.toString().trim().ifBlank { return null }
        synchronized(cache) { cache[key] = result }
        return result
    }

    // Channel cooldowns: a channel that just failed (e.g. Google unreachable from mainland
    // networks, MyMemory quota exhausted) is skipped for a while instead of taxing every
    // line with its full timeout — that serial timeout chain was the main "说几句话才翻出来"
    // and "翻译失败" cause.
    private val cooldownUntil = mutableMapOf<String, Long>()
    private fun cooledDown(channel: String): Boolean =
        synchronized(cooldownUntil) { (cooldownUntil[channel] ?: 0L) > System.currentTimeMillis() }
    private fun coolDown(channel: String, ms: Long = 45_000) =
        synchronized(cooldownUntil) { cooldownUntil[channel] = System.currentTimeMillis() + ms }

    /**
     * Pre-warms everything the first line would otherwise wait for: ML Kit model check /
     * download and the Bing translator token. Called when the user manually enables a mode.
     */
    fun warmUp(lang: TranslateLang) {
        if (lang != TranslateLang.Auto) ensureModel(lang)
        Thread { runCatching { bingSession() } }.apply { isDaemon = true; start() }
    }

    /**
     * Staggered race, first success wins and cancels the rest:
     * tier 1 (immediate): ML Kit on-device when its model is ready, Bing (reachable from
     * mainland networks, good quality); tier 2 (after 350 ms): Google, MyMemory.
     * Worst case is one short timeout (~2.5 s), never the sum of every channel.
     */
    private suspend fun translateChunk(text: String, src: TranslateLang): String? = coroutineScope {
        val jobs = mutableListOf<kotlinx.coroutines.Deferred<String?>>()
        if (synchronized(downloading) { src in modelReady }) {
            jobs += async {
                runCatching { withTimeoutOrNull(2_500) { client(src).translate(text).awaitTask() } }
                    .getOrNull()?.trim()?.ifBlank { null }
            }
        }
        if (!cooledDown("bing")) {
            jobs += async(Dispatchers.IO) {
                runCatching { bing(text, src) }.getOrNull().also { if (it == null) coolDown("bing", 20_000) }
            }
        }
        if (!cooledDown("google")) {
            jobs += async(Dispatchers.IO) {
                delay(350)
                runCatching { google(text, src.id) }.getOrNull()
                    ?: runCatching { google(text, "auto") }.getOrNull()
                    .also { if (it == null) coolDown("google") }
            }
        }
        if (!cooledDown("mymemory")) {
            jobs += async(Dispatchers.IO) {
                delay(350)
                runCatching { myMemory(text, src) }.getOrNull().also { if (it == null) coolDown("mymemory") }
            }
        }
        var result: String? = null
        val pending = jobs.toMutableList()
        while (pending.isNotEmpty() && result == null) {
            val done = select<kotlinx.coroutines.Deferred<String?>> {
                pending.forEach { job -> job.onAwait { job } }
            }
            pending.remove(done)
            result = runCatching { done.await() }.getOrNull()
        }
        pending.forEach { it.cancel() }
        result
    }

    private fun open(url: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 1_800; readTimeout = 2_500
            setRequestProperty("User-Agent", UA)
        }

    private fun get(url: String): String {
        val conn = open(url)
        try {
            if (conn.responseCode !in 200..299) error("HTTP ${conn.responseCode}")
            return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally { conn.disconnect() }
    }

    private fun postForm(url: String, form: String, referer: String, cookie: String?): Pair<Int, String> {
        val conn = open(url).apply {
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            setRequestProperty("Referer", referer)
            if (!cookie.isNullOrBlank()) setRequestProperty("Cookie", cookie)
        }
        try {
            conn.outputStream.use { it.write(form.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            return code to body
        } finally { conn.disconnect() }
    }

    // ── Bing translator (Microsoft): reachable where Google is not, quality is good.
    // Needs the IG + abuse-prevention token/key scraped from the translator page; cached
    // ~50 min and refreshed once on 401.
    private data class BingSession(val ig: String, val token: String, val key: String, val cookie: String, val at: Long)
    @Volatile private var bingCached: BingSession? = null

    private fun bingSession(force: Boolean = false): BingSession? {
        val cached = bingCached
        if (!force && cached != null && System.currentTimeMillis() - cached.at < 50 * 60_000) return cached
        val conn = open("https://www.bing.com/translator")
        try {
            if (conn.responseCode !in 200..299) return null
            val cookies = conn.headerFields["Set-Cookie"].orEmpty()
                .map { it.substringBefore(';') }.joinToString("; ")
            val html = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val ig = Regex("""IG:"([^"]+)"""").find(html)?.groupValues?.get(1) ?: return null
            val helper = Regex("""params_AbusePreventionHelper = \[(\d+),"([^"]+)"""").find(html)
                ?: return null
            val session = BingSession(ig, helper.groupValues[2], helper.groupValues[1], cookies, System.currentTimeMillis())
            bingCached = session
            return session
        } finally { conn.disconnect() }
    }

    private fun bingLang(src: TranslateLang): String = when (src) {
        TranslateLang.En -> "en"; TranslateLang.Ja -> "ja"; TranslateLang.Ko -> "ko"
        TranslateLang.Es -> "es"; TranslateLang.Fr -> "fr"; TranslateLang.De -> "de"
        TranslateLang.Auto -> "auto-detect"
    }

    private fun bing(text: String, src: TranslateLang): String? {
        repeat(2) { attempt ->
            val session = bingSession(force = attempt > 0) ?: return null
            val form = listOf(
                "fromLang" to bingLang(src), "to" to "zh-Hans", "text" to text,
                "token" to session.token, "key" to session.key,
            ).joinToString("&") { "${it.first}=${URLEncoder.encode(it.second, "UTF-8")}" }
            val (code, body) = postForm(
                "https://www.bing.com/ttranslatev3?isVertical=1&IG=${session.ig}&IID=translator.5023.1",
                form, "https://www.bing.com/translator", session.cookie,
            )
            if (code == 401 && attempt == 0) return@repeat // stale token: refresh once
            if (code !in 200..299) return null
            val arr = runCatching { JSONArray(body) }.getOrNull() ?: return null
            val translations = arr.optJSONObject(0)?.optJSONArray("translations") ?: return null
            val out = translations.optJSONObject(0)?.optString("text")?.trim().orEmpty()
            return out.ifBlank { null }
        }
        return null
    }

    private fun google(text: String, sl: String): String? {
        val q = URLEncoder.encode(text, "UTF-8")
        val body = get("https://translate.googleapis.com/translate_a/single?client=gtx&sl=$sl&tl=zh-CN&dt=t&q=$q")
        val segments = JSONArray(body).optJSONArray(0) ?: return null
        val sb = StringBuilder()
        for (i in 0 until segments.length()) segments.optJSONArray(i)?.optString(0)?.let(sb::append)
        return sb.toString().trim().ifBlank { null }
    }

    private fun myMemory(text: String, src: TranslateLang): String? {
        val q = URLEncoder.encode(text.take(450), "UTF-8")
        val body = get("https://api.mymemory.translated.net/get?q=$q&langpair=${src.id}%7Czh")
        val json = JSONObject(body)
        if (json.optInt("responseStatus") != 200) return null
        val out = json.optJSONObject("responseData")?.optString("translatedText")?.trim().orEmpty()
        if (out.isBlank() || out.contains("MYMEMORY WARNING") || out.contains("INVALID")) return null
        return out
    }

    private const val UA =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"
}

/**
 * On-device recognition models, downloaded on first use of 原声识别/麦克风 (never bundled):
 * - SenseVoiceSmall int8 (~240 MB) for 自动/英语/日语/韩语: one multilingual model with
 *   language identification, far more accurate on colloquial dialogue than Vosk small.
 * - Whisper base int8 (~160 MB) for 西班牙语/法语/德语, which SenseVoice does not cover.
 * Files come from the sherpa-onnx authors' Hugging Face repos (hf-mirror first for mainland
 * reachability, huggingface.co fallback) and are SHA-256 verified before use; downloads
 * resume from the partial file, so a dropped connection does not restart 240 MB.
 */
internal data class AsrFile(val name: String, val sha256: String, val sizeBytes: Long)

internal data class AsrModel(val dirName: String, val label: String, val repo: String, val files: List<AsrFile>) {
    val sizeMb: Int get() = (files.sumOf { it.sizeBytes } / 1_000_000).toInt()
}

internal object AsrModels {
    // SHA-256 measured from the official repos on 2026-12-16.
    val senseVoice = AsrModel(
        "sense-voice", "SenseVoice 多语言", "csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17",
        listOf(
            AsrFile("model.int8.onnx", "c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51", 239_233_841),
            AsrFile("tokens.txt", "f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc", 315_894),
        ),
    )
    val whisperBase = AsrModel(
        "whisper-base", "Whisper 多语言", "csukuangfj/sherpa-onnx-whisper-base",
        listOf(
            AsrFile("base-encoder.int8.onnx", "0b8fb1304b6109976038efff5ace81720e00386f3ff6b54ee8c75291ca0a1e11", 29_120_534),
            AsrFile("base-decoder.int8.onnx", "9759d217388a01b3a4c7c15533201067b48ae819c4daafc8624e64b9409dc02d", 130_672_026),
            AsrFile("base-tokens.txt", "b34b360dbb493e781e479794586d661700670d65564001f23024971d1f2fa126", 816_730),
        ),
    )

    /** 自动/英/日/韩走 SenseVoice（自动识别语言）；西/法/德走 Whisper。 */
    fun of(lang: TranslateLang): AsrModel = when (lang) {
        TranslateLang.Es, TranslateLang.Fr, TranslateLang.De -> whisperBase
        else -> senseVoice
    }

    fun dir(ctx: Context, model: AsrModel) = File(ctx.filesDir, "asr/${model.dirName}")

    fun ready(ctx: Context, model: AsrModel): Boolean {
        val marker = File(dir(ctx, model), ".ready")
        return marker.isFile && marker.readText().trim() == model.files.joinToString(",") { it.sha256 }
    }

    /** Downloads (resumable), verifies and installs [model]; [onProgress] receives 0..1. */
    suspend fun ensure(ctx: Context, model: AsrModel, onProgress: (Float) -> Unit): File = withContext(Dispatchers.IO) {
        // Reclaim the old Vosk models' storage; the engine no longer exists.
        runCatching { File(ctx.filesDir, "vosk").deleteRecursively() }
        val target = dir(ctx, model).apply { mkdirs() }
        if (ready(ctx, model)) return@withContext target
        val totalBytes = model.files.sumOf { it.sizeBytes }
        var doneBytes = 0L
        for (file in model.files) {
            val dest = File(target, file.name)
            if (dest.isFile && dest.length() == file.sizeBytes && sha256(dest) == file.sha256) {
                doneBytes += file.sizeBytes
                onProgress(doneBytes.toFloat() / totalBytes)
                continue
            }
            download(model, file, File(target, file.name + ".part")) { fileDone ->
                onProgress(((doneBytes + fileDone).toFloat() / totalBytes).coerceIn(0f, 1f))
            }
            val part = File(target, file.name + ".part")
            if (sha256(part) != file.sha256) {
                part.delete()
                error("模型文件 ${file.name} 校验失败，已删除，请重试")
            }
            dest.delete()
            check(part.renameTo(dest)) { "模型保存失败" }
            doneBytes += file.sizeBytes
        }
        File(target, ".ready").writeText(model.files.joinToString(",") { it.sha256 })
        target
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun download(model: AsrModel, file: AsrFile, part: File, onBytes: (Long) -> Unit) {
        var lastError: Exception? = null
        for (host in listOf("hf-mirror.com", "huggingface.co")) {
            try {
                downloadFrom("https://$host/${model.repo}/resolve/main/${file.name}", file, part, onBytes)
                return
            } catch (e: Exception) {
                lastError = e
            }
        }
        error("模型下载失败：${lastError?.message ?: "网络不可用"}，请检查网络后重试（已下载部分会续传）")
    }

    private fun downloadFrom(url: String, file: AsrFile, part: File, onBytes: (Long) -> Unit) {
        var have = if (part.isFile) part.length() else 0L
        if (have > file.sizeBytes) { part.delete(); have = 0 }
        if (have == file.sizeBytes) { onBytes(have); return }
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000; readTimeout = 60_000
            setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) XDJ/1.0")
            if (have > 0) setRequestProperty("Range", "bytes=$have-")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) error("HTTP $code")
            val append = have > 0 && code == 206
            if (!append) have = 0
            conn.inputStream.use { input ->
                java.io.FileOutputStream(part, append).use { out ->
                    val buf = ByteArray(64 * 1024)
                    var done = have
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n); done += n
                        onBytes(done)
                    }
                }
            }
            if (part.length() != file.sizeBytes) error("下载不完整（${part.length()}/${file.sizeBytes}）")
        } finally { conn.disconnect() }
    }
}

/**
 * sherpa-onnx native runtime, downloaded on first voice use instead of bundled in the APK
 * (libonnxruntime.so + libsherpa-onnx-jni.so are ~7.5 MB compressed). The files are the
 * exact binaries from the official sherpa-onnx v1.12.14 AAR, fetched as HTTP Range slices
 * of that AAR (only this ABI's two entries, ~7.5 MB instead of the 40 MB all-ABI AAR),
 * inflated and SHA-256 verified; if a server ignores Range, the whole AAR is downloaded
 * and the entries extracted. Voice recognition already downloads a 160-240 MB model on
 * first use, so the runtime rides along; afterwards everything is offline.
 */
internal object AsrRuntime {
    private const val AAR_URL =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/v1.12.14/sherpa-onnx-1.12.14.aar"

    /** [dataOffset]/[compSize] locate the deflated entry inside the official AAR. */
    internal data class Lib(
        val name: String, val sha256: String, val sizeBytes: Long,
        val dataOffset: Long, val compSize: Long,
    )

    // Offsets/sizes/SHA-256 measured from the official v1.12.14 AAR on 2026-12-17;
    // the extracted .so are byte-identical to the ones previously bundled in jniLibs.
    internal val libsByAbi: Map<String, List<Lib>> = mapOf(
        "arm64-v8a" to listOf(
            Lib("libonnxruntime.so", "c7c0e6b0f9c364a4df4bfc9a3a3576b691899e96f4d9beb60f3b3a7ce4bf572c", 15_988_232, 177_102, 5_697_520),
            Lib("libsherpa-onnx-jni.so", "637b811e07bd23a3f542618ab73a81437c4fffc9f744ffc2a38f6c13b127ce42", 4_879_832, 7_951_657, 1_826_259),
        ),
        "armeabi-v7a" to listOf(
            Lib("libonnxruntime.so", "09c3a17780b666fb1b49e22bcfba76ab3c7185342c06b69eb10cc7ee7210c008", 11_098_292, 9_778_027, 5_256_622),
            Lib("libsherpa-onnx-jni.so", "ae81fbdefb9f9322ac1001de10702e4e70ebe4107950d48ab2ba910436aa5ccd", 3_351_428, 16_891_148, 1_634_100),
        ),
    )

    fun abi(): String? = android.os.Build.SUPPORTED_ABIS.firstOrNull { it in libsByAbi }

    private fun dir(ctx: Context, abi: String) = File(ctx.filesDir, "asr/runtime-1.12.14/$abi")

    fun ready(ctx: Context): Boolean {
        val abi = abi() ?: return false
        val libs = libsByAbi.getValue(abi)
        val marker = File(dir(ctx, abi), ".ready")
        return marker.isFile && marker.readText().trim() == libs.joinToString(",") { it.sha256 } &&
            libs.all { File(dir(ctx, abi), it.name).length() == it.sizeBytes }
    }

    /** Downloads (resumable), verifies and loads the runtime; [onProgress] receives 0..1. */
    suspend fun ensure(ctx: Context, onProgress: (Float) -> Unit) = withContext(Dispatchers.IO) {
        val abi = abi() ?: error("当前设备架构不支持原声识别，可改用屏幕字幕")
        val libs = libsByAbi.getValue(abi)
        val target = dir(ctx, abi).apply { mkdirs() }
        if (!ready(ctx)) {
            val total = libs.sumOf { it.compSize }
            var done = 0L
            for (lib in libs) {
                val dest = File(target, lib.name)
                if (dest.isFile && dest.length() == lib.sizeBytes && sha256(dest) == lib.sha256) {
                    done += lib.compSize; onProgress(done.toFloat() / total); continue
                }
                downloadLib(abi, lib, target) { libDone ->
                    onProgress(((done + libDone).toFloat() / total).coerceIn(0f, 1f))
                }
                done += lib.compSize
            }
            File(target, ".ready").writeText(libs.joinToString(",") { it.sha256 })
        }
        load(target, libs)
    }

    private fun load(target: File, libs: List<Lib>) {
        if (com.k2fsa.sherpa.onnx.SherpaNative.loaded) return
        synchronized(this) {
            if (com.k2fsa.sherpa.onnx.SherpaNative.loaded) return
            // onnxruntime first: libsherpa-onnx-jni has it as DT_NEEDED by soname.
            for (lib in libs) { val f = File(target, lib.name); f.setReadOnly(); System.load(f.absolutePath) }
            com.k2fsa.sherpa.onnx.SherpaNative.loaded = true
        }
    }

    private fun downloadLib(abi: String, lib: Lib, target: File, onBytes: (Long) -> Unit) {
        val part = File(target, lib.name + ".deflate.part")
        var have = if (part.isFile) part.length() else 0L
        if (have > lib.compSize) { part.delete(); have = 0 }
        if (have < lib.compSize) {
            val conn = (URL(AAR_URL).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000; readTimeout = 60_000
                setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) XDJ/1.0")
                setRequestProperty("Range", "bytes=${lib.dataOffset + have}-${lib.dataOffset + lib.compSize - 1}")
            }
            try {
                when (conn.responseCode) {
                    206 -> conn.inputStream.use { input ->
                        java.io.FileOutputStream(part, have > 0).use { out ->
                            val buf = ByteArray(64 * 1024); var done = have
                            while (true) {
                                val n = input.read(buf); if (n < 0) break
                                out.write(buf, 0, n); done += n; onBytes(done)
                            }
                        }
                    }
                    // Server ignored Range: fall back to the whole AAR and extract.
                    200 -> { conn.disconnect(); downloadWholeAar(abi, target, onBytes); return }
                    else -> error("识别运行时下载失败：HTTP ${conn.responseCode}，请检查网络后重试")
                }
            } finally { conn.disconnect() }
        }
        if (part.length() != lib.compSize) {
            error("识别运行时下载不完整，请检查网络后重试（已下载部分会续传）")
        }
        val dest = File(target, lib.name)
        val tmp = File(target, lib.name + ".tmp")
        inflateRaw(part, tmp)
        if (tmp.length() != lib.sizeBytes || sha256(tmp) != lib.sha256) {
            tmp.delete(); part.delete()
            error("识别运行时校验失败，已删除，请重试")
        }
        dest.delete(); check(tmp.renameTo(dest)) { "识别运行时保存失败" }
        part.delete()
    }

    private fun downloadWholeAar(abi: String, target: File, onBytes: (Long) -> Unit) {
        val aar = File(target, "sherpa-onnx-1.12.14.aar.part")
        val conn = (URL(AAR_URL).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000; readTimeout = 60_000
            setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) XDJ/1.0")
        }
        try {
            if (conn.responseCode !in 200..299) error("识别运行时下载失败：HTTP ${conn.responseCode}")
            conn.inputStream.use { input ->
                java.io.FileOutputStream(aar).use { out ->
                    val buf = ByteArray(64 * 1024); var done = 0L
                    while (true) {
                        val n = input.read(buf); if (n < 0) break
                        out.write(buf, 0, n); done += n; onBytes(done)
                    }
                }
            }
        } finally { conn.disconnect() }
        java.util.zip.ZipFile(aar).use { zip ->
            for (lib in libsByAbi.getValue(abi)) {
                val entry = zip.getEntry("jni/$abi/${lib.name}") ?: error("识别运行时包不完整")
                val tmp = File(target, lib.name + ".tmp")
                zip.getInputStream(entry).use { input ->
                    java.io.FileOutputStream(tmp).use { input.copyTo(it) }
                }
                if (tmp.length() != lib.sizeBytes || sha256(tmp) != lib.sha256) {
                    tmp.delete(); error("识别运行时校验失败，已删除，请重试")
                }
                val dest = File(target, lib.name); dest.delete()
                check(tmp.renameTo(dest)) { "识别运行时保存失败" }
            }
        }
        aar.delete()
    }

    /** Inflates a raw-deflate zip entry slice to [dest]. */
    internal fun inflateRaw(src: File, dest: File) {
        java.util.zip.InflaterInputStream(
            src.inputStream(), java.util.zip.Inflater(true),
        ).use { input ->
            java.io.FileOutputStream(dest).use { input.copyTo(it) }
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf); if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}

/** SenseVoice emits language/emotion/event tags in some builds; never show them as subtitles. */
internal fun cleanAsrText(text: String): String =
    text.replace(Regex("<\\|[^|]*\\|>"), "").replace(Regex("\\s+"), " ").trim()

/** PCM16 chunk → float samples in -1..1 for sherpa-onnx. */
internal fun pcm16ToFloat(chunk: ByteArray): FloatArray {
    val out = FloatArray(chunk.size / 2)
    for (i in out.indices) {
        val v = ((chunk[i * 2].toInt() and 0xFF) or (chunk[i * 2 + 1].toInt() shl 8)).toShort()
        out[i] = v / 32768f
    }
    return out
}

/**
 * Owns one player screen's translation: mode/language/font state, the OCR loop, the voice
 * recogniser and the overlay line. Providers keep it decoupled from the session/composables.
 */
@Stable
internal class TranslateController(
    private val ctx: Context,
    private val scope: CoroutineScope,
    private val textureView: () -> TextureView?,
    private val playing: () -> Boolean,
    private val episodeKey: () -> String,
) {
    // Always off on entry: the on-state is not persisted, manual enable only.
    var mode by mutableStateOf(TranslateMode.Off); private set
    var lang by mutableStateOf(TranslatePrefs.lang(ctx)); private set
    var fontSp by mutableFloatStateOf(TranslatePrefs.fontSp(ctx)); private set
    var showOriginal by mutableStateOf(TranslatePrefs.showOriginal(ctx)); private set
    var bgAlpha by mutableFloatStateOf(TranslatePrefs.bgAlpha(ctx)); private set
    var posX by mutableFloatStateOf(TranslatePrefs.posX(ctx)); private set
    var posY by mutableFloatStateOf(TranslatePrefs.posY(ctx)); private set

    var original by mutableStateOf(""); private set
    var translated by mutableStateOf(""); private set
    /** Downloading / recognising / error line shown in the panel and as a small pill over video. */
    var status by mutableStateOf<String?>(null); private set
    var downloadProgress by mutableFloatStateOf(-1f); private set

    /** Set by the player screen: runs the RECORD_AUDIO + MediaProjection system prompts. */
    var requestCaptureAuth: (() -> Unit)? = null
    /** Set by the player screen: runs only the RECORD_AUDIO prompt (麦克风 mode, no projection). */
    var requestMicAuth: (() -> Unit)? = null
    private var translateJob: Job? = null
    private var partialJob: Job? = null
    private var lineToken = 0
    private var lastPartialAt = 0L
    private var lastPartialText = ""
    private var authWaiter: kotlinx.coroutines.CompletableDeferred<Boolean>? = null
    private var lastReauthAt = 0L

    private var job: Job? = null
    private var generation = 0
    private var lastEpisodeKey = ""
    private var lastOriginalAt = 0L

    val active: Boolean get() = mode != TranslateMode.Off

    fun applyMode(m: TranslateMode) {
        if (m == mode) return
        mode = m; TranslatePrefs.setPreferredMode(ctx, m)
        if (m != TranslateMode.Off) FastTranslator.warmUp(lang)
        restart()
    }

    fun applyLang(l: TranslateLang) {
        if (l == lang) return
        lang = l; TranslatePrefs.setLang(ctx, l); restart()
    }

    fun applyFontSp(sp: Float) { fontSp = sp.coerceIn(14f, 26f); TranslatePrefs.setFontSp(ctx, fontSp) }
    fun applyShowOriginal(on: Boolean) { showOriginal = on; TranslatePrefs.setShowOriginal(ctx, on) }
    fun applyBgAlpha(a: Float) { bgAlpha = a.coerceIn(0f, 0.92f); TranslatePrefs.setBgAlpha(ctx, bgAlpha) }
    fun applyPos(x: Float, y: Float) {
        posX = x.coerceIn(0f, 1f); posY = y.coerceIn(0f, 1f); TranslatePrefs.setPos(ctx, posX, posY)
    }

    /** Called when the player screen appears; translation always starts off here. */
    fun start() {
        FastTranslator.onModelStatus = { message ->
            if (active && (status == null || status!!.contains("翻译模型"))) status = message
        }
        SystemAudioCapture.onEvent = { message ->
          if (mode == TranslateMode.Voice && message != null) {
            status = message
            // Token revoked / capture died while translation is on: re-request
            // authorisation automatically instead of silently never recognising again
            // (the "屏幕共享关了，再看别的电影识别不了" failure). Guarded so a device
            // that keeps failing does not loop the system prompt.
            val now = System.currentTimeMillis()
            if (!SystemAudioCapture.granted && authWaiter == null && job != null &&
                now - lastReauthAt > 15_000
            ) {
                lastReauthAt = now
                restart()
            }
          }
        }
        // Entering the player always starts with translation off (manual enable only);
        // make sure no stale capture/service from a previous session lingers either.
        if (mode != TranslateMode.Voice) SystemAudioCapture.release(ctx)
    }

    fun dispose() {
        generation++
        job?.cancel(); job = null
        authWaiter?.complete(false); authWaiter = null
        SystemAudioCapture.onEvent = null
        FastTranslator.onModelStatus = null
        // Leaving the player syncs capture off with the switch: capture, token and
        // foreground service all stop. Next entry starts off; manual enable re-requests.
        mode = TranslateMode.Off
        SystemAudioCapture.release(ctx)
    }

    /** System prompt result, forwarded by the player screen's activity-result launchers. */
    fun onProjectionResult(resultCode: Int, data: android.content.Intent?) {
        if (resultCode == android.app.Activity.RESULT_OK && data != null) {
            runCatching { SystemAudioCapture.startWithToken(ctx, resultCode, data) }
                .onSuccess { authWaiter?.complete(true) }
                .onFailure {
                    status = "系统声音捕获启动失败：${it.message ?: "未知错误"}，播放不受影响"
                    authWaiter?.complete(false)
                }
        } else {
            status = "未授予系统声音捕获授权，原声识别未开启，播放不受影响"
            authWaiter?.complete(false)
        }
        authWaiter = null
    }

    fun onMicResult(granted: Boolean) {
        if (!granted) status = "未授予录音权限，麦克风识别未开启，播放不受影响"
        authWaiter?.complete(granted)
        authWaiter = null
    }

    fun onCaptureDenied(message: String) {
        status = message
        authWaiter?.complete(false)
        authWaiter = null
    }

    private fun restart() {
        generation++
        job?.cancel(); job = null
        translateJob?.cancel(); partialJob?.cancel()
        authWaiter?.complete(false); authWaiter = null
        SystemAudioCapture.listener = null
        // Screen sharing is synced to the switch: only 原声识别 keeps it running;
        // off / 麦克风 / 屏幕字幕 stop capture and the foreground service together.
        if (mode != TranslateMode.Voice) SystemAudioCapture.release(ctx)
        original = ""; translated = ""; status = null; downloadProgress = -1f
        lastOriginalAt = 0L
        val gen = generation
        job = when (mode) {
            TranslateMode.Off -> null
            TranslateMode.Screen -> scope.launch { screenLoop(gen) }
            TranslateMode.Voice -> scope.launch { voiceLoop(gen, mic = false) }
            TranslateMode.Mic -> scope.launch { voiceLoop(gen, mic = true) }
        }
    }

    private fun clearIfEpisodeChanged(): Boolean {
        val key = episodeKey()
        if (key == lastEpisodeKey) return false
        lastEpisodeKey = key
        original = ""; translated = ""; lastOriginalAt = 0L
        return true
    }

    /**
     * Shows [text] (de-duplicated) and translates it without blocking the caller: OCR and
     * recognition loops keep running while translation is in flight (the old sequential
     * await was the main source of lag). A newer line cancels the older translation.
     */
    private fun present(text: String, gen: Int, force: Boolean = false) {
        val clean = text.replace(Regex("\\s+"), " ").trim()
        if (clean.length < 2) return
        if (!force && textSimilarity(clean, original) > 0.85f) { lastOriginalAt = System.currentTimeMillis(); return }
        original = clean
        lastOriginalAt = System.currentTimeMillis()
        if (isMostlyChinese(clean)) { translated = clean; status = null; return }
        val token = ++lineToken
        translateJob?.cancel()
        translateJob = scope.launch {
            val out = FastTranslator.translate(clean, lang)
            if (gen != generation || token != lineToken) return@launch
            if (out != null) { translated = out; if (status?.startsWith("翻译失败") == true) status = null }
            else { translated = ""; status = "翻译失败（本机模型与联网翻译都不可用），先显示原文" }
        }
    }

    /** Early translation of a still-growing recognition partial, throttled; final corrects it. */
    private fun presentPartial(partial: String, gen: Int) {
        val now = System.currentTimeMillis()
        if (partial.length < 4) return
        if (now - lastPartialAt < 300) return
        if (textSimilarity(partial, lastPartialText) > 0.92f) return
        lastPartialAt = now; lastPartialText = partial
        val token = ++lineToken
        partialJob?.cancel()
        partialJob = scope.launch {
            val out = FastTranslator.translate(partial, lang) ?: return@launch
            if (gen != generation || token != lineToken) return@launch
            translated = out
        }
    }

    // ── 屏幕字幕 (OCR) ──────────────────────────────────────────────────────────────────────────

    private fun recognizerFor(l: TranslateLang): TextRecognizer = when (l) {
        TranslateLang.Ja -> TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
        TranslateLang.Ko -> TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
        else -> TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    private suspend fun ocr(recognizer: TextRecognizer, bitmap: Bitmap): String =
        suspendCancellableCoroutine { cont ->
            recognizer.process(InputImage.fromBitmap(bitmap, 0))
                .addOnSuccessListener { result ->
                    // Subtitle lines only: drop tiny fragments (logos, watermarks) by box height.
                    val lines = result.textBlocks.flatMap { it.lines }
                        .filter { (it.boundingBox?.height() ?: 0) >= bitmap.height * 0.10f }
                        .sortedBy { it.boundingBox?.top ?: 0 }
                        .map { it.text.trim() }
                        .filter { it.length >= 2 && it.any { c -> c.isLetter() } }
                    cont.resume(lines.joinToString(" "))
                }
                .addOnFailureListener { e -> if (cont.isActive) cont.resumeWithException(e) }
        }

    /** Bottom strip of the current frame, scaled for OCR; null when capture is impossible. */
    private fun captureSubtitleStrip(topFraction: Float = 0.66f): Bitmap? {
        val tv = textureView() ?: return null
        if (!tv.isAvailable || tv.width <= 0 || tv.height <= 0) return null
        val targetW = 720
        val targetH = (tv.height.toFloat() / tv.width * targetW).roundToInt().coerceIn(120, 1600)
        val frame = runCatching { tv.getBitmap(targetW, targetH) }.getOrNull() ?: return null
        val x = (frame.width * 0.03f).roundToInt()
        val y = (frame.height * topFraction).roundToInt()
        val w = (frame.width * 0.94f).roundToInt().coerceAtMost(frame.width - x)
        val h = (frame.height - y).coerceAtLeast(1)
        val strip = Bitmap.createBitmap(frame, x, y, w, h)
        if (strip !== frame) frame.recycle()
        return strip
    }

    /** Cheap luminance fingerprint: identical frames skip OCR entirely. */
    private fun stripFingerprint(bmp: Bitmap): Long {
        var hash = 1469598103934665603L
        val cols = 24; val rows = 6
        for (r in 0 until rows) for (c in 0 until cols) {
            val x = (bmp.width * (c + 0.5f) / cols).toInt().coerceIn(0, bmp.width - 1)
            val y = (bmp.height * (r + 0.5f) / rows).toInt().coerceIn(0, bmp.height - 1)
            val px = bmp.getPixel(x, y)
            val lum = ((px shr 16 and 0xFF) * 3 + (px shr 8 and 0xFF) * 6 + (px and 0xFF)) / 10
            hash = (hash xor (lum / 16).toLong()) * 1099511628211L
        }
        return hash
    }

    private suspend fun screenLoop(gen: Int) {
        // 自动: probe Latin → Japanese → Korean until one reads something, then stick with it.
        val probes = if (lang == TranslateLang.Auto)
            listOf(TranslateLang.En, TranslateLang.Ja, TranslateLang.Ko) else listOf(lang)
        var probeIndex = 0
        var emptyStreak = 0
        var captureFailures = 0
        var lastFingerprint = 0L
        var wideProbe = false
        var recognizer = recognizerFor(probes[0])
        status = "屏幕字幕识别中…"
        try {
            while (gen == generation) {
                val loopStart = System.currentTimeMillis()
                clearIfEpisodeChanged()
                if (!playing()) { delay(450); continue }
                val strip = withContext(Dispatchers.Default) { captureSubtitleStrip(if (wideProbe) 0.50f else 0.66f) }
                if (strip == null) {
                    if (++captureFailures >= 3) status = "无法截取画面（可能受安全表面/DRM 限制），屏幕字幕不可用"
                    delay(900); continue
                }
                captureFailures = 0
                val fingerprint = withContext(Dispatchers.Default) { stripFingerprint(strip) }
                if (fingerprint == lastFingerprint && original.isNotEmpty()) {
                    strip.recycle()
                    lastOriginalAt = System.currentTimeMillis()
                    delay(300); continue
                }
                lastFingerprint = fingerprint
                val text = try {
                    withContext(Dispatchers.Default) { ocr(recognizer, strip) }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { "" } finally { strip.recycle() }
                if (gen != generation) break
                if (text.isBlank()) {
                    emptyStreak++
                    if (probes.size > 1 && emptyStreak >= 4) {
                        // Nothing read in this script; try the next one.
                        probeIndex = (probeIndex + 1) % probes.size
                        recognizer.close(); recognizer = recognizerFor(probes[probeIndex])
                        emptyStreak = 0
                    }
                    // Subtitles may sit higher (letterbox / two-line): periodically probe a
                    // taller strip, then fall back to the fast bottom strip.
                    wideProbe = emptyStreak % 6 == 5
                    if (System.currentTimeMillis() - lastOriginalAt > 2_800 && original.isNotEmpty()) {
                        original = ""; translated = ""
                    }
                } else {
                    emptyStreak = 0; wideProbe = false
                    if (status?.startsWith("屏幕字幕识别") == true || status?.startsWith("无法截取") == true) status = null
                    present(text, gen)
                }
                // Period-based pacing: capture+OCR time counts toward the interval, so a
                // new subtitle is picked up within ~220 ms instead of interval+work.
                val spent = System.currentTimeMillis() - loopStart
                delay(((if (text.isBlank()) 380L else 220L) - spent).coerceAtLeast(40L))
            }
        } finally {
            runCatching { recognizer.close() }
        }
    }

    // ── 原声识别 (sherpa-onnx) ─────────────────────────────────────────────────────────────────────────

    /** 16 kHz mono mic capture feeding the same queue as system audio. Null on failure. */
    private fun startMicCapture(queue: ArrayBlockingQueue<ByteArray>): android.media.AudioRecord? {
        return runCatching {
            val minBuffer = android.media.AudioRecord.getMinBufferSize(
                16_000, android.media.AudioFormat.CHANNEL_IN_MONO,
                android.media.AudioFormat.ENCODING_PCM_16BIT)
            @Suppress("MissingPermission")
            val rec = android.media.AudioRecord(
                android.media.MediaRecorder.AudioSource.VOICE_RECOGNITION, 16_000,
                android.media.AudioFormat.CHANNEL_IN_MONO,
                android.media.AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuffer, 3_200 * 4))
            check(rec.state == android.media.AudioRecord.STATE_INITIALIZED)
            rec.startRecording()
            Thread {
                val buffer = ByteArray(3_200) // 100 ms
                while (rec.recordingState == android.media.AudioRecord.RECORDSTATE_RECORDING) {
                    val n = rec.read(buffer, 0, buffer.size)
                    if (n <= 0) break
                    if (playing()) queue.offer(buffer.copyOf(n))
                }
            }.apply { isDaemon = true; name = "translate-mic"; start() }
            rec
        }.getOrNull()
    }

    private suspend fun voiceLoop(gen: Int, mic: Boolean) {
        if (mic) {
            // 麦克风声源 (like Xiaomi's microphone option): only RECORD_AUDIO, no projection
            // prompt at all. Picks up speaker output / people in the room.
            val granted = androidx.core.content.ContextCompat.checkSelfPermission(
                ctx, android.Manifest.permission.RECORD_AUDIO) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
            if (!granted) {
                status = "麦克风识别需录音权限（只用于实时识别，不保存）"
                val waiter = kotlinx.coroutines.CompletableDeferred<Boolean>()
                authWaiter = waiter
                val request = requestMicAuth
                if (request == null) { status = "无法发起录音授权，请重新打开播放界面再试"; return }
                request.invoke()
                if (!waiter.await() || gen != generation) return
            }
        } else if (!SystemAudioCapture.supported()) {
            status = "原声识别需要 Android 10 以上系统声音捕获，当前系统不支持，可改用屏幕字幕"
            return
        }
        if (!mic && !SystemAudioCapture.granted) {
            // First enable this session: Android requires the RECORD_AUDIO permission and the
            // MediaProjection prompt before system audio can be captured. Playback is untouched
            // either way; denying only leaves recognition off.
            status = "开启原声识别需系统授权：录音权限 + 录屏/投射确认"
            val waiter = kotlinx.coroutines.CompletableDeferred<Boolean>()
            authWaiter = waiter
            val request = requestCaptureAuth
            if (request == null) {
                status = "无法发起系统授权，请重新打开播放界面再试"
                return
            }
            request.invoke()
            val granted = waiter.await()
            if (gen != generation) return
            if (!granted) return // status already explains; playback unaffected
        } else if (!mic) {
            // Token still live (same manual enable): resume instantly, no prompt.
            // If resuming fails the token is stale: drop it and re-request below
            // instead of leaving recognition silently dead.
            val resumed = runCatching { SystemAudioCapture.resume(ctx) }.isSuccess
            if (!resumed) {
                SystemAudioCapture.release(ctx)
                status = "开启原声识别需系统授权：录音权限 + 录屏/投射确认"
                val waiter = kotlinx.coroutines.CompletableDeferred<Boolean>()
                authWaiter = waiter
                val request = requestCaptureAuth
                if (request == null) { status = "无法发起系统授权，请重新打开播放界面再试"; return }
                request.invoke()
                if (!waiter.await() || gen != generation) return
            }
        }
        val model = AsrModels.of(lang)
        val langLabel = when (lang) {
            TranslateLang.Auto -> "自动（中/英/日/韩）"
            else -> lang.label
        }
        val dir = try {
            if (!AsrRuntime.ready(ctx)) {
                status = "首次使用需下载识别运行时（约 8MB，下载后离线识别）…"
                downloadProgress = 0f
                AsrRuntime.ensure(ctx) { p ->
                    downloadProgress = p
                    status = "下载识别运行时 ${(p * 100).roundToInt()}%（约 8MB，可断点续传）"
                }
            } else {
                AsrRuntime.ensure(ctx) { }
            }
            if (!AsrModels.ready(ctx, model)) {
                status = "首次使用需下载${model.label}识别模型（约 ${model.sizeMb}MB，下载后离线识别，占存储约 ${model.sizeMb}MB）…"
                downloadProgress = 0f
            }
            AsrModels.ensure(ctx, model) { p ->
                downloadProgress = p
                status = "下载${model.label}识别模型 ${(p * 100).roundToInt()}%（约 ${model.sizeMb}MB，可断点续传）"
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            if (gen == generation) { status = e.message ?: "识别模型下载失败，请检查网络后重试"; downloadProgress = -1f }
            return
        }
        if (gen != generation) return
        downloadProgress = -1f
        status = "加载识别模型…"
        val queue = ArrayBlockingQueue<ByteArray>(600)
        var recognizer: OfflineRecognizer? = null
        var micRecordRef: android.media.AudioRecord? = null
        try {
            withContext(Dispatchers.IO) {
                val config = OfflineRecognizerConfig(
                    modelConfig = OfflineModelConfig(
                        senseVoice = if (model == AsrModels.senseVoice) OfflineSenseVoiceModelConfig(
                            model = File(dir, "model.int8.onnx").absolutePath,
                            language = when (lang) {
                                TranslateLang.En -> "en"; TranslateLang.Ja -> "ja"
                                TranslateLang.Ko -> "ko"; else -> ""
                            },
                            useInverseTextNormalization = true,
                        ) else OfflineSenseVoiceModelConfig(),
                        whisper = if (model == AsrModels.whisperBase) OfflineWhisperModelConfig(
                            encoder = File(dir, "base-encoder.int8.onnx").absolutePath,
                            decoder = File(dir, "base-decoder.int8.onnx").absolutePath,
                            language = lang.id,
                            task = "transcribe",
                        ) else OfflineWhisperModelConfig(),
                        tokens = File(dir, if (model == AsrModels.senseVoice) "tokens.txt" else "base-tokens.txt").absolutePath,
                        numThreads = 4,
                    ),
                )
                recognizer = OfflineRecognizer(null, config)
            }
            if (gen != generation) return
            status = if (mic) "麦克风识别中（${langLabel}）…" else "原声识别中（${langLabel}）…"
            if (mic) {
                micRecordRef = startMicCapture(queue)
                if (micRecordRef == null) { status = "麦克风启动失败，播放不受影响，可改用原声识别/屏幕字幕"; return }
            } else {
                SystemAudioCapture.listener = { chunk -> if (playing()) queue.offer(chunk) }
            }
            withContext(Dispatchers.IO) {
                val rec = recognizer ?: return@withContext
                // VAD segmentation + rolling decode: SenseVoice/Whisper are offline models,
                // so speech is cut into sentence-sized segments by energy VAD (500 ms of
                // trailing silence ends a segment, 8 s hard cap), each segment is decoded
                // once for the final line, and a rolling decode of the growing segment
                // every ~900 ms feeds the early partial translation. Decoding runs on this
                // thread while capture keeps queueing (60 s of buffer), so a slow decode
                // never loses audio and never touches playback.
                fun decode(samples: FloatArray): String {
                    if (samples.size < 4_800) return "" // <0.3 s: not speech
                    val stream = rec.createStream()
                    try {
                        stream.acceptWaveform(samples, 16_000)
                        rec.decode(stream)
                        return cleanAsrText(rec.getResult(stream).text)
                    } finally {
                        runCatching { stream.release() }
                    }
                }

                val segment = java.io.ByteArrayOutputStream()
                val preRoll = ArrayDeque<ByteArray>()
                var inSpeech = false
                var silenceMs = 0
                var noiseFloor = 0.004
                var lastRollingAt = 0L
                var lastRollingText = ""
                var silenceNoted = false

                suspend fun finishSegment() {
                    val bytes = segment.toByteArray()
                    segment.reset(); inSpeech = false; silenceMs = 0
                    lastRollingText = ""
                    if (bytes.size < 9_600) return // <0.3 s of audio
                    val text = runCatching { decode(pcm16ToFloat(normalizePcm16(bytes))) }
                        .getOrDefault("")
                    if (text.length >= 2) {
                        withContext(Dispatchers.Main) {
                            clearIfEpisodeChanged()
                            if (status?.contains("识别中") == true) status = null
                            present(text, gen, force = true)
                        }
                    }
                }

                while (gen == generation && isActive) {
                    val raw = queue.poll(120, java.util.concurrent.TimeUnit.MILLISECONDS)
                    if (raw == null) {
                        if (inSpeech) {
                            silenceMs += 120
                            if (silenceMs >= 500) finishSegment()
                        }
                        val silentFor = System.currentTimeMillis() - SystemAudioCapture.lastSignalAt
                        if (!mic && playing() && SystemAudioCapture.capturing && silentFor > 7_000 && !silenceNoted) {
                            silenceNoted = true
                            withContext(Dispatchers.Main) {
                                if (gen == generation) status = "未捕获到播放声音：检查是否静音/音量为零，或该线路声音受保护无法捕获"
                            }
                        }
                        continue
                    }
                    if (silenceNoted && System.currentTimeMillis() - SystemAudioCapture.lastSignalAt < 1_000) {
                        silenceNoted = false
                        withContext(Dispatchers.Main) {
                            if (gen == generation && status?.startsWith("未捕获到播放声音") == true) status = null
                        }
                    }
                    val chunkMs = raw.size / 32 // 16 kHz mono PCM16: 32 bytes per ms
                    val rms = pcm16Rms(raw)
                    val speech = rms > maxOf(noiseFloor * 3.0, 0.012)
                    if (!speech && !inSpeech) {
                        // Track the background level so music/room noise does not open segments.
                        noiseFloor = (noiseFloor * 0.95 + rms * 0.05).coerceIn(0.001, 0.05)
                        preRoll.addLast(raw)
                        while (preRoll.sumOf { it.size } > 9_600) preRoll.removeFirst() // 300 ms
                        continue
                    }
                    if (!inSpeech) {
                        inSpeech = true; silenceMs = 0
                        preRoll.forEach { segment.write(it) }
                        preRoll.clear()
                        lastRollingAt = System.currentTimeMillis()
                    }
                    segment.write(raw)
                    if (speech) silenceMs = 0 else silenceMs += chunkMs
                    val segmentMs = segment.size() / 32
                    if (silenceMs >= 500 || segmentMs >= 8_000) {
                        finishSegment()
                        continue
                    }
                    // Rolling partial: decode what we have so far for early translation.
                    val now = System.currentTimeMillis()
                    if (segmentMs >= 1_200 && now - lastRollingAt >= 900) {
                        lastRollingAt = now
                        val snapshot = segment.toByteArray()
                        val partial = runCatching { decode(pcm16ToFloat(normalizePcm16(snapshot))) }
                            .getOrDefault("")
                        if (partial.length >= 4 && textSimilarity(partial, lastRollingText) <= 0.92f) {
                            lastRollingText = partial
                            withContext(Dispatchers.Main) {
                                if (gen == generation) {
                                    if (textSimilarity(partial, original) <= 0.85f) {
                                        original = partial
                                        lastOriginalAt = System.currentTimeMillis()
                                    }
                                    presentPartial(partial, gen)
                                }
                            }
                        }
                    }
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            if (gen == generation) status = "原声识别失败：${e.message ?: "模型加载错误"}"
        } finally {
            SystemAudioCapture.listener = null
            runCatching { micRecordRef?.stop() }; runCatching { micRecordRef?.release() }
            runCatching { recognizer?.release() }
        }
    }
}
