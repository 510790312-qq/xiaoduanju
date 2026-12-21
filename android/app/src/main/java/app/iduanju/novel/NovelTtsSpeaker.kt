package app.iduanju.novel

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import androidx.annotation.RequiresApi
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import app.iduanju.music.AppAudioArbiter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import java.util.Locale

/**
 * U9 TTS 朗读深度能力。iOS 对照 `STV/Novel/NovelSpeech.swift`（`NovelSpeaker`）：
 * 逐句切分 + 当前句高亮 + 声音选择 + 睡眠定时 + 章末续读 + 锁屏 `MPNowPlayingInfoCenter`。
 *
 * 切分是纯函数（[NovelSentenceSplitter]），可 JVM 单测；其余部分依赖 Android 框架
 *（`TextToSpeech`、`MediaSession`、通知），只写设计、不硬编造可跑的测试，需真机验证。
 */

/** 逐句切分：与 iOS `NovelSpeaker.sentences(_:from:)` 同规则。返回闭区间（首尾下标均含在句内）。 */
object NovelSentenceSplitter {
    private val enders = setOf('。', '！', '？', '!', '?', '…', '；', ';', '\n')
    private val closers = setOf('”', '’', '」', '』', '）', ')', '"')

    fun sentences(text: String, fromOffset: Int = 0): List<IntRange> {
        val out = ArrayList<IntRange>()
        var start = fromOffset.coerceIn(0, text.length)
        var i = start
        while (i < text.length) {
            val c = text[i]
            i++
            if (c in enders) {
                // 句末标点后的连续句末标点（如省略号 "……"）与闭合引号都归属本句。
                while (i < text.length && (text[i] in enders || text[i] in closers)) i++
                if (text.substring(start, i).any { !it.isWhitespace() }) out += start..i - 1
                start = i
            }
        }
        if (start < text.length && text.substring(start).any { !it.isWhitespace() }) out += start..text.length - 1
        return out
    }

    /** 超长句（无标点的大段）按 TTS 单次输入上限切块，纯函数。 */
    fun chunk(text: String, maxLength: Int): List<String> {
        if (maxLength <= 0) return listOf(text)
        return text.chunked(maxLength)
    }
}

/** 睡眠定时：与 iOS `NovelSpeaker.Sleep` 同款（关闭 / N 分钟 / 本章结束）。 */
enum class NovelTtsSleep(val minutes: Int?, val label: String) {
    OFF(null, "关闭"),
    MIN_15(15, "15分钟"),
    MIN_30(30, "30分钟"),
    MIN_60(60, "60分钟"),
    CHAPTER_END(null, "本章结束");

    companion object {
        fun fromKey(key: String?): NovelTtsSleep = entries.firstOrNull { it.name == key } ?: OFF
    }
}

/**
 * 朗读引擎：`TextToSpeech` + `UtteranceProgressListener`，逐句入队。
 *
 * Android `TextToSpeech` 没有 iOS `pauseSpeaking` 的等价物：暂停 = `stop()` 后记住当前句，
 * 继续 = 从当前句重新入队（与 iOS `restartAtSentence` 同思路）。`generation` 计数用于丢弃
 * `stop()` 后仍可能到达的旧回调（与 iOS `NovelSpeaker.generation` 同款）。
 *
 * 音频仲裁沿用现有 [AppAudioArbiter]（`NOVEL_TTS`）：`start` 时 claim，`stop` 时 release，
 * 与旧版整章朗读的行为一致。
 */
class NovelTtsSpeaker(
    context: Context,
    private val onSentence: (chapter: Int, sentence: IntRange?) -> Unit,
    private val onChapterEnd: (chapter: Int) -> Unit,
    private val onStateChanged: (active: Boolean, paused: Boolean) -> Unit,
    private val onError: (message: String) -> Unit,
) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("novel", Context.MODE_PRIVATE)
    private val mainHandler = Handler(Looper.getMainLooper())

    /** 语速 0.5–2.0，持久化 `novel.tts.rate`；旧版只放内存，U9 起随设置保存。 */
    private var _rate by mutableStateOf(prefs.getFloat(KEY_RATE, 1f).coerceIn(0.5f, 2f))
    val rate: Float get() = _rate

    private var _sleep by mutableStateOf(NovelTtsSleep.fromKey(prefs.getString(KEY_SLEEP, null)))
    val sleep: NovelTtsSleep get() = _sleep

    /** 定时停止的绝对时间（毫秒），仅 [NovelTtsSleep.MIN_15]/30/60 时有值；UI 显示“将于 HH:mm 停止”。 */
    var sleepUntilMs by mutableStateOf<Long?>(null)
        private set

    /** 章末自动续读，默认开（与 iOS `startListening` 无条件续读一致），持久化 `novel.tts.autoContinue`。 */
    private var _autoContinue by mutableStateOf(prefs.getBoolean(KEY_AUTO_CONTINUE, true))
    val autoContinue: Boolean get() = _autoContinue

    /** 选中的中文语音名（[Voice.name]），空 = 系统默认；持久化 `novel.tts.voice`。 */
    var voiceName by mutableStateOf(prefs.getString(KEY_VOICE, null))
        private set

    var ready by mutableStateOf(false)
        private set

    /** 系统中文可用语音（`locale.language == "zh"`）。OEM 差异大：可能为空，见 [currentVoiceLabel]。 */
    var voices by mutableStateOf<List<Voice>>(emptyList())
        private set

    var active by mutableStateOf(false)
        private set
    var paused by mutableStateOf(false)
        private set

    /** 正在朗读的句子（在 [text] 内的闭区间），阅读器据此高亮 + 跟随。 */
    var sentence by mutableStateOf<IntRange?>(null)
        private set
    var chapter by mutableStateOf(-1)
        private set

    private var tts: TextToSpeech? = null
    private var text = ""
    private var ranges: List<IntRange> = emptyList()
    private var sentenceIndex = -1
    private var bookTitle = ""
    private var chapterTitle = ""
    private var generation = 0
    private var session: NovelTtsMediaSession? = null
    private var claimed = false

    init {
        tts = TextToSpeech(appContext) { status ->
            mainHandler.post {
                if (status != TextToSpeech.SUCCESS) {
                    onError("朗读引擎不可用")
                    return@post
                }
                refreshVoices()
                ready = true
            }
        }.apply {
            setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String) {
                    mainHandler.post { handleStart(utteranceId) }
                }

                override fun onDone(utteranceId: String) {
                    mainHandler.post { handleDone(utteranceId) }
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String) {
                    mainHandler.post { handleDone(utteranceId) }
                }

                override fun onError(utteranceId: String, errorCode: Int) {
                    mainHandler.post { handleDone(utteranceId) }
                }
            })
        }
    }

    // ── 声音选择 ──────────────────────────────────────────────────────────────

    private fun refreshVoices() {
        // `TextToSpeech.voices` 在部分 OEM 上可能返回 null 或空集（无中文语音包），调用方必须容错。
        voices = runCatching { tts?.voices }.getOrNull()
            ?.filter { it.locale?.language == "zh" }
            ?.sortedBy { it.name }
            .orEmpty()
        // 之前选中的语音若已不在系统列表里（如 OEM 卸载语音包），回落系统默认，不卡死。
        if (voiceName != null && voices.none { it.name == voiceName }) voiceName = null
    }

    fun currentVoice(): Voice? = voices.firstOrNull { it.name == voiceName }

    /** 与 iOS `NovelSpeaker.label` 同款：普通话 / 台湾 / 粤语 + 语音名；无中文语音时返回 null。 */
    fun currentVoiceLabel(): String? = currentVoice()?.let { voiceLabel(it) }

    fun selectVoice(name: String?) {
        voiceName = name
        prefs.edit().putString(KEY_VOICE, name).apply()
        restartAtSentence()
    }

    // ── 设置 ──────────────────────────────────────────────────────────────────

    fun setRate(value: Float) {
        _rate = value.coerceIn(0.5f, 2f)
        prefs.edit().putFloat(KEY_RATE, _rate).apply()
        tts?.setSpeechRate(_rate)
        restartAtSentence()
    }

    fun setSleep(value: NovelTtsSleep) {
        _sleep = value
        prefs.edit().putString(KEY_SLEEP, value.name).apply()
        sleepUntilMs = value.minutes?.let { System.currentTimeMillis() + it * 60_000L }
    }

    fun setAutoContinue(value: Boolean) {
        _autoContinue = value
        prefs.edit().putBoolean(KEY_AUTO_CONTINUE, value).apply()
    }

    // ── 播放控制 ──────────────────────────────────────────────────────────────

    /**
     * 从 [fromOffset] 起朗读 [rawText]（调用方传入已清理的正文，即 `ReaderText.cleanBody` 的结果，
     * 这样 [sentence] 的区间与屏幕显示的文本一致，高亮才能对上）。
     */
    fun start(chapterIndex: Int, rawText: String, book: String, chapterName: String, fromOffset: Int = 0) {
        val engine = tts ?: run { onError("朗读引擎不可用"); return }
        generation++
        engine.stop()
        chapter = chapterIndex
        text = rawText
        bookTitle = book
        chapterTitle = chapterName
        ranges = NovelSentenceSplitter.sentences(rawText, fromOffset)
        sentenceIndex = -1
        // 先定语音：选中语音优先；否则用系统中文，失败则报错（沿用旧版“未安装中文语音”提示）。
        val voice = currentVoice()
        val applied = if (voice != null) {
            engine.voice = voice
            true
        } else {
            engine.setLanguage(Locale.SIMPLIFIED_CHINESE) >= 0
        }
        if (!applied) {
            // 中文语音中途被卸载又触发重起（如改语速）：不要卡在“正在朗读”却无声的状态。
            active = false
            paused = false
            sentence = null
            onSentence(chapter, null)
            onStateChanged(active, paused)
            onError("当前设备未安装中文语音，可在系统文字转语音设置中安装")
            return
        }
        engine.setSpeechRate(rate)
        if (!claimed) {
            AppAudioArbiter.claim(AppAudioArbiter.Owner.NOVEL_TTS)
            claimed = true
        }
        active = true
        paused = false
        sentence = ranges.firstOrNull()
        sentenceIndex = if (ranges.isEmpty()) -1 else 0
        onSentence(chapter, sentence)
        onStateChanged(active, paused)
        ensureSession()
        publishSession()
        if (ranges.isEmpty()) {
            finishChapter()
            return
        }
        enqueueFrom(0, flush = true)
    }

    fun pause() {
        if (!active || paused) return
        generation++
        tts?.stop()
        paused = true
        onStateChanged(active, paused)
        publishSession()
    }

    fun resume() {
        if (!active || !paused) return
        paused = false
        onStateChanged(active, paused)
        enqueueFrom(sentenceIndex.coerceAtLeast(0), flush = true)
        publishSession()
    }

    fun toggle() {
        if (paused) resume() else pause()
    }

    /** ±1 句（iOS `skip(_:)`）；超出范围时不动。 */
    fun skip(delta: Int) {
        if (!active || ranges.isEmpty()) return
        val target = (sentenceIndex + delta).coerceIn(0, ranges.lastIndex)
        if (target == sentenceIndex) return
        val wasPaused = paused
        generation++
        tts?.stop()
        paused = false
        enqueueFrom(target, flush = true)
        if (wasPaused) pause()
        publishSession()
    }

    /**
     * 停止朗读并清掉睡眠定时（与 iOS `stop()` 把 `sleep` 置 `.off` 一致）。
     * 章末自动续读走 [onChapterEnd] 而不是这里，所以手动停读 / 跳章停读都会清定时。
     */
    fun stop() {
        val wasActive = active
        generation++
        active = false
        paused = false
        sentence = null
        sentenceIndex = -1
        ranges = emptyList()
        tts?.stop()
        _sleep = NovelTtsSleep.OFF
        sleepUntilMs = null
        prefs.edit().putString(KEY_SLEEP, NovelTtsSleep.OFF.name).apply()
        onSentence(chapter, null)
        onStateChanged(active, paused)
        session?.release()
        session = null
        if (wasActive && claimed) {
            claimed = false
            AppAudioArbiter.release(AppAudioArbiter.Owner.NOVEL_TTS)
        }
    }

    /** 退出阅读器时调用：停读 + 释放引擎（旧版 `DisposableEffect` 的行为不变）。 */
    fun shutdown() {
        stop()
        tts?.shutdown()
        tts = null
    }

    // ── 内部 ──────────────────────────────────────────────────────────────────

    private fun restartAtSentence() {
        if (!active) return
        val wasPaused = paused
        val offset = sentence?.first ?: 0
        start(chapter, text, bookTitle, chapterTitle, fromOffset = offset)
        if (wasPaused) pause()
    }

    /** 从第 [fromSentence] 句起把剩余句子入队；超长句按单次输入上限切块（与旧版 `chunked` 同款）。 */
    private fun enqueueFrom(fromSentence: Int, flush: Boolean) {
        val engine = tts ?: return
        val maxLen = runCatching { TextToSpeech.getMaxSpeechInputLength() }.getOrDefault(4000).coerceAtLeast(1)
        val gen = generation
        var first = flush
        for (idx in fromSentence..ranges.lastIndex) {
            val range = ranges[idx]
            val chunks = NovelSentenceSplitter.chunk(text.substring(range.first, range.last + 1), maxLen)
            chunks.forEachIndexed { chunkIdx, part ->
                if (gen != generation) return
                val id = utteranceId(chapter, idx, chunkIdx)
                engine.speak(
                    part,
                    if (first) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD,
                    null,
                    id,
                )
                first = false
            }
        }
        sentenceIndex = fromSentence
        sentence = ranges.getOrNull(fromSentence)
        onSentence(chapter, sentence)
    }

    private fun utteranceId(chapterIndex: Int, sentenceIdx: Int, chunkIdx: Int) =
        "novel-tts:$generation:$chapterIndex:$sentenceIdx:$chunkIdx"

    /** utteranceId 里带 generation：`stop()`/`pause()` 后到达的旧回调直接丢弃（iOS `generation` 同款）。 */
    private fun parseUtteranceId(utteranceId: String): Pair<Int, Int>? {
        val parts = utteranceId.split(":")
        if (parts.size != 5 || parts[0] != "novel-tts") return null
        val gen = parts[1].toIntOrNull() ?: return null
        val idx = parts[3].toIntOrNull() ?: return null
        if (gen != generation) return null
        return gen to idx
    }

    private fun parseSentenceIndex(utteranceId: String): Int? = parseUtteranceId(utteranceId)?.second

    private fun isLastUtterance(utteranceId: String): Boolean {
        val idx = parseSentenceIndex(utteranceId) ?: return false
        if (idx != ranges.lastIndex) return false
        val range = ranges.getOrNull(idx) ?: return false
        val maxLen = runCatching { TextToSpeech.getMaxSpeechInputLength() }.getOrDefault(4000).coerceAtLeast(1)
        val chunkIdx = utteranceId.split(":").getOrNull(4)?.toIntOrNull() ?: return false
        return chunkIdx == NovelSentenceSplitter.chunk(text.substring(range.first, range.last + 1), maxLen).lastIndex
    }

    private fun handleStart(utteranceId: String) {
        if (!active) return
        val idx = parseSentenceIndex(utteranceId) ?: return
        // 睡眠定时到点：在新句开口前停读（与 iOS `didStart` 里 `Date() >= until` 即停一致）。
        val until = sleepUntilMs
        if (until != null && System.currentTimeMillis() >= until) {
            stop()
            return
        }
        sentenceIndex = idx
        sentence = ranges.getOrNull(idx)
        onSentence(chapter, sentence)
        publishSession()
    }

    private fun handleDone(utteranceId: String) {
        if (!active) return
        if (isLastUtterance(utteranceId)) finishChapter()
    }

    private fun finishChapter() {
        // “本章结束”定时：读完本章即停，不续读（与 iOS `finishChapter` 一致）。
        if (sleep == NovelTtsSleep.CHAPTER_END) {
            stop()
            return
        }
        onChapterEnd(chapter)
    }

    // ── 锁屏 / 通知栏 ─────────────────────────────────────────────────────────

    private fun ensureSession() {
        if (session == null) {
            session = NovelTtsMediaSession(
                appContext,
                onPlay = { if (paused) resume() },
                onPause = { if (!paused) pause() },
                onPreviousSentence = { skip(-1) },
                onNextSentence = { skip(1) },
                onStop = { stop() },
            )
        }
    }

    private fun publishSession() {
        session?.update(
            bookTitle = bookTitle,
            chapterTitle = chapterTitle,
            isPlaying = active && !paused,
            hasPrevious = sentenceIndex > 0,
            hasNext = sentenceIndex in 0 until ranges.lastIndex,
        )
    }

    companion object {
        private const val KEY_RATE = "novel.tts.rate"
        private const val KEY_SLEEP = "novel.tts.sleep"
        private const val KEY_AUTO_CONTINUE = "novel.tts.autoContinue"
        private const val KEY_VOICE = "novel.tts.voice"

        /** 与 iOS `NovelSpeaker.label` 同款：`语音名（普通话/台湾/粤语）`。 */
        fun voiceLabel(v: Voice): String {
            val region = when (v.locale?.toString()) {
                "zh_CN", "zh_CN_#Hans" -> "普通话"
                "zh_TW", "zh_TW_#Hant" -> "台湾"
                "zh_HK", "zh_HK_#Hant" -> "粤语"
                else -> v.locale?.displayName ?: v.locale?.toString() ?: ""
            }
            return "${v.name}（$region）"
        }
    }
}

/**
 * TTS 的锁屏 / 通知栏控制：独立的框架 `android.media.session.MediaSession` + `MediaStyle` 通知。
 *
 * 为什么不复用插件有声书的 MediaSession：
 * - 有声书用的是 Media3 `MediaSession`（`NovelPlayback.kt:169`，id `"novel-media"`），它必须绑定一个
 *   `Player`（`ChapterPlayer(exo)`），且由 `NovelPlaybackService`（`MediaSessionService`）托管；
 *   TTS 没有 `Player`，接不上去；硬把 TTS 塞进 `NovelPlayback.session` 会让停读时释放掉有声书的
 *   会话、或让有声书的章节切换逻辑误触 TTS。
 * - 模式复用的是视频播放器的 `PlayerMediaSession.kt`：框架 `MediaSession` + 通知渠道
 *   `"iduanju_playback"` + `MediaStyle`，会话名与通知 id 与之区分开（`"iDuanJuNovelTTS"` /
 *   `0x1D0B`），互不抢通知。
 *
 * 锁屏上一曲 / 下一曲 = 上一句 / 下一句（iOS 只注册播放/暂停/切换，这里多给跳句更实用）。
 * 注意：这只是会话 + 通知接线，没有新增前台 Service——退出阅读器即停读（旧行为不变），
 * 熄屏续读依赖进程存活；Android 13+ 上通知还需用户已授予通知权限，否则锁屏控制不出现。
 */
class NovelTtsMediaSession(
    context: Context,
    private val onPlay: () -> Unit,
    private val onPause: () -> Unit,
    private val onPreviousSentence: () -> Unit,
    private val onNextSentence: () -> Unit,
    private val onStop: () -> Unit,
) {
    private val appContext = context.applicationContext
    private val notifications = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val session = MediaSession(appContext, "iDuanJuNovelTTS")
    private val scope = CoroutineScope(Dispatchers.Main.immediate)
    private val toggleAction = "${appContext.packageName}.tts.TOGGLE"
    private val prevAction = "${appContext.packageName}.tts.PREV"
    private val nextAction = "${appContext.packageName}.tts.NEXT"
    private var released = false
    private var isPlaying = false
    private var actions = 0L
    private var metadata = MediaMetadata.Builder().build()
    private var bookTitle = ""
    private var chapterTitle = ""
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (released) return
            when (intent.action) {
                toggleAction -> if (isPlaying) onPause() else onPlay()
                prevAction -> if (actions and PlaybackState.ACTION_SKIP_TO_PREVIOUS != 0L) onPreviousSentence()
                nextAction -> if (actions and PlaybackState.ACTION_SKIP_TO_NEXT != 0L) onNextSentence()
            }
        }
    }

    init {
        session.setCallback(object : MediaSession.Callback() {
            override fun onPlay() {
                if (!released) onPlay()
            }

            override fun onPause() {
                if (!released) onPause()
            }

            override fun onSkipToNext() {
                if (!released) onNextSentence()
            }

            override fun onSkipToPrevious() {
                if (!released) onPreviousSentence()
            }

            override fun onStop() {
                if (!released) onStop()
            }
        }, Handler(Looper.getMainLooper()))
        session.isActive = true
        val filter = IntentFilter(toggleAction).apply { addAction(prevAction); addAction(nextAction) }
        ContextCompat.registerReceiver(appContext, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) runCatching { createNotificationChannel() }
    }

    /** API 26 起通知必须绑定渠道；与 `PlayerMediaSession` 共用 `"iduanju_playback"` 渠道（重复创建是 no-op）。 */
    @RequiresApi(Build.VERSION_CODES.O)
    private fun createNotificationChannel() {
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL, CHANNEL_NAME, NotificationManager.IMPORTANCE_LOW).apply {
                setSound(null, null)
                enableVibration(false)
            }
        )
    }

    fun update(bookTitle: String, chapterTitle: String, isPlaying: Boolean, hasPrevious: Boolean, hasNext: Boolean) {
        if (released) return
        this.bookTitle = bookTitle
        this.chapterTitle = chapterTitle
        this.isPlaying = isPlaying
        actions = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
            (if (hasPrevious) PlaybackState.ACTION_SKIP_TO_PREVIOUS else 0L) or
            (if (hasNext) PlaybackState.ACTION_SKIP_TO_NEXT else 0L)
        metadata = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, chapterTitle)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, bookTitle)
            .build()
        session.setMetadata(metadata)
        session.setPlaybackState(
            PlaybackState.Builder().setActions(actions)
                .setState(
                    if (isPlaying) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
                    0L,
                    if (isPlaying) 1f else 0f,
                ).build()
        )
        updateNotification()
    }

    private fun updateNotification() = runCatching {
        val builder = newNotificationBuilder().setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(chapterTitle)
            .setContentText(bookTitle)
            .setCategory(Notification.CATEGORY_TRANSPORT).setOngoing(isPlaying).setOnlyAlertOnce(true).setShowWhen(false)
        var count = 0
        fun add(icon: Int, label: String, action: String) {
            val intent = Intent(action).setPackage(appContext.packageName)
            val pending = PendingIntent.getBroadcast(appContext, 0, intent, PendingIntent.FLAG_IMMUTABLE)
            builder.addAction(buildAction(icon, label, pending))
            count++
        }
        if (actions and PlaybackState.ACTION_SKIP_TO_PREVIOUS != 0L) add(android.R.drawable.ic_media_previous, "上一句", prevAction)
        add(
            if (isPlaying) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
            if (isPlaying) "暂停" else "播放",
            toggleAction,
        )
        if (actions and PlaybackState.ACTION_SKIP_TO_NEXT != 0L) add(android.R.drawable.ic_media_next, "下一句", nextAction)
        builder.setStyle(Notification.MediaStyle().setMediaSession(session.sessionToken).setShowActionsInCompactView(*IntArray(count) { it }))
        notifications.notify(NOTIFICATION_ID, builder.build())
    }

    /** API 26 起通知必须绑定渠道 id，更低版本没有渠道，用无参构造（API 26 起废弃，但在 21–25 上是唯一可用的重载）。 */
    @Suppress("DEPRECATION")
    private fun newNotificationBuilder(): Notification.Builder =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Notification.Builder(appContext, CHANNEL)
        else Notification.Builder(appContext)

    /** `Notification.Action.Builder(Icon, …)` 是 API 23 才有的，更低版本用 int 图标的旧构造（API 23 起废弃，但在 21–22 上是唯一可用的重载）。 */
    @Suppress("DEPRECATION")
    private fun buildAction(iconRes: Int, label: String, pending: PendingIntent): Notification.Action {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return Notification.Action.Builder(iconRes, label, pending).build()
        return Notification.Action.Builder(
            android.graphics.drawable.Icon.createWithResource("android", iconRes),
            label,
            pending,
        ).build()
    }

    fun release() {
        if (released) return
        released = true
        scope.cancel()
        runCatching { notifications.cancel(NOTIFICATION_ID) }
        runCatching { appContext.unregisterReceiver(receiver) }
        session.isActive = false
        session.release()
    }

    companion object {
        private const val CHANNEL = "iduanju_playback"
        private const val CHANNEL_NAME = "Playback"
        private const val NOTIFICATION_ID = 0x1D0B
    }
}
