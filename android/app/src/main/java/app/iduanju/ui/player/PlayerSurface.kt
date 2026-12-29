@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package app.iduanju.ui.player

import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.Player
import androidx.media3.common.text.CueGroup
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import androidx.media3.ui.SubtitleView
import kotlin.math.ceil
import app.iduanju.core.hongguo.HGEpisode
import app.iduanju.ui.components.Motion

/** Centre-zone drag distances. */
internal object EpisodeSwipe {
    /** Fraction of the player height (capped at [MAX]) the drag must pass before releasing switches the episode. */
    const val THRESHOLD = 0.12f
    val MAX = 72.dp
    val FLICK_VELOCITY = 600.dp
    val FLICK_DISTANCE = 28.dp
    /** Rapid repeat swipes inside this window after a committed switch are ignored. */
    const val DEBOUNCE_MS = 700L
}

/** What releasing a centre-zone vertical drag should do. */
internal enum class EpisodeSwipeAction { None, Next, Prev, NextDrama, FirstBoundary, LastBoundary }

/**
 * Pure swipe decision: up (negative offset) = next episode, down = previous. A deliberate drag past
 * [thresholdPx] commits; a shorter flick commits on velocity + [flickDistancePx]. At the first/last
 * episode the boundary is reported (so the UI can hint instead of silently rubber-banding), except a
 * single-episode title, which never triggers. Live channel lists wrap, so they pass hasPrev/hasNext
 * true and never hit a boundary.
 */
internal fun episodeSwipeDecision(
    offsetPx: Float,
    velocityYPx: Float,
    thresholdPx: Float,
    flickVelocityPx: Float,
    flickDistancePx: Float,
    hasPrev: Boolean,
    hasNext: Boolean,
    episodeCount: Int,
    hasNextDrama: Boolean,
): EpisodeSwipeAction {
    val wantNext = offsetPx < -thresholdPx || (velocityYPx < -flickVelocityPx && offsetPx < -flickDistancePx)
    val wantPrev = offsetPx > thresholdPx || (velocityYPx > flickVelocityPx && offsetPx > flickDistancePx)
    return when {
        wantNext && hasNext -> EpisodeSwipeAction.Next
        wantNext && hasNextDrama -> EpisodeSwipeAction.NextDrama
        wantNext && episodeCount > 1 -> EpisodeSwipeAction.LastBoundary
        wantPrev && hasPrev -> EpisodeSwipeAction.Prev
        wantPrev && episodeCount > 1 -> EpisodeSwipeAction.FirstBoundary
        else -> EpisodeSwipeAction.None
    }
}

internal fun episodeSwipeDebounced(nowMs: Long, lastCommitMs: Long): Boolean =
    lastCommitMs > 0L && nowMs - lastCommitMs < EpisodeSwipe.DEBOUNCE_MS

/**
 * The video with everything that moves with it: 画面比例 zoom, the follow-finger offset, the first-frame handoff and
 * the neighbouring episode / channel sliding in. Drag and zoom are read in layer blocks, so they redraw without
 * recomposing.
 */
@Composable
internal fun PlayerSurface(session: PlayerSession, ui: PlayerUi, enhance: EnhanceState, aspect: Float, height: Float, nextDrama: NextDramaController, modifier: Modifier = Modifier) {
    // 画面比例 铺满: a Compose-side zoom of the FIT-sized video. PlayerView.resizeMode = ZOOM only re-lays out the inner
    // AspectRatioFrameLayout, which the AndroidView holder often skips (outer size unchanged), and does nothing visible
    // for 9:16 sources that already match the screen or carry baked-in letterbox bars.
    val target = remember(ui.fill, session.videoAspect, aspect) {
        if (!ui.fill) 1f
        else (if (session.videoAspect > 0f && aspect > 0f) maxOf(aspect / session.videoAspect, session.videoAspect / aspect) else 1.22f).coerceIn(1.18f, 2.4f)
    }
    val zoom = animateFloatAsState(target, tween(Motion.MEDIUM), label = "videoZoom")
    Box(modifier.background(Color.Black)) {
        Box(Modifier.fillMaxSize().graphicsLayer { translationY = ui.dragY }) {
            VideoView(session, ui, enhance, zoom.value, Modifier.fillMaxSize().clipToBounds().graphicsLayer { scaleX = zoom.value; scaleY = zoom.value })
        }
        if (session.shade) Box(Modifier.fillMaxSize().background(Color.Black))
        // First frame of the new episode until the player renders it (no second ExoPlayer / MediaCodec).
        session.handoff?.let { bmp ->
            Box(Modifier.fillMaxSize().background(Color.Black)) {
                Image(remember(bmp) { bmp.asImageBitmap() }, null, Modifier.fillMaxSize().clipToBounds().graphicsLayer { scaleX = zoom.value; scaleY = zoom.value },
                    contentScale = if (ui.fill) ContentScale.Crop else ContentScale.Fit)
            }
        }
        DragNeighbour(session, ui, height, nextDrama)
    }
}

@Composable
private fun VideoView(session: PlayerSession, ui: PlayerUi, enhance: EnhanceState, zoom: Float, modifier: Modifier) {
    // Y4: persisted user subtitle-size step (0 = 小 ×0.85, 1 = 默认, 2 = 大 ×1.15).
    val ctx = LocalContext.current
    val sizeStep = remember { PlayerPrefs.getSubtitleSizeStep(ctx) }
    val sizeScale = when (sizeStep) { 0 -> 0.85f; 2 -> 1.15f; else -> 1f }
    // Y4/Y6: base fractional size + live long-cue shrink, shared by the update block and the
    // cue listener below. Plain holder, not Compose State: the listener mutates it off the
    // composition, and the update block reads it.
    val sizing = remember { SubtitleSizing() }
    // Y6: shrink the font while a cue would wrap past MAX_SUBTITLE_LINES, restore when it ends.
    val cueListener = remember(session.player) {
        object : Player.Listener {
            override fun onCues(cueGroup: CueGroup) {
                sizing.cues = cueGroup
                val scale = longCueShrinkScale(sizing, cueGroup)
                if (scale != sizing.shrinkScale) {
                    sizing.shrinkScale = scale
                    applySubtitleFraction(sizing)
                }
            }
        }
    }
    DisposableEffect(session.player) {
        session.player.addListener(cueListener)
        onDispose { session.player.removeListener(cueListener) }
    }
    AndroidView(
        factory = {
            (android.view.LayoutInflater.from(it).inflate(app.iduanju.R.layout.player_texture_view, null) as PlayerView).apply {
                useController = false
                setBackgroundColor(android.graphics.Color.TRANSPARENT)
                setShutterBackgroundColor(android.graphics.Color.TRANSPARENT)
                setKeepContentOnPlayerReset(true)
                resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                subtitleView?.apply {
                    setStyle(CaptionStyleCompat(android.graphics.Color.WHITE, android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT,
                        CaptionStyleCompat.EDGE_TYPE_OUTLINE, 0xCC000000.toInt(), null))
                    setFractionalTextSize(SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * 0.92f)
                }
                sizing.view = subtitleView
                subtitleView?.addOnLayoutChangeListener(sizing)
                player = session.player
                (videoSurfaceView as? android.view.TextureView)?.let { tv ->
                    tv.isOpaque = true
                    enhance.textureView = tv
                }
            }
        },
        update = { view ->
            // Re-run on every new video size: the aspect-ratio frame inside must be laid out again.
            session.videoAspect
            if (view.player !== session.player) view.player = session.player
            view.findViewById<android.view.View>(androidx.media3.ui.R.id.exo_content_frame)?.requestLayout()
            val tv = view.videoSurfaceView as? android.view.TextureView
            tv?.isOpaque = true
            if (tv !== enhance.textureView) enhance.textureView = tv
            sizing.sizeScale = sizeScale
            sizing.zoom = zoom
            sizing.chromeVisible = ui.showChrome && !ui.locked
            sizing.refresh()
        },
        onRelease = {
            it.subtitleView?.removeOnLayoutChangeListener(sizing)
            sizing.view = null
            it.player = null
        },
        modifier = modifier,
    )
}

/** Y4/Y6: the SubtitleView's base fractional size and the live long-cue shrink factor. */
private class SubtitleSizing : android.view.View.OnLayoutChangeListener {
    var sizeScale = 1f
    var zoom = 1f
    var chromeVisible = false
    var cues: CueGroup? = null

    override fun onLayoutChange(v: android.view.View, left: Int, top: Int, right: Int, bottom: Int,
        oldLeft: Int, oldTop: Int, oldRight: Int, oldBottom: Int) {
        if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) refresh()
    }

    fun refresh() {
        val sv = view ?: return
        val w = sv.width.toFloat()
        val h = sv.height.toFloat()
        if (w <= 0f || h <= 0f) return
        baseFraction = minOf(w, h) * SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * 0.92f * sizeScale / h
        shrinkScale = cues?.let { longCueShrinkScale(this, it) } ?: 1f
        applySubtitleFraction(this)
        // Keep the bottom edge above the controls, compensating for centre-based zoom.
        val def = SubtitleView.DEFAULT_BOTTOM_PADDING_FRACTION
        val marginDp = if (w > h) 128f else 158f
        val base = if (chromeVisible) (marginDp * sv.resources.displayMetrics.density / h).coerceIn(def, 0.45f) else def
        sv.setBottomPaddingFraction(if (zoom <= 1f) base else (0.5f - (0.5f - base) / zoom).coerceIn(base, 0.45f))
    }

    var view: SubtitleView? = null
    var baseFraction: Float = SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * 0.92f
    /** < 1 while a cue longer than [MAX_SUBTITLE_LINES] is showing; 1 otherwise. */
    var shrinkScale: Float = 1f
    var appliedFraction: Float = -1f
}

/** Y6: max subtitle lines on screen. */
private const val MAX_SUBTITLE_LINES = 3

/** Applies base × shrink once; repeated calls with the same value are a no-op, so the update
 * block and the cue listener never fight each other into a layout loop. */
private fun applySubtitleFraction(sizing: SubtitleSizing) {
    val sv = sizing.view ?: return
    val target = sizing.baseFraction * sizing.shrinkScale
    if (target != sizing.appliedFraction) {
        sv.setFractionalTextSize(target)
        sizing.appliedFraction = target
    }
}

/** CJK / full-width glyphs occupy ~1 em, Latin/digits ~0.5 em — used to estimate wrapped lines. */
private fun Char.isFullWidth(): Boolean = this in '\u2E80'..'\u9FFF' || this in '\uAC00'..'\uD7AF' ||
    this in '\uF900'..'\uFAFF' || this in '\uFF00'..'\uFFEF' || this in '\u3000'..'\u303F'

/** Y6: estimates how many lines [cueGroup] wraps to at the base size, from the text length and
 * the view width (explicit '\n' breaks count as line starts). Returns the shrink scale that
 * fits the cues into [MAX_SUBTITLE_LINES] (1f when they already fit; never below 0.6f, so a
 * very long cue stays readable instead of shrinking to nothing). */
private fun longCueShrinkScale(sizing: SubtitleSizing, cueGroup: CueGroup): Float {
    val sv = sizing.view ?: return 1f
    val vw = sv.width.toFloat(); val vh = sv.height.toFloat()
    if (vw <= 0f || vh <= 0f) return 1f
    val fontPx = sizing.baseFraction * vh
    var lines = 0
    for (cue in cueGroup.cues) {
        val text = cue.text?.toString().orEmpty()
        if (text.isEmpty()) continue
        for (seg in text.split('\n')) {
            var em = 0f
            for (ch in seg) em += if (ch.isFullWidth()) 1f else 0.5f
            lines += maxOf(1, ceil(em * fontPx / (vw * 0.92f)).toInt())
        }
    }
    return if (lines > MAX_SUBTITLE_LINES) (MAX_SUBTITLE_LINES.toFloat() / lines).coerceIn(0.6f, 1f) else 1f
}

/** What slides in under the finger: next / previous episode, channel, or the recommended drama after the last episode. */
@Composable
private fun DragNeighbour(session: PlayerSession, ui: PlayerUi, height: Float, nextDrama: NextDramaController) {
    val dir by remember(ui) { derivedStateOf { if (ui.dragY < -0.5f) 1 else if (ui.dragY > 0.5f) -1 else 0 } }
    if (dir == 0) return
    val index = session.neighbour(dir)
    val ep = index?.let { session.episodes.getOrNull(it) }
    val place = Modifier.fillMaxSize().graphicsLayer { translationY = ui.dragY + if (dir > 0) height else -height }
    if (ep != null) {
        if (session.channelList) ChannelPreview(ep, index + 1, place) else EpisodeFramePreview(ep, ui.fill, place)
        return
    }
    val pick = nextDrama.swipePick?.takeIf { dir > 0 } ?: return
    val threshold = with(androidx.compose.ui.platform.LocalDensity.current) { minOf(height * EpisodeSwipe.THRESHOLD, EpisodeSwipe.MAX.toPx()) }
    val armed by remember(threshold) { derivedStateOf { kotlin.math.abs(ui.dragY) > threshold } }
    NextDramaSwitchPreview(pick = pick, armed = armed, modifier = place)
}

/** The cached first video frame, or a clean black card with the episode number. */
@Composable
private fun EpisodeFramePreview(ep: HGEpisode, fill: Boolean, modifier: Modifier) {
    val bmp = remember(ep.vid) { EpisodeCache.peekFirstFrame(ep.vid)?.asImageBitmap() }
    Box(modifier.background(Color.Black), contentAlignment = Alignment.Center) {
        if (bmp != null) Image(bmp, null, Modifier.fillMaxSize(), contentScale = if (fill) ContentScale.Crop else ContentScale.Fit)
        else Text(ep.title.takeIf { it.isNotBlank() && it.length <= 24 } ?: "第 ${ep.ep} 集", color = Color.White.copy(0.5f), fontSize = 16.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun ChannelPreview(ep: HGEpisode, number: Int, modifier: Modifier) {
    Column(modifier.background(Color.Black).padding(horizontal = 40.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Text("%03d".format(number), color = Color.White.copy(0.45f), fontSize = 15.sp, fontWeight = FontWeight.Medium)
        Text(ep.title.ifBlank { "频道 $number" }, color = Color.White, fontSize = 24.sp, lineHeight = 31.sp, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center, modifier = Modifier.padding(top = 8.dp))
        ep.page?.takeIf { it.isNotBlank() }?.let { Text(it, color = Color.White.copy(0.55f), fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp)) }
    }
}
