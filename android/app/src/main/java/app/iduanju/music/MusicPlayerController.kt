package app.iduanju.music

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import androidx.annotation.OptIn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaSession
import app.iduanju.MainActivity
import app.iduanju.ui.player.DecoderCaps
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

enum class MusicPlayMode(val label: String) {
    LOOP_ALL("列表循环"),
    LOOP_ONE("单曲循环"),
    SHUFFLE("随机播放");

    val next: MusicPlayMode
        get() = when (this) {
            LOOP_ALL -> LOOP_ONE
            LOOP_ONE -> SHUFFLE
            SHUFFLE -> LOOP_ALL
        }
}

/**
 * Real background-capable Android music engine powered by Media3 ExoPlayer + MediaSessionService.
 * - Direct CDN / NAS / LRU offline cache playback (zero relay server).
 * - Remaining-20s next-track pre-resolve for gapless screen-off transitions.
 * - Smooth 180ms fade-out pause & 500ms fade-in smart resume coordinated by [AppAudioArbiter].
 * - `ACTION_AUDIO_BECOMING_NOISY` listener enforces anti-speaker-blast guard on headphone unplug.
 * - Sleep timer with 30s smooth fade-out.
 */
@OptIn(UnstableApi::class)
class MusicPlayerController(
    private val ctx: Context,
    private val store: MusicStore,
) {
    private val appCtx = ctx.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val okHttp = OkHttpClient.Builder()
        .proxy(java.net.Proxy.NO_PROXY)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    var currentTrack by mutableStateOf<MusicTrack?>(null)
        private set
    var queue by mutableStateOf<List<MusicTrack>>(emptyList())
        private set
    var currentIndex by mutableIntStateOf(0)
        private set
    var isPlaying by mutableStateOf(false)
        private set
    var isLoading by mutableStateOf(false)
        private set
    var activeQualityLabel by mutableStateOf("")
        private set
    var activeEntitlement by mutableStateOf(MusicEntitlement.FULL)
        private set
    var currentTime by mutableDoubleStateOf(0.0)
        private set
    var duration by mutableDoubleStateOf(0.0)
        private set
    var lyrics by mutableStateOf<List<MusicLyricLine>>(emptyList())
        private set
    var activeLyricIndex by mutableIntStateOf(0)
        private set
    var signalPath by mutableStateOf<MusicSignalPath?>(null)
        private set
    var statusMessage by mutableStateOf<String?>(null)
        private set
    var playMode by mutableStateOf(MusicPlayMode.LOOP_ALL)
    var playbackRate by mutableFloatStateOf(1.0f)
        private set
    var showFullPlayer by mutableStateOf(false)
    var miniBarDismissed by mutableStateOf(false)
    var sleepRemainingSec by mutableStateOf<Int?>(null)
        private set
    var immersiveHolders by mutableStateOf<Set<String>>(emptySet())
        private set

    val fxStore: MusicFXStore = MusicFXStore(appCtx) { refreshSignalPathOutput() }
    val audioRoute: MusicAudioRouteMonitor = MusicAudioRouteMonitor(appCtx) { refreshSignalPathOutput() }

    val hasActiveSession: Boolean get() = currentTrack != null && !miniBarDismissed
    val shouldShowGlobalMiniBar: Boolean get() = hasActiveSession && !showFullPlayer && immersiveHolders.isEmpty()
    val changing: Boolean get() = isLoading || activeLoadJob?.isActive == true

    fun enterImmersive(holderId: String) { immersiveHolders = immersiveHolders + holderId }
    fun leaveImmersive(holderId: String) { immersiveHolders = immersiveHolders - holderId }

    var currentStreamUrl: String = ""
        private set
    /** 全部音源完整歌曲目录（当前曲）：放不了按目录顺序自动切下一条。 */
    var fullCatalog: List<MusicAlternative> = emptyList()
        private set
    private var catalogTrackId: String? = null

    fun setCatalog(track: MusicTrack, catalog: List<MusicAlternative>) {
        catalogTrackId = track.id
        fullCatalog = catalog
    }

    /** Next playable catalog entry after the failed one (wraps), skipping dead URLs. */
    private fun nextCatalogEntry(track: MusicTrack): MusicAlternative? {
        if (catalogTrackId != track.id || fullCatalog.isEmpty()) return null
        val curIdx = fullCatalog.indexOfFirst { it.streamURL == currentStreamUrl }
        val ordered = if (curIdx >= 0) fullCatalog.drop(curIdx + 1) + fullCatalog.take(curIdx) else fullCatalog
        return ordered.firstOrNull { it.streamURL.isNotBlank() && it.streamURL !in failedStreamUrls }
    }
    private var failureRetryCount = 0
    /** Stream URLs already proven dead for the current track; never retried. */
    private val failedStreamUrls = mutableSetOf<String>()
    private var previewUpgradedTrackId: String? = null

    private var exo: ExoPlayer? = null
    internal var mediaSession: MediaSession? = null
        private set

    private var activeLoadJob: Job? = null
    private var pollJob: Job? = null
    private var fadeJob: Job? = null
    private var sleepJob: Job? = null
    private var preResolvedNext: Pair<String, MusicProviderHub.ResolvedAudio>? = null
    private var preResolvingId: String? = null

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                AppAudioArbiter.handleHeadphoneUnplugged()
                pauseImmediate()
            }
        }
    }

    init {
        AppAudioArbiter.musicHooks = object : AppAudioArbiter.MusicHooks {
            override fun isPlaying(): Boolean = this@MusicPlayerController.isPlaying
            override fun fadeOutAndPause() = this@MusicPlayerController.fadeOutAndPause()
            override fun fadeInAndResume() = this@MusicPlayerController.fadeInAndResume()
        }
        runCatching {
            val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
            if (Build.VERSION.SDK_INT >= 33) {
                appCtx.registerReceiver(noisyReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                appCtx.registerReceiver(noisyReceiver, filter)
            }
        }
    }

    private fun ensurePlayer(): ExoPlayer {
        exo?.let { return it }
        val attrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()
        val eqProcessor = MusicFXAudioProcessor()
        val renderersFactory = object : androidx.media3.exoplayer.DefaultRenderersFactory(appCtx) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean,
            ): androidx.media3.exoplayer.audio.AudioSink {
                return androidx.media3.exoplayer.audio.DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .setAudioProcessors(arrayOf(eqProcessor))
                    .build()
            }
        }.setEnableDecoderFallback(true)
            .setExtensionRendererMode(androidx.media3.exoplayer.DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)

        val p = ExoPlayer.Builder(appCtx, renderersFactory)
            .setLoadControl(
                androidx.media3.exoplayer.DefaultLoadControl.Builder()
                    // Default bufferForPlayback is 2500ms of audio before
                    // first sound; 500ms is plenty for music streams.
                    .setBufferDurationsMs(15_000, 50_000, 500, 1_000)
                    .build(),
            )
            .setAudioAttributes(attrs, true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()

        p.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
                if (playing) {
                    runCatching { appCtx.startService(Intent(appCtx, MusicPlaybackService::class.java)) }
                    startPoller()
                } else {
                    stopPoller()
                    val posSec = (p.currentPosition.coerceAtLeast(0L)) / 1000.0
                    if (kotlin.math.abs(currentTime - posSec) >= 0.05) {
                        currentTime = posSec
                        if (showFullPlayer) updateActiveLyric(posSec)
                    }
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) {
                    isLoading = false
                    val durMs = p.duration
                    if (durMs > 1000L) {
                        val d = durMs / 1000.0
                        duration = d
                        val cur = currentTrack
                        // Trial detection: marked previews upgrade too (the
                        // old guard skipped them), and recommendation
                        // metadata with no duration / trial-length duration
                        // no longer disables the upgrade.
                        val looksTrial = cur != null && d in 10.0..65.0 && when {
                            cur.duration > 75.0 -> d < cur.duration * 0.55
                            cur.duration in 20.0..40.0 -> true
                            cur.duration <= 0.0 -> d in 15.0..45.0
                            else -> false
                        }
                        if (cur != null && looksTrial) {
                            activeEntitlement = MusicEntitlement.PREVIEW
                            val secInt = kotlin.math.round(d).toInt()
                            if (!activeQualityLabel.contains("试听")) {
                                activeQualityLabel = "$activeQualityLabel · ${secInt}s试听"
                            }
                            currentTrack = cur.copy(qualityLabel = activeQualityLabel, entitlementName = MusicEntitlement.PREVIEW.name)
                            if (previewUpgradedTrackId != cur.id && currentStreamUrl.isNotBlank()) {
                                previewUpgradedTrackId = cur.id
                                val failedUrl = currentStreamUrl
                                statusMessage = "检测到 ${secInt}s 试听片段，正在自动换源完整版…"
                                scope.launch {
                                    val fb = MusicProviderHub.resolveFallbackStream(cur, failedStreamUrls + failedUrl, store.cookieMap(), requireFull = true)
                                    if (fb != null && currentTrack?.id == cur.id) {
                                        loadResolved(fb, cur, isRetry = true, seekSec = currentTime)
                                        statusMessage = "已自动换源完整版（${fb.qualityLabel}）"
                                    } else if (currentTrack?.id == cur.id) {
                                        statusMessage = "当前音频仅返回 ${secInt} 秒试听片段，完整歌曲目录会自动逐条切换"
                                    }
                                }
                            } else {
                                statusMessage = "当前音频仅返回 ${secInt} 秒试听片段，完整歌曲目录会自动逐条切换"
                            }
                        }
                    }
                } else if (playbackState == Player.STATE_ENDED) {
                    handleTrackEnded()
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                val track = currentTrack ?: return
                if (currentStreamUrl.isNotBlank()) {
                    failedStreamUrls += currentStreamUrl
                    MusicProviderHub.invalidateResolved(currentStreamUrl)
                }
                // A dead cached file must not be reused on the next play.
                if (currentStreamUrl.startsWith("file://")) store.removeCachedFile(track)
                val stage = MusicProviderHub.lastProbeStage ?: error.errorCodeName
                if (failureRetryCount < 6) {
                    failureRetryCount++
                    statusMessage = "当前线路异常（$stage），正在自动切换目录下一条…"
                    val excluding = failedStreamUrls.toSet()
                    val catalogNext = nextCatalogEntry(track)
                    scope.launch {
                        // 目录里下一条优先；目录用尽再全音源重新解析。
                        val fb = catalogNext?.let {
                            MusicProviderHub.ResolvedAudio(it.streamURL, it.headers, it.source, it.qualityLabel, it.entitlement, false)
                        } ?: MusicProviderHub.resolveFallbackStream(track, excluding, store.cookieMap())
                        if (fb != null && currentTrack?.id == track.id) {
                            loadResolved(fb, track, isRetry = true)
                        } else if (currentTrack?.id == track.id) {
                            isLoading = false
                            isPlaying = false
                            statusMessage = "所有线路播放异常（$stage），请打开完整歌曲目录或登录音源后重试"
                        }
                    }
                } else {
                    isLoading = false
                    isPlaying = false
                    statusMessage = "所有线路播放异常（$stage），请打开完整歌曲目录或在「我的 → 音乐与音源设置」登录音源"
                }
            }
        })

        val openIntent = PendingIntent.getActivity(
            appCtx,
            1002,
            Intent(appCtx, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val wrapped = object : ForwardingPlayer(p) {
            override fun getAvailableCommands(): Player.Commands =
                super.getAvailableCommands().buildUpon()
                    .add(Player.COMMAND_SEEK_TO_NEXT)
                    .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                    .add(Player.COMMAND_SEEK_TO_PREVIOUS)
                    .add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                    .build()

            override fun hasNextMediaItem(): Boolean = queue.size > 1
            override fun hasPreviousMediaItem(): Boolean = queue.isNotEmpty()
            override fun seekToNext() = nextTrack(userInitiated = true)
            override fun seekToNextMediaItem() = nextTrack(userInitiated = true)
            override fun seekToPrevious() = previousTrack()
            override fun seekToPreviousMediaItem() = previousTrack()
        }

        mediaSession = MediaSession.Builder(appCtx, wrapped)
            .setId("idj-music")
            .setSessionActivity(openIntent)
            .build()

        exo = p
        return p
    }

    private fun stopPoller() {
        pollJob?.cancel()
        pollJob = null
    }

    private fun startPoller() {
        if (pollJob?.isActive == true) return
        pollJob = scope.launch {
            while (isActive) {
                val p = exo
                if (p == null || currentTrack == null || !p.isPlaying) break
                val posSec = (p.currentPosition.coerceAtLeast(0L)) / 1000.0
                if (kotlin.math.abs(currentTime - posSec) >= 0.05) {
                    currentTime = posSec
                }
                val durMs = p.duration
                if (durMs > 1000L) {
                    val durSec = durMs / 1000.0
                    if (kotlin.math.abs(duration - durSec) >= 0.25) {
                        duration = durSec
                    }
                }
                if (showFullPlayer) updateActiveLyric(posSec)
                maybePreResolveNext(posSec)
                delay(250)
            }
            pollJob = null
        }
    }

    fun play(track: MusicTrack, list: List<MusicTrack>? = null, openFull: Boolean = false) {
        if (!list.isNullOrEmpty()) {
            queue = list
            currentIndex = list.indexOfFirst { it.id == track.id }.coerceAtLeast(0)
        } else {
            val idx = queue.indexOfFirst { it.id == track.id }
            if (idx >= 0) {
                currentIndex = idx
            } else {
                queue = listOf(track) + queue
                currentIndex = 0
            }
        }
        miniBarDismissed = false
        if (openFull) showFullPlayer = true
        startTrack(track)
    }

    fun togglePlayPause() {
        val track = currentTrack ?: return
        // Resolve failed earlier (no stream loaded): tapping play must
        // retry resolution, not fake-play an empty player.
        if (currentStreamUrl.isBlank() || exo == null ||
            exo?.playbackState == Player.STATE_IDLE
        ) {
            startTrack(track)
            return
        }
        val p = exo ?: return
        if (p.isPlaying) {
            pauseImmediate()
            AppAudioArbiter.clearPendingResume()
        } else {
            AppAudioArbiter.claim(AppAudioArbiter.Owner.MUSIC)
            fadeJob?.cancel()
            p.volume = 1f
            p.playbackParameters = PlaybackParameters(playbackRate)
            p.play()
            // isPlaying follows onIsPlayingChanged; never fake it here.
        }
    }

    fun updatePlaybackRate(rate: Float) {
        playbackRate = rate.coerceIn(0.5f, 2.0f)
        exo?.playbackParameters = PlaybackParameters(playbackRate)
    }

    fun nextTrack(userInitiated: Boolean = true) {
        if (queue.isEmpty()) return
        val nextIdx = if (playMode == MusicPlayMode.SHUFFLE && queue.size > 1) {
            var pick = queue.indices.random()
            if (pick == currentIndex) pick = (currentIndex + 1) % queue.size
            pick
        } else {
            (currentIndex + 1) % queue.size
        }
        currentIndex = nextIdx
        startTrack(queue[nextIdx])
    }

    fun previousTrack() {
        if (queue.isEmpty()) return
        if (currentTime > 4.0) {
            seekTo(0.0)
            return
        }
        val prevIdx = (currentIndex - 1 + queue.size) % queue.size
        currentIndex = prevIdx
        startTrack(queue[prevIdx])
    }

    fun seekTo(seconds: Double) {
        val clamped = seconds.coerceIn(0.0, duration.coerceAtLeast(0.1))
        currentTime = clamped
        exo?.seekTo((clamped * 1000.0).toLong())
        updateActiveLyric(clamped)
    }

    fun switchToAlternative(alt: MusicAlternative) {
        val track = currentTrack ?: return
        val resumeSec = currentTime
        if (currentStreamUrl.isNotBlank() && currentStreamUrl != alt.streamURL) {
            failedStreamUrls += currentStreamUrl
        }
        failedStreamUrls.remove(alt.streamURL)
        failureRetryCount = 0
        store.removeCachedFile(track)
        preResolvedNext = null
        preResolvingId = null
        val resolved = MusicProviderHub.ResolvedAudio(
            url = alt.streamURL,
            headers = alt.headers,
            actualSource = alt.source,
            qualityLabel = alt.qualityLabel,
            entitlement = alt.entitlement,
            isCached = false,
        )
        loadResolved(resolved, track, seekSec = resumeSec)
        statusMessage = "目录播放：${alt.displaySourceName} · ${alt.qualityLabel}"
    }

    fun switchQuality(quality: MusicAudioQuality) {
        store.updateSettings { it.copy(preferredQualityId = quality.id) }
        preResolvedNext = null
        preResolvingId = null
        val track = currentTrack ?: return
        if (track.source.isNAS || track.source == MusicSourceKind.ITUNES) {
            statusMessage = "已将默认音质设为 ${quality.label}（当前音源为固定原流）"
            return
        }
        val resumeSec = currentTime
        val wasPlaying = isPlaying
        store.removeCachedFile(track)
        val enabled = store.enabledOnlineSources
        val nas = store.nasTracks
        val cookies = store.cookieMap()
        val autoFallback = store.settings.autoFallback
        activeLoadJob?.cancel()
        isLoading = true
        statusMessage = "正在切换至 ${quality.label}…"
        activeLoadJob = scope.launch {
            val resolved = MusicProviderHub.resolveStream(
                track = track,
                cachedFilePath = null,
                enabledSources = enabled,
                nasTracks = nas,
                cookies = cookies,
                autoFallback = autoFallback,
                preferredQuality = quality,
            )
            if (currentTrack?.id != track.id) return@launch
            if (resolved != null) {
                loadResolved(resolved, track, seekSec = resumeSec, autoPlay = wasPlaying)
                statusMessage = "已切换音质：${resolved.qualityLabel}"
                if (!resolved.isCached && !resolved.url.startsWith("file://") && resolved.entitlement == MusicEntitlement.FULL) {
                    backgroundCacheIfEligible(resolved.url, resolved.headers, track)
                }
            } else {
                isLoading = false
                statusMessage = "切换 ${quality.label} 失败，保持原音质"
            }
        }
    }


    fun removeFromQueue(index: Int) {
        if (index !in queue.indices) return
        val removingCurrent = (index == currentIndex)
        val wasPlaying = isPlaying
        val next = queue.toMutableList()
        next.removeAt(index)
        queue = next
        if (queue.isEmpty()) {
            pauseImmediate()
            currentTrack = null
            currentIndex = 0
            currentTime = 0.0
            duration = 0.0
            showFullPlayer = false
            miniBarDismissed = true
            AppAudioArbiter.clearPendingResume()
            runCatching { appCtx.stopService(Intent(appCtx, MusicPlaybackService::class.java)) }
            return
        }
        if (index < currentIndex) {
            currentIndex = (currentIndex - 1).coerceAtLeast(0)
            return
        }
        if (removingCurrent) {
            currentIndex = index % queue.size
            val nextTrack = queue[currentIndex]
            if (wasPlaying) {
                startTrack(nextTrack)
            } else {
                pauseImmediate()
                currentTrack = nextTrack
                currentTime = 0.0
                duration = nextTrack.duration.coerceAtLeast(1.0)
            }
        }
    }

    fun removeFromQueue(trackId: String) {
        val idx = queue.indexOfFirst { it.id == trackId }
        if (idx >= 0) removeFromQueue(idx)
    }

    /** 清空队列但保留当前播放（不清当前曲、不停播）。 */
    fun clearQueueKeepCurrent() {
        val cur = currentTrack
        queue = if (cur != null) listOf(cur) else emptyList()
        currentIndex = 0
    }

    fun dismissMiniBar() {
        pauseImmediate()
        miniBarDismissed = true
        AppAudioArbiter.clearPendingResume()
        runCatching { appCtx.stopService(Intent(appCtx, MusicPlaybackService::class.java)) }
    }

    fun setSleepTimer(minutes: Int?) {
        sleepJob?.cancel()
        sleepJob = null
        if (minutes == null || minutes <= 0) {
            sleepRemainingSec = null
            return
        }
        sleepRemainingSec = minutes * 60
        sleepJob = scope.launch {
            while (isActive) {
                val rem = sleepRemainingSec ?: break
                if (rem <= 0) break
                delay(1000)
                val next = (sleepRemainingSec ?: 1) - 1
                sleepRemainingSec = next
                if (next in 1..30) {
                    exo?.volume = (next / 30f).coerceIn(0.05f, 1f)
                }
                if (next <= 0) {
                    pauseImmediate()
                    exo?.volume = 1f
                    sleepRemainingSec = null
                    statusMessage = "睡眠定时已结束"
                    break
                }
            }
        }
    }

    private fun startTrack(track: MusicTrack) {
        activeLoadJob?.cancel()
        fadeJob?.cancel()
        previewUpgradedTrackId = null
        fullCatalog = emptyList()
        catalogTrackId = track.id
        failedStreamUrls.clear()
        failureRetryCount = 0
        currentTrack = track
        currentTime = 0.0
        duration = track.duration.coerceAtLeast(1.0)
        lyrics = emptyList()
        activeLyricIndex = 0
        statusMessage = null
        isLoading = true

        AppAudioArbiter.claim(AppAudioArbiter.Owner.MUSIC)
        store.recordRecent(track)

        val cachedPre = preResolvedNext?.takeIf { it.first == track.id }?.second
        if (cachedPre != null) preResolvedNext = null

        val cachedPath = store.cachedFile(track)?.absolutePath
        val enabled = store.enabledOnlineSources
        val nas = store.nasTracks
        val cookies = store.cookieMap()
        val autoFallback = store.settings.autoFallback
        val lrclibEnabled = store.settings.lrclibEnabled
        val preferredQuality = store.settings.preferredQuality

        activeLoadJob = scope.launch {
            val lrcJob = launch {
                val fetched = MusicProviderHub.fetchLyrics(track, lrclibEnabled, cookies)
                if (currentTrack?.id == track.id) {
                    lyrics = fetched
                    updateActiveLyric(currentTime)
                }
            }

            val resolved = cachedPre ?: MusicProviderHub.resolveStream(
                track = track,
                cachedFilePath = cachedPath,
                enabledSources = enabled,
                nasTracks = nas,
                cookies = cookies,
                autoFallback = autoFallback,
                preferredQuality = preferredQuality,
            )

            if (currentTrack?.id != track.id) {
                lrcJob.cancel()
                return@launch
            }

            // 后台汇全部音源完整目录，放不了自动切目录下一条。
            // Delayed: catalog re-resolves every source and must not
            // compete with the first seconds of playback bandwidth.
            launch {
                delay(4_000L)
                if (currentTrack?.id != track.id) return@launch
                val catalog = runCatching {
                    MusicProviderHub.findAlternatives(track, nas, cookies)
                }.getOrDefault(emptyList())
                if (currentTrack?.id == track.id && catalog.isNotEmpty()) setCatalog(track, catalog)
            }
            if (resolved != null) {
                loadResolved(resolved, track)
                if (!resolved.isCached && !resolved.url.startsWith("file://") && resolved.entitlement == MusicEntitlement.FULL) {
                    backgroundCacheIfEligible(resolved.url, resolved.headers, track)
                }
                // Pre-resolve the next queue track early so skipping /
                // auto-advance starts instantly (resolved-line cache).
                launch {
                    delay(3_000L)
                    if (currentTrack?.id == track.id) maybePreResolveNext(currentTime, force = true)
                }
            } else {
                isLoading = false
                isPlaying = false
                statusMessage = "暂无可播线路：" + (MusicProviderHub.lastResolveDiag ?: "全部音源无结果") + "，点播放可重试"
            }
        }
    }

    private fun loadResolved(
        resolved: MusicProviderHub.ResolvedAudio,
        track: MusicTrack,
        isRetry: Boolean = false,
        seekSec: Double = 0.0,
        autoPlay: Boolean = true,
    ) {
        if (!isRetry) failureRetryCount = 0
        currentStreamUrl = resolved.url
        activeQualityLabel = resolved.qualityLabel
        activeEntitlement = resolved.entitlement
        if (currentTrack?.id == track.id) {
            val updated = track.copy(qualityLabel = resolved.qualityLabel, entitlementName = resolved.entitlement.name)
            currentTrack = updated
            if (currentIndex in queue.indices && queue[currentIndex].id == track.id) {
                val nextQ = queue.toMutableList()
                nextQ[currentIndex] = updated
                queue = nextQ
            }
        }
        val p = ensurePlayer()
        val meta = MediaMetadata.Builder()
            .setTitle(track.title)
            .setArtist(track.artist)
            .setAlbumTitle(track.album)
            .apply {
                if (track.coverURL.isNotBlank()) setArtworkUri(Uri.parse(track.coverURL))
            }
            .build()

        val mediaItem = MediaItem.Builder()
            .setMediaId(track.id)
            .setUri(resolved.url)
            .setMediaMetadata(meta)
            .build()

        val httpFactory = OkHttpDataSource.Factory(okHttp).apply {
            // Browser UA + platform Referer: CDNs reject okhttp default UA.
            setDefaultRequestProperties(MusicProviderHub.streamHeaders(resolved))
        }
        val sourceFactory = DefaultMediaSourceFactory(DefaultDataSource.Factory(appCtx, httpFactory))
        p.setMediaSource(sourceFactory.createMediaSource(mediaItem))
        p.volume = 1f
        p.playbackParameters = PlaybackParameters(playbackRate)
        p.prepare()
        if (seekSec > 1.0) {
            p.seekTo((seekSec * 1000.0).toLong())
        }
        if (autoPlay) p.play() else p.pause()
        // Until STATE_READY/isPlaying callbacks fire this is loading,
        // not playing -- the mini bar must not pretend otherwise.
        isLoading = autoPlay
        isPlaying = false

        audioRoute.refresh()
        val route = audioRoute.info
        val fx = fxStore.settings
        val rawLossless = resolved.qualityLabel.contains("FLAC", true) ||
            resolved.qualityLabel.contains("ALAC", true) ||
            resolved.qualityLabel.contains("Hi-Res", true) ||
            resolved.qualityLabel.contains("母带") ||
            resolved.qualityLabel.contains("无损") ||
            resolved.qualityLabel.contains("SQ", true)
        signalPath = MusicSignalPath(
            sourceStage = "${resolved.actualSource.fullName} · 客户端直解",
            streamStage = if (resolved.isCached) "本机 LRU 离线缓存" else "直连 CDN / NAS 原流（零中转）",
            decodeStage = "Media3 FFmpeg / 硬解 · ${resolved.qualityLabel}",
            processingStage = if (fx.on) "均衡器已开启（${fx.preset} · 12 段实时 DSP · 非直通）" else "无处理 · 原始直通",
            outputStage = route.formattedOutputStage,
            deviceCapabilityNote = route.capabilityNote,
            isLossless = rawLossless && !route.isBluetooth && !fx.on,
            isCached = resolved.isCached,
        )
        if (resolved.actualSource != track.source) {
            statusMessage = "已自动换源至 ${resolved.actualSource.label}（${resolved.qualityLabel}）"
        } else if (resolved.entitlement == MusicEntitlement.PREVIEW) {
            statusMessage = "当前歌曲仅返回试听片段，完整歌曲目录会自动逐条切换"
        }
        runCatching { appCtx.startService(Intent(appCtx, MusicPlaybackService::class.java)) }
    }

    fun refreshSignalPathOutput() {
        val sp = signalPath ?: return
        val route = audioRoute.info
        val fx = fxStore.settings
        val rawLossless = activeQualityLabel.contains("FLAC", true) ||
            activeQualityLabel.contains("ALAC", true) ||
            activeQualityLabel.contains("Hi-Res", true) ||
            activeQualityLabel.contains("母带") ||
            activeQualityLabel.contains("无损") ||
            activeQualityLabel.contains("SQ", true)
        signalPath = sp.copy(
            processingStage = if (fx.on) "均衡器已开启（${fx.preset} · 12 段实时 DSP · 非直通）" else "无处理 · 原始直通",
            outputStage = route.formattedOutputStage,
            deviceCapabilityNote = route.capabilityNote,
            isLossless = rawLossless && !route.isBluetooth && !fx.on,
        )
    }

    private fun maybePreResolveNext(sec: Double, force: Boolean = false) {
        val rem = duration - sec
        if (queue.size <= 1 || playMode == MusicPlayMode.LOOP_ONE) return
        if (!force && (!isPlaying || rem <= 1.0 || rem > 45.0)) return
        val nextTrack = queue[(currentIndex + 1) % queue.size]
        if (preResolvedNext?.first == nextTrack.id || preResolvingId == nextTrack.id) return
        preResolvingId = nextTrack.id
        val cachedPath = store.cachedFile(nextTrack)?.absolutePath
        val enabled = store.enabledOnlineSources
        val nas = store.nasTracks
        val cookies = store.cookieMap()
        val autoFb = store.settings.autoFallback
        val prefQ = store.settings.preferredQuality
        scope.launch {
            val res = MusicProviderHub.resolveStream(nextTrack, cachedPath, enabled, nas, cookies, autoFb, prefQ)
            if (res != null) preResolvedNext = nextTrack.id to res
            if (preResolvingId == nextTrack.id) preResolvingId = null
        }
    }

    private fun handleTrackEnded() {
        if (playMode == MusicPlayMode.LOOP_ONE) {
            seekTo(0.0)
            exo?.play()
        } else {
            nextTrack(userInitiated = false)
        }
    }

    private fun updateActiveLyric(sec: Double) {
        if (lyrics.isEmpty()) return
        var idx = 0
        for (i in lyrics.indices) {
            if (lyrics[i].time <= sec + 0.15) idx = i else break
        }
        if (idx != activeLyricIndex) activeLyricIndex = idx
    }

    // ── Smooth Fade-out / Fade-in for AppAudioArbiter ───────────────────────────────────────────────

    fun fadeOutAndPause() {
        fadeJob?.cancel()
        val p = exo ?: return
        fadeJob = scope.launch {
            val steps = 6
            for (i in 1..steps) {
                p.volume = (1f - i / steps.toFloat()).coerceAtLeast(0f)
                delay(30)
            }
            p.pause()
            p.volume = 1f
            isPlaying = false
        }
    }

    fun fadeInAndResume() {
        if (currentTrack == null) return
        val p = exo ?: return
        fadeJob?.cancel()
        fadeJob = scope.launch {
            p.volume = 0.05f
            p.playbackParameters = PlaybackParameters(playbackRate)
            p.play()
            isPlaying = true
            val steps = 10
            for (i in 1..steps) {
                p.volume = (i / steps.toFloat()).coerceIn(0f, 1f)
                delay(50)
            }
        }
    }

    private fun pauseImmediate() {
        fadeJob?.cancel()
        exo?.pause()
        isPlaying = false
    }

    private fun backgroundCacheIfEligible(url: String, headers: Map<String, String>, track: MusicTrack) {
        scope.launch(Dispatchers.IO) {
            // Whole-file download must not steal first-play bandwidth.
            delay(15_000L)
            if (currentTrack?.id != track.id || !isPlaying) return@launch
            runCatching {
                val b = Request.Builder().url(url)
                headers.forEach { (k, v) -> b.header(k, v) }
                okHttp.newCall(b.build()).execute().use { resp ->
                    if (!resp.isSuccessful) return@launch
                    val body = resp.body ?: return@launch
                    val len = body.contentLength()
                    if (len > 45L * 1024L * 1024L) return@launch
                    val bytes = body.bytes()
                    if (bytes.size <= 45 * 1024 * 1024) {
                        store.cacheAudioBytesOffMain(bytes, track, url)
                    }
                }
            }
        }
    }
}
