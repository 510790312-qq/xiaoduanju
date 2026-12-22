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
private fun CodaExploreChartSquareCard(
    chart: MusicChart,
    side: Dp,
    onOpen: () -> Unit,
    onPlayFirst: (() -> Unit)?,
) {
    val cover = chart.coverURLs.firstOrNull().orEmpty()
    val palette = CodaTheme.paletteForName(chart.displaySourceLabel)
    // Exact concentricity: 28dp play circle (R=14) + 8dp inset == 22dp cover corner radius
    val cardRadius = CodaConcentric.outerForCircle(28.dp, 8.dp) // 22dp
    val shape = RoundedCornerShape(cardRadius)

    Column(
        modifier = Modifier
            .width(side)
            .clickable(onClick = onOpen),
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Box(
            Modifier
                .size(side)
                .clip(shape)
                .border(0.5.dp, gradientBorderBrush(CodaTheme.divider), shape),
        ) {
            if (cover.isNotBlank()) {
                YMCoverImage(cover, Modifier.fillMaxSize(), corner = cardRadius)
            } else {
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(Brush.linearGradient(listOf(palette[0], palette[2]))),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(chart.name.take(4), fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Color.White, modifier = Modifier.padding(10.dp))
                }
            }

            Box(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(10.dp)
                    .height(22.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.44f))
                    .padding(horizontal = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(chart.displaySourceLabel, fontSize = 9.5.sp, fontWeight = FontWeight.Bold, color = Color.White, maxLines = 1)
            }

            if (onPlayFirst != null) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(8.dp)
                        .size(28.dp)
                        .shadow(5.dp, CircleShape)
                        .clip(CircleShape)
                        .background(CodaTheme.accent)
                        .clickable(onClick = onPlayFirst),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Rounded.PlayArrow, "播放", tint = CodaTheme.onAccent, modifier = Modifier.size(16.dp).offset(x = 1.dp))
                }
            }
        }
        Text(chart.name, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, color = CodaTheme.fg, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(
            chart.tracks.firstOrNull()?.let { "${it.title} · ${it.primaryArtistName}" } ?: chart.updatedLabel,
            fontSize = 11.5.sp,
            color = CodaTheme.secondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun CodaExplorePlaylistGridCard(
    pl: MusicPlaylist,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(18.dp)
    Column(
        modifier = modifier.clickable(onClick = onClick),
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .clip(shape)
                .border(0.5.dp, gradientBorderBrush(CodaTheme.divider), shape),
        ) {
            YMCoverImage(pl.displayCoverURL, Modifier.fillMaxSize(), corner = 18.dp)
            pl.playCountText?.takeIf { it.isNotBlank() }?.let { badge ->
                // 20dp capsule (R=10) + 8dp inset == 18dp outer radius
                Row(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(8.dp)
                        .height(20.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.46f))
                        .padding(horizontal = 8.dp),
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
private fun CodaChartCard(
    chart: MusicChart,
    onOpen: () -> Unit,
    onPlayFirst: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val cover = chart.coverURLs.firstOrNull().orEmpty()
    // Double concentricity: outer 26dp -> inset 10dp -> cover 16dp -> inset 4dp -> 24dp play circle (R=12)
    val cardInset = 10.dp
    val playInset = 4.dp
    val coverRadius = CodaConcentric.outerForCircle(24.dp, playInset) // 16dp
    val outerRadius = CodaConcentric.outer(coverRadius, cardInset) // 26dp
    val outerShape = RoundedCornerShape(outerRadius)
    val coverShape = RoundedCornerShape(coverRadius)

    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(outerShape)
            .background(CodaTheme.subtleFill)
            .border(0.6.dp, gradientBorderBrush(CodaTheme.divider), outerShape)
            .clickable(onClick = onOpen)
            .padding(cardInset),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Box(
            Modifier
                .size(96.dp)
                .clip(coverShape)
                .border(0.5.dp, gradientBorderBrush(CodaTheme.divider), coverShape),
        ) {
            if (cover.isNotBlank()) {
                YMCoverImage(cover, Modifier.fillMaxSize(), corner = coverRadius)
            } else {
                val p = CodaTheme.paletteForName(chart.displaySourceLabel)
                Box(
                    Modifier.fillMaxSize().background(Brush.linearGradient(listOf(p[0], p[2]))),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(chart.name.take(2), fontSize = 24.sp, fontWeight = FontWeight.Bold, color = Color.White)
                }
            }
            if (onPlayFirst != null) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(playInset)
                        .size(24.dp)
                        .shadow(4.dp, CircleShape)
                        .clip(CircleShape)
                        .background(CodaTheme.accent)
                        .clickable(onClick = onPlayFirst),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Rounded.PlayArrow, "播放", tint = CodaTheme.onAccent, modifier = Modifier.size(15.dp).offset(x = 0.5.dp))
                }
            }
        }

        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    chart.name,
                    fontSize = 15.5.sp,
                    fontWeight = FontWeight.Bold,
                    color = CodaTheme.fg,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    chart.displaySourceLabel,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = CodaTheme.accent,
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(CodaTheme.accent.copy(alpha = 0.11f))
                        .padding(horizontal = 7.dp, vertical = 2.dp),
                )
            }
            chart.tracks.take(3).forEachIndexed { idx, t ->
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "${idx + 1}",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (idx == 0) CodaTheme.accent else CodaTheme.tertiary,
                        modifier = Modifier.width(14.dp),
                    )
                    Text(
                        "${t.title} - ${t.artist}",
                        fontSize = 12.5.sp,
                        color = CodaTheme.secondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun CodaEmptySourcesView(
    isWideLayout: Boolean,
    activeLxNames: List<String>,
    nasTracks: List<MusicTrack>,
    onOpenPlugins: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenImportMF: () -> Unit,
    onOpenAddNAS: () -> Unit,
    onOpenNasTab: () -> Unit,
    onPlayTrack: (MusicTrack, List<MusicTrack>) -> Unit,
    modifier: Modifier = Modifier,
) {
    // Exact bottom concentricity: 40dp capsule CTA (R=20) + 12dp inset == 32dp outer radius
    val outerRadius = CodaConcentric.outerForCircle(40.dp, 12.dp) // 32dp
    val heroShape = RoundedCornerShape(outerRadius)

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(20.dp)) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(heroShape)
                .background(CodaTheme.subtleFill)
                .border(0.6.dp, gradientBorderBrush(CodaTheme.divider), heroShape)
                .padding(start = 14.dp, end = 14.dp, top = 26.dp, bottom = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Box(
                Modifier
                    .size(68.dp)
                    .clip(CircleShape)
                    .background(CodaTheme.accentGradient()),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = if (activeLxNames.isEmpty()) Icons.Rounded.LibraryMusic else Icons.Rounded.GraphicEq,
                    contentDescription = null,
                    tint = CodaTheme.onAccent,
                    modifier = Modifier.size(30.dp),
                )
            }

            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    if (activeLxNames.isEmpty()) "暂未安装音乐插件" else "已导入洛雪音源，还需曲库插件",
                    fontSize = 19.sp,
                    fontWeight = FontWeight.Bold,
                    color = CodaTheme.fg,
                    textAlign = TextAlign.Center,
                )
                Text(
                    if (activeLxNames.isEmpty()) {
                        "App 保持纯净，不内置第三方在线音乐平台。可导入外部音乐插件（.idjplugin）、MusicFree 插件，或连接个人 NAS 与洛雪音源。"
                    } else {
                        "已启用「${activeLxNames.joinToString("、")}」。洛雪 .js 仅负责音频直链解析，导入任意曲库插件即可搜歌看榜并自动联动。"
                    },
                    fontSize = 13.5.sp,
                    color = CodaTheme.secondary,
                    textAlign = TextAlign.Center,
                    lineHeight = 20.sp,
                )
            }

            Column(
                modifier = Modifier.widthIn(max = if (isWideLayout) 320.dp else 460.dp).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(44.dp)
                        .clip(CircleShape)
                        .background(CodaTheme.primaryCTA)
                        .clickable(onClick = onOpenPlugins),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("前往插件管理安装音乐插件", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = CodaTheme.onPrimaryCTA)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Box(
                        Modifier
                            .weight(1f)
                            .height(40.dp)
                            .clip(CircleShape)
                            .background(CodaTheme.fill)
                            .clickable(onClick = onOpenImportMF),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("导入 MusicFree", fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, color = CodaTheme.fg)
                    }
                    Box(
                        Modifier
                            .weight(1f)
                            .height(40.dp)
                            .clip(CircleShape)
                            .background(CodaTheme.fill)
                            .clickable(onClick = onOpenAddNAS),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("连接个人 NAS", fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, color = CodaTheme.fg)
                    }
                }
            }
        }

        // 2×2 Supported Music Ecosystem Guide
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            CodaSectionHeader("支持的音乐生态", subtitle = "自由组合曲库与无损音源")
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Max), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    CodaGuideTile(
                        icon = Icons.Rounded.Extension,
                        tint = CodaTheme.accent,
                        title = "音乐目录插件",
                        detail = "支持榜单、日推、歌单与账号同步",
                        onClick = onOpenPlugins,
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                    )
                    CodaGuideTile(
                        icon = Icons.Rounded.GraphicEq,
                        tint = CodaTheme.rgb(0x00A8E8),
                        title = "洛雪无损音源",
                        detail = "导入 .js 脚本解锁 FLAC / Hi-Res",
                        onClick = onOpenSettings,
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                    )
                }
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Max), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    CodaGuideTile(
                        icon = Icons.Rounded.LibraryMusic,
                        tint = CodaTheme.heart,
                        title = "MusicFree 插件",
                        detail = "兼容主流社区单文件插件链接",
                        onClick = onOpenImportMF,
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                    )
                    CodaGuideTile(
                        icon = Icons.Rounded.Storage,
                        tint = CodaTheme.rgb(0x6D6EFF),
                        title = "个人 NAS 曲库",
                        detail = "直连 Navidrome / Emby / 飞牛音乐",
                        onClick = onOpenAddNAS,
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                    )
                }
            }
        }

        if (nasTracks.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                CodaSectionHeader("个人 NAS 曲库（${nasTracks.size}）", showChevron = true, onTapTitle = onOpenNasTab)
                nasTracks.take(6).forEachIndexed { idx, t ->
                    CodaTrackRow(rank = idx + 1, track = t, onClick = { onPlayTrack(t, nasTracks) })
                }
            }
        }
    }
}

@Composable
private fun CodaGuideTile(
    icon: ImageVector,
    tint: Color,
    title: String,
    detail: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val inset = 12.dp
    val iconRadius = 12.dp
    val outerRadius = CodaConcentric.outer(iconRadius, inset) // 24dp
    val shape = RoundedCornerShape(outerRadius)

    Column(
        modifier = modifier
            .clip(shape)
            .background(CodaTheme.subtleFill)
            .border(0.6.dp, gradientBorderBrush(CodaTheme.divider), shape)
            .clickable(onClick = onClick)
            .padding(inset),
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Box(
            Modifier
                .size(36.dp)
                .clip(RoundedCornerShape(iconRadius))
                .background(tint.copy(alpha = 0.15f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, null, tint = tint, modifier = Modifier.size(19.dp))
        }
        Text(title, fontSize = 14.sp, fontWeight = FontWeight.Bold, color = CodaTheme.fg, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(detail, fontSize = 11.5.sp, color = CodaTheme.secondary, maxLines = 2, lineHeight = 16.sp, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun CodaLibraryCategoryTile(
    title: String,
    subtitle: String,
    icon: ImageVector,
    tint: Color,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tileInset = 10.dp
    val iconRadius = 12.dp
    val outerRadius = CodaConcentric.outer(iconRadius, tileInset) // 22dp
    val shape = RoundedCornerShape(outerRadius)

    Row(
        modifier = modifier
            .then(
                if (selected) {
                    Modifier.shadow(6.dp, shape, ambientColor = Color.Black.copy(alpha = if (CodaTheme.dark) 0.24f else 0.08f))
                } else Modifier,
            )
            .clip(shape)
            .background(if (selected) CodaTheme.surface else CodaTheme.subtleFill)
            .border(if (selected) 1.2.dp else 0.6.dp, gradientBorderBrush(if (selected) tint.copy(alpha = 0.58f) else CodaTheme.divider), shape)
            .clickable(onClick = onClick)
            .padding(tileInset),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(11.dp),
    ) {
        Box(
            Modifier
                .size(40.dp)
                .clip(RoundedCornerShape(iconRadius))
                .background(tint.copy(alpha = if (selected) 0.22f else 0.14f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, null, tint = tint, modifier = Modifier.size(20.dp))
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, fontSize = 14.5.sp, fontWeight = FontWeight.Bold, color = CodaTheme.fg, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, fontSize = 11.5.sp, color = CodaTheme.secondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun CodaLibraryEmptyCard(
    icon: ImageVector,
    tint: Color,
    title: String,
    subtitle: String,
    primaryLabel: String,
    onPrimary: () -> Unit,
    secondaryLabel: String?,
    onSecondary: (() -> Unit)?,
) {
    // Exact bottom concentricity: 40dp capsule CTA (R=20) + 12dp inset == 32dp outer radius
    val outerRadius = CodaConcentric.outerForCircle(40.dp, 12.dp) // 32dp
    val shape = RoundedCornerShape(outerRadius)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(CodaTheme.subtleFill)
            .border(0.6.dp, gradientBorderBrush(CodaTheme.divider), shape)
            .padding(start = 14.dp, end = 14.dp, top = 24.dp, bottom = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Box(
            Modifier
                .size(58.dp)
                .clip(CircleShape)
                .background(tint.copy(alpha = 0.15f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, null, tint = tint, modifier = Modifier.size(26.dp))
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(title, fontSize = 16.5.sp, fontWeight = FontWeight.Bold, color = CodaTheme.fg)
            Text(subtitle, fontSize = 13.sp, color = CodaTheme.secondary, textAlign = TextAlign.Center, lineHeight = 19.sp)
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                Modifier
                    .weight(1f)
                    .height(40.dp)
                    .clip(CircleShape)
                    .background(CodaTheme.primaryCTA)
                    .clickable(onClick = onPrimary),
                contentAlignment = Alignment.Center,
            ) {
                Text(primaryLabel, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, color = CodaTheme.onPrimaryCTA)
            }
            if (secondaryLabel != null && onSecondary != null) {
                Box(
                    Modifier
                        .weight(1f)
                        .height(40.dp)
                        .clip(CircleShape)
                        .background(CodaTheme.fill)
                        .clickable(onClick = onSecondary),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(secondaryLabel, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, color = CodaTheme.fg)
                }
            }
        }
    }
}

@Composable
private fun CodaLibraryPlaylistRow(
    pl: MusicPlaylist,
    isLocal: Boolean,
    onClick: () -> Unit,
    onDelete: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val rowInset = 10.dp
    val coverRadius = 12.dp
    val outerRadius = CodaConcentric.outer(coverRadius, rowInset) // 22dp
    val shape = RoundedCornerShape(outerRadius)

    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(CodaTheme.subtleFill)
            .border(0.6.dp, gradientBorderBrush(CodaTheme.divider), shape)
            .clickable(onClick = onClick)
            .padding(rowInset),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            Modifier
                .size(56.dp)
                .clip(RoundedCornerShape(coverRadius)),
            contentAlignment = Alignment.Center,
        ) {
            YMCoverImage(pl.displayCoverURL, Modifier.fillMaxSize(), corner = coverRadius)
            if (pl.playCountText == "红心") {
                Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.28f)))
                Icon(Icons.Rounded.Favorite, null, tint = Color.White, modifier = Modifier.size(20.dp))
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(pl.name, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = CodaTheme.fg, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                if (isLocal) "${pl.tracks.size} 首 · 本机存储" else pl.subtitle,
                fontSize = 12.5.sp,
                color = CodaTheme.secondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (!isLocal) {
            pl.source?.let { src ->
                Text(
                    src.label,
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = CodaTheme.accent,
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(CodaTheme.accent.copy(alpha = 0.11f))
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                )
            }
            Icon(Icons.Rounded.ChevronRight, null, tint = CodaTheme.tertiary, modifier = Modifier.size(18.dp))
        } else if (onDelete != null) {
            IconButton(onClick = onDelete, modifier = Modifier.size(34.dp)) {
                Icon(Icons.Rounded.DeleteOutline, "删除歌单", tint = CodaTheme.tertiary, modifier = Modifier.size(19.dp))
            }
        }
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
internal fun TrackRowItem(rank: Int, track: MusicTrack, onClick: () -> Unit) {
    CodaTrackRow(track = track, rank = rank, onClick = onClick)
}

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

            if (isCurrent) {
                CodaPlayingEqualizer(active = player.isPlaying, color = CodaTheme.accent, height = 13.dp)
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
