package app.iduanju.music

import app.iduanju.ui.components.gradientBorderBrush

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.TrendingUp
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Album
import androidx.compose.material.icons.rounded.CalendarToday
import androidx.compose.material.icons.rounded.Cancel
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.LibraryMusic
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.PlayCircleOutline
import androidx.compose.material.icons.rounded.Radio
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.iduanju.IdjApp
import app.iduanju.ui.LocalNavigate
import app.iduanju.ui.components.GlassPullToRefresh
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

// ==================== Shared Coda Cards & Components ====================

@Composable
internal fun CodaPlaylistCoverCard(
    pl: MusicPlaylist,
    side: Dp,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(CodaTheme.Radius.shelfCover)
    Column(
        modifier = Modifier
            .width(side)
            .clickable(onClick = onClick),
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Box(
            Modifier
                .size(side)
                .shadow(
                    elevation = if (CodaTheme.dark) 8.dp else 4.dp,
                    shape = shape,
                    ambientColor = Color.Black.copy(alpha = if (CodaTheme.dark) 0.30f else 0.10f),
                    spotColor = Color.Black.copy(alpha = if (CodaTheme.dark) 0.30f else 0.10f),
                )
                .clip(shape)
                .border(0.5.dp, gradientBorderBrush(CodaTheme.divider), shape),
        ) {
            YMCoverImage(pl.displayCoverURL, Modifier.fillMaxSize(), corner = CodaTheme.Radius.shelfCover)
            pl.source?.let { src ->
                Row(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(8.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.36f))
                        .padding(horizontal = 7.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Icon(CodaTheme.sourceIcon(src), null, tint = Color.White, modifier = Modifier.size(10.dp))
                    Text(src.label, fontSize = 9.5.sp, fontWeight = FontWeight.SemiBold, color = Color.White, maxLines = 1)
                }
            }
            pl.playCountText?.takeIf { it.isNotBlank() }?.let { badge ->
                Row(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(8.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.45f))
                        .padding(horizontal = 7.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Icon(Icons.Rounded.PlayArrow, null, tint = Color.White, modifier = Modifier.size(10.dp))
                    Text(badge, fontSize = 10.sp, fontWeight = FontWeight.SemiBold, color = Color.White, maxLines = 1)
                }
            }
        }
        Text(
            text = pl.name,
            fontSize = 13.5.sp,
            fontWeight = FontWeight.Medium,
            color = CodaTheme.fg,
            maxLines = 2,
            lineHeight = 18.sp,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun CodaResponsiveTrackList(
    tracks: List<MusicTrack>,
    twoCol: Boolean,
    showRank: Boolean = false,
    dense: Boolean = false,
    onPlay: (MusicTrack) -> Unit,
    onRemoveTrack: ((MusicTrack) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    if (twoCol) {
        Column(modifier = modifier.fillMaxWidth()) {
            tracks.chunked(2).forEachIndexed { rowIdx, pair ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(28.dp)) {
                    pair.forEachIndexed { colIdx, t ->
                        val rank = if (showRank) rowIdx * 2 + colIdx + 1 else null
                        CodaTrackRow(
                            track = t,
                            rank = rank,
                            dense = dense || true,
                            onClick = { onPlay(t) },
                            onRemoveFromPlaylist = onRemoveTrack?.let { fn -> { fn(t) } },
                            modifier = Modifier.weight(1f),
                        )
                    }
                    if (pair.size == 1) Spacer(Modifier.weight(1f))
                }
            }
        }
    } else {
        Column(modifier = modifier.fillMaxWidth()) {
            tracks.forEachIndexed { idx, t ->
                CodaTrackRow(
                    track = t,
                    rank = if (showRank) idx + 1 else null,
                    dense = dense,
                    onClick = { onPlay(t) },
                    onRemoveFromPlaylist = onRemoveTrack?.let { fn -> { fn(t) } },
                )
            }
        }
    }
}

// ==================== Coda Track Row (with Backwards-Compatible TrackRowItem Alias) ====================

@Composable
internal fun CodaTrackRow(
    track: MusicTrack,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    rank: Int? = null,
    dense: Boolean = false,
    showDivider: Boolean = true,
    onRemoveFromPlaylist: (() -> Unit)? = null,
) {
    val player = IdjApp.instance.musicPlayer
    val store = IdjApp.instance.musicStore
    val go = LocalNavigate.current
    val isCurrent = player.currentTrack?.id == track.id
    val fav = store.isFavorite(track)
    var menuOpen by remember { mutableStateOf(false) }

    val artSide = if (dense) 44.dp else 48.dp
    val artRadius = if (dense) 7.dp else 9.dp
    val showPreview = (track.source == MusicSourceKind.ITUNES) ||
        (track.entitlement == MusicEntitlement.PREVIEW && !store.isTrackLoggedIn(track)) ||
        (isCurrent && player.activeEntitlement == MusicEntitlement.PREVIEW)

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onClick)
                .padding(vertical = if (dense) 5.dp else 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (rank != null) {
                Text(
                    text = "$rank",
                    fontSize = 13.5.sp,
                    fontWeight = if (rank <= 3) FontWeight.Bold else FontWeight.Medium,
                    color = if (rank <= 3) CodaTheme.accent else CodaTheme.tertiary,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.width(24.dp),
                )
            }

            Box(
                Modifier
                    .size(artSide)
                    .clip(RoundedCornerShape(artRadius))
                    .border(0.5.dp, gradientBorderBrush(CodaTheme.divider), RoundedCornerShape(artRadius)),
            ) {
                YMCoverImage(track.coverURL, Modifier.fillMaxSize(), corner = artRadius)
            }

            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = track.title,
                        fontSize = if (dense) 14.5.sp else 15.5.sp,
                        fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Medium,
                        color = if (isCurrent) CodaTheme.accent else CodaTheme.fg,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (showPreview) {
                        Text(
                            "试听",
                            fontSize = 9.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = CodaTheme.secondary,
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(CodaTheme.fill)
                                .padding(horizontal = 5.dp, vertical = 1.5.dp),
                        )
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    Icon(
                        imageVector = CodaTheme.sourceIcon(track.source),
                        contentDescription = null,
                        tint = CodaTheme.tertiary,
                        modifier = Modifier.size(12.dp),
                    )
                    Text(
                        text = if (track.album.isBlank()) track.artist else "${track.artist} - ${track.album}",
                        fontSize = 12.5.sp,
                        color = CodaTheme.secondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            if (isCurrent && player.isLoading) {
                CircularProgressIndicator(
                    modifier = Modifier.size(14.dp),
                    color = CodaTheme.accent,
                    strokeWidth = 2.dp,
                )
            } else if (isCurrent && player.isPlaying) {
                CodaPlayingEqualizer(active = true, color = CodaTheme.accent, height = 13.dp)
            } else {
                Text(
                    text = track.formattedDuration,
                    fontSize = 12.sp,
                    color = CodaTheme.tertiary,
                )
            }

            Box {
                IconButton(onClick = { menuOpen = true }, modifier = Modifier.size(28.dp)) {
                    Icon(Icons.Rounded.MoreHoriz, "更多操作", tint = CodaTheme.tertiary, modifier = Modifier.size(18.dp))
                }
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    DropdownMenuItem(
                        text = { Text("查看歌手：${track.primaryArtistName}", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        leadingIcon = { Icon(Icons.Rounded.Person, null, Modifier.size(18.dp)) },
                        onClick = {
                            menuOpen = false
                            go(MusicRoutes.artist(track.primaryArtistName, track.artistId, track.source.id, track.coverURL))
                        },
                    )
                    if (track.album.isNotBlank()) {
                        DropdownMenuItem(
                            text = { Text("查看专辑：${track.album}", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            leadingIcon = { Icon(Icons.Rounded.Album, null, Modifier.size(18.dp)) },
                            onClick = {
                                menuOpen = false
                                go(MusicRoutes.album(track.album, track.albumId, track.primaryArtistName, track.artistId, track.source.id, track.coverURL))
                            },
                        )
                    }
                    DropdownMenuItem(
                        text = { Text(if (fav) "取消喜欢" else "喜欢这首歌") },
                        leadingIcon = { Icon(if (fav) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder, null, Modifier.size(18.dp)) },
                        onClick = {
                            menuOpen = false
                            store.toggleFavorite(track)
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("打开全屏播放") },
                        leadingIcon = { Icon(Icons.Rounded.PlayCircleOutline, null, Modifier.size(18.dp)) },
                        onClick = {
                            menuOpen = false
                            onClick()
                            player.showFullPlayer = true
                        },
                    )
                    if (onRemoveFromPlaylist != null) {
                        DropdownMenuItem(
                            text = { Text("从歌单中移除", color = CodaTheme.heart) },
                            leadingIcon = { Icon(Icons.Rounded.DeleteOutline, null, tint = CodaTheme.heart, modifier = Modifier.size(18.dp)) },
                            onClick = {
                                menuOpen = false
                                onRemoveFromPlaylist()
                            },
                        )
                    }
                }
            }
        }

        if (showDivider) {
            val startIndent = artSide + 12.dp + if (rank != null) 36.dp else 0.dp
            HorizontalDivider(
                modifier = Modifier.padding(start = startIndent),
                thickness = 0.5.dp,
                color = CodaTheme.divider,
            )
        }
    }
}
