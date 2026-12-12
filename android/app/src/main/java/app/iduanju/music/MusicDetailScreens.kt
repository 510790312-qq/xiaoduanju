package app.iduanju.music

import android.annotation.SuppressLint
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Message
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.iduanju.IdjApp
import app.iduanju.ui.LocalNavigate
import app.iduanju.ui.components.LocalLayoutMetrics
import coil.compose.AsyncImage
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

// ── 3. Artist Detail Screen (歌手详情) ──────────────────────────────────────────────────────────────

@Composable
fun MusicArtistDetailScreen(
    name: String,
    artistId: String?,
    sourceId: String,
    coverHint: String,
    onBack: () -> Unit,
) {
    val player = IdjApp.instance.musicPlayer
    val go = LocalNavigate.current
    val metrics = LocalLayoutMetrics.current
    var detail by remember { mutableStateOf<MusicArtistDetail?>(null) }
    var loading by remember { mutableStateOf(true) }
    var bioOpen by remember { mutableStateOf(false) }

    LaunchedEffect(name, artistId, sourceId) {
        loading = true
        detail = MusicProviderHub.fetchArtistDetail(name, artistId, sourceId, coverHint)
        loading = false
    }

    val bottomPad = if (player.shouldShowGlobalMiniBar) 96.dp else 32.dp

    Box(Modifier.fillMaxSize().background(YMColors.base)) {
        Column(Modifier.fillMaxSize().statusBarsPadding()) {
            MusicSecondaryTopBar(title = detail?.name ?: name, onBack = onBack)
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = bottomPad),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                item("hero") {
                    Box(Modifier.fillMaxWidth().height(230.dp)) {
                        YMCoverImage(detail?.coverURL?.ifBlank { coverHint } ?: coverHint, Modifier.fillMaxSize(), corner = 0.dp)
                        Box(
                            Modifier.fillMaxSize().background(
                                Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.35f), YMColors.base)),
                            ),
                        )
                        Column(Modifier.align(Alignment.BottomStart).padding(horizontal = metrics.pagePadding, vertical = 10.dp)) {
                            Text(detail?.name ?: name, fontSize = 26.sp, fontWeight = FontWeight.Black, color = YMColors.fg)
                            detail?.let { d ->
                                Text("${d.hotSongs.size} 首热门 · ${d.albums.size} 张专辑", fontSize = 12.5.sp, color = YMColors.secondary)
                            }
                        }
                    }
                }

                item("actions") {
                    Row(Modifier.fillMaxWidth().padding(horizontal = metrics.pagePadding), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Box(
                            Modifier
                                .weight(1f)
                                .height(44.dp)
                                .clip(CircleShape)
                                .background(if (YMColors.dark) Color.White else Color.Black)
                                .clickable(enabled = !detail?.hotSongs.isNullOrEmpty()) {
                                    val list = detail?.hotSongs.orEmpty()
                                    list.firstOrNull()?.let { player.play(it, list) }
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Icon(Icons.Filled.PlayArrow, null, tint = if (YMColors.dark) Color.Black else Color.White, modifier = Modifier.size(18.dp))
                                Text("播放热门", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = if (YMColors.dark) Color.Black else Color.White)
                            }
                        }
                        Box(
                            Modifier
                                .weight(1f)
                                .height(44.dp)
                                .clip(CircleShape)
                                .background(YMColors.fill)
                                .clickable(enabled = !detail?.hotSongs.isNullOrEmpty()) {
                                    val list = detail?.hotSongs.orEmpty().shuffled()
                                    if (list.isNotEmpty()) {
                                        player.playMode = MusicPlayMode.SHUFFLE
                                        player.play(list.first(), list)
                                    }
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Icon(Icons.Filled.Shuffle, null, tint = YMColors.fg, modifier = Modifier.size(18.dp))
                                Text("随机播放", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = YMColors.fg)
                            }
                        }
                    }
                }

                detail?.bio?.takeIf { it.isNotBlank() }?.let { bio ->
                    item("bio") {
                        YMDashedCard(Modifier.padding(horizontal = metrics.pagePadding).fillMaxWidth().clickable { bioOpen = !bioOpen }) {
                            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(bio, fontSize = 13.sp, color = YMColors.fg.copy(alpha = 0.86f), maxLines = if (bioOpen) Int.MAX_VALUE else 3, overflow = TextOverflow.Ellipsis, lineHeight = 19.sp)
                                Text(if (bioOpen) "收起简介" else "展开简介", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = YMColors.accent)
                            }
                        }
                    }
                }

                if (loading) {
                    item("loading") {
                        Box(Modifier.fillMaxWidth().padding(vertical = 36.dp), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(Modifier.size(22.dp), color = YMColors.accent, strokeWidth = 2.dp)
                        }
                    }
                } else {
                    val hot = detail?.hotSongs.orEmpty()
                    if (hot.isNotEmpty()) {
                        item("hot_hdr") {
                            Text("热门歌曲", fontSize = 17.sp, fontWeight = FontWeight.ExtraBold, color = YMColors.fg, modifier = Modifier.padding(horizontal = metrics.pagePadding))
                        }
                        itemsIndexed(hot.take(20), key = { _, t -> t.id }) { idx, t ->
                            Box(Modifier.padding(horizontal = metrics.pagePadding)) {
                                TrackRowItem(rank = idx + 1, track = t, onClick = { player.play(t, hot) })
                            }
                        }
                    }
                    val albums = detail?.albums.orEmpty()
                    if (albums.isNotEmpty()) {
                        item("alb_hdr") {
                            Text("专辑作品", fontSize = 17.sp, fontWeight = FontWeight.ExtraBold, color = YMColors.fg, modifier = Modifier.padding(horizontal = metrics.pagePadding))
                        }
                        itemsIndexed(albums.chunked(2), key = { i, _ -> "alb-row-$i" }) { _, row ->
                            Row(Modifier.fillMaxWidth().padding(horizontal = metrics.pagePadding), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                row.forEach { al ->
                                    Column(
                                        Modifier.weight(1f).clickable {
                                            go(MusicRoutes.album(al.name, al.id, al.artist, al.artistId, al.sourceId, al.coverURL))
                                        },
                                        verticalArrangement = Arrangement.spacedBy(5.dp),
                                    ) {
                                        YMCoverImage(al.coverURL, Modifier.fillMaxWidth().aspectRatio(1f), corner = 14.dp)
                                        Text(al.name, fontSize = 13.5.sp, fontWeight = FontWeight.Bold, color = YMColors.fg, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text(listOfNotNull(al.yearText, al.trackCount.takeIf { it > 0 }?.let { "${it}首" }).joinToString(" · "), fontSize = 11.5.sp, color = YMColors.secondary)
                                    }
                                }
                                if (row.size == 1) Spacer(Modifier.weight(1f))
                            }
                        }
                    }
                }
            }
        }
    }
}

// ── 4. Album Detail Screen (专辑详情) ───────────────────────────────────────────────────────────────

@Composable
fun MusicAlbumDetailScreen(
    name: String,
    albumId: String?,
    artist: String,
    artistId: String?,
    sourceId: String,
    coverHint: String,
    onBack: () -> Unit,
) {
    val player = IdjApp.instance.musicPlayer
    val store = IdjApp.instance.musicStore
    val go = LocalNavigate.current
    val metrics = LocalLayoutMetrics.current
    val scope = rememberCoroutineScope()

    var detail by remember { mutableStateOf<MusicAlbumDetail?>(null) }
    var loading by remember { mutableStateOf(true) }
    var toast by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(name, albumId, artist, sourceId) {
        loading = true
        detail = MusicProviderHub.fetchAlbumDetail(name, albumId, artist, artistId, sourceId, coverHint)
        loading = false
    }

    val bottomPad = if (player.shouldShowGlobalMiniBar) 96.dp else 32.dp

    Box(Modifier.fillMaxSize().background(YMColors.base)) {
        Column(Modifier.fillMaxSize().statusBarsPadding()) {
            MusicSecondaryTopBar(title = detail?.name ?: name, onBack = onBack)
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = metrics.pagePadding, end = metrics.pagePadding, top = 8.dp, bottom = bottomPad),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item("header") {
                    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        YMCoverImage(detail?.coverURL?.ifBlank { coverHint } ?: coverHint, Modifier.size(216.dp), corner = 20.dp)
                        Text(detail?.name ?: name, fontSize = 21.sp, fontWeight = FontWeight.Black, color = YMColors.fg, textAlign = TextAlign.Center)
                        Row(
                            Modifier.clickable {
                                val aName = detail?.artist ?: artist
                                val aId = detail?.artistId ?: artistId
                                go(MusicRoutes.artist(aName, aId, sourceId, detail?.coverURL ?: coverHint))
                            },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(detail?.artist ?: artist, fontSize = 14.5.sp, fontWeight = FontWeight.Bold, color = YMColors.accent)
                            Icon(Icons.Filled.ChevronRight, null, tint = YMColors.accent, modifier = Modifier.size(16.dp))
                        }
                        val meta = listOfNotNull(detail?.releaseDate, detail?.company, detail?.tracks?.size?.let { "${it} 首歌曲" }).joinToString(" · ")
                        if (meta.isNotBlank()) Text(meta, fontSize = 12.sp, color = YMColors.secondary)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Box(
                                Modifier
                                    .weight(1f)
                                    .height(44.dp)
                                    .clip(CircleShape)
                                    .background(if (YMColors.dark) Color.White else Color.Black)
                                    .clickable(enabled = !detail?.tracks.isNullOrEmpty()) {
                                        val list = detail?.tracks.orEmpty()
                                        list.firstOrNull()?.let { player.play(it, list) }
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Text("播放专辑", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = if (YMColors.dark) Color.Black else Color.White)
                            }
                            Box(
                                Modifier
                                    .height(44.dp)
                                    .clip(CircleShape)
                                    .background(YMColors.fill)
                                    .clickable(enabled = !detail?.tracks.isNullOrEmpty()) {
                                        val d = detail ?: return@clickable
                                        val (added, _) = store.cloneChartAsPlaylist(d.name, d.tracks)
                                        toast = "已收进歌单（$added 首）"
                                        scope.launch { delay(2000); toast = null }
                                    }
                                    .padding(horizontal = 18.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text("收进歌单", fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, color = YMColors.fg)
                            }
                        }
                    }
                }

                if (loading) {
                    item("loading") {
                        Box(Modifier.fillMaxWidth().padding(vertical = 36.dp), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(Modifier.size(22.dp), color = YMColors.accent, strokeWidth = 2.dp)
                        }
                    }
                } else {
                    val tracks = detail?.tracks.orEmpty()
                    itemsIndexed(tracks, key = { _, t -> t.id }) { idx, t ->
                        TrackRowItem(rank = idx + 1, track = t, onClick = { player.play(t, tracks) })
                    }
                    detail?.description?.takeIf { it.isNotBlank() }?.let { desc ->
                        item("desc") {
                            YMDashedCard(Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text("专辑介绍", fontSize = 13.5.sp, fontWeight = FontWeight.Bold, color = YMColors.fg)
                                    Text(desc, fontSize = 12.5.sp, color = YMColors.secondary, lineHeight = 18.sp)
                                }
                            }
                        }
                    }
                }
            }
        }
        toast?.let { msg ->
            Text(
                msg,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (YMColors.dark) Color.Black else Color.White,
                modifier = Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = 56.dp).clip(CircleShape).background(if (YMColors.dark) YMColors.Lime else Color.Black).padding(horizontal = 14.dp, vertical = 8.dp),
            )
        }
    }
}

// ── 5. Pushable Chart / Playlist Detail Screen (Keeps Global Mini Bar Visible!) ─────────────────────

@Composable
fun MusicTrackListScreen(
    title: String,
    subtitle: String,
    tracks: List<MusicTrack>,
    canClone: Boolean,
    remoteSource: MusicSourceKind? = null,
    remotePlaylistId: String? = null,
    remotePluginId: String? = null,
    playlistId: String? = null,
    onBack: () -> Unit,
) {
    val player = IdjApp.instance.musicPlayer
    val store = IdjApp.instance.musicStore
    val metrics = LocalLayoutMetrics.current
    val scope = rememberCoroutineScope()
    var loadedTracks by remember(playlistId, remotePlaylistId) { mutableStateOf<List<MusicTrack>>(emptyList()) }
    var loadingRemote by remember(playlistId, remotePlaylistId) { mutableStateOf(false) }
    var toast by remember { mutableStateOf<String?>(null) }
    val displayTracks = loadedTracks.ifEmpty { tracks }
    val bottomPad = if (player.shouldShowGlobalMiniBar) 96.dp else 32.dp

    LaunchedEffect(remoteSource, remotePlaylistId, remotePluginId) {
        if ((remoteSource != null || !remotePluginId.isNullOrBlank()) && !remotePlaylistId.isNullOrBlank() && displayTracks.isEmpty()) {
            loadingRemote = true
            val fetched = MusicProviderHub.fetchRemotePlaylistTracks(remoteSource ?: MusicSourceKind.PLUGIN, remotePlaylistId, null, remotePluginId)
            if (fetched.isNotEmpty()) {
                loadedTracks = fetched
                if (playlistId != null && playlistId.startsWith("cloud:")) {
                    store.updateCloudPlaylistTracks(playlistId, fetched)
                }
            }
            loadingRemote = false
        }
    }

    Box(Modifier.fillMaxSize().background(YMColors.base)) {
        Column(Modifier.fillMaxSize().statusBarsPadding()) {
            MusicSecondaryTopBar(title = title, onBack = onBack)
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = metrics.pagePadding, end = metrics.pagePadding, top = 8.dp, bottom = bottomPad),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item("actions") {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(subtitle, fontSize = 12.sp, color = YMColors.secondary)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Box(
                                Modifier
                                    .weight(1f)
                                    .height(44.dp)
                                    .clip(CircleShape)
                                    .background(if (YMColors.dark) Color.White else Color.Black)
                                    .clickable(enabled = displayTracks.isNotEmpty()) {
                                        displayTracks.firstOrNull()?.let { player.play(it, displayTracks) }
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Text("全部播放（${displayTracks.size} 首）", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = if (YMColors.dark) Color.Black else Color.White)
                            }
                            if (canClone) {
                                Box(
                                    Modifier
                                        .height(44.dp)
                                        .clip(CircleShape)
                                        .background(YMColors.fill)
                                        .clickable(enabled = displayTracks.isNotEmpty()) {
                                            val (added, skipped) = store.cloneChartAsPlaylist(title, displayTracks)
                                            toast = "已克隆到本地歌单：$added 首" + if (skipped > 0) "（跳过 $skipped 重复）" else ""
                                            scope.launch { delay(2200); toast = null }
                                        }
                                        .padding(horizontal = 16.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text("克隆歌单", fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, color = YMColors.fg)
                                }
                            }
                        }
                    }
                }
                if (loadingRemote && displayTracks.isEmpty()) {
                    item("loading_remote") {
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = 36.dp),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CircularProgressIndicator(Modifier.size(20.dp), color = YMColors.accent, strokeWidth = 2.dp)
                            Spacer(Modifier.width(10.dp))
                            Text("正在直连拉取歌单曲目…", fontSize = 13.sp, color = YMColors.secondary)
                        }
                    }
                } else {
                    itemsIndexed(displayTracks, key = { _, t -> t.id }) { idx, t ->
                        TrackRowItem(rank = idx + 1, track = t, onClick = { player.play(t, displayTracks) })
                    }
                }
            }
        }
        toast?.let { msg ->
            Text(
                msg,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (YMColors.dark) Color.Black else Color.White,
                modifier = Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = 56.dp).clip(CircleShape).background(if (YMColors.dark) YMColors.Lime else Color.Black).padding(horizontal = 14.dp, vertical = 8.dp),
            )
        }
    }
}

@Composable
internal fun MusicSecondaryTopBar(title: String, onBack: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onBack) {
            Icon(Icons.Filled.ChevronLeft, "返回", tint = YMColors.fg, modifier = Modifier.size(28.dp))
        }
        Text(title, fontSize = 18.sp, fontWeight = FontWeight.ExtraBold, color = YMColors.fg, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
internal fun MusicAddNASDialog(onDismiss: () -> Unit, onSave: (MusicNASConfig) -> Unit) {
    val kinds = listOf(MusicSourceKind.NAVIDROME, MusicSourceKind.EMBY, MusicSourceKind.FNOS)
    var kind by remember { mutableStateOf(MusicSourceKind.NAVIDROME) }
    var name by remember { mutableStateOf("我的 NAS 音乐") }
    var url by remember { mutableStateOf("") }
    var user by remember { mutableStateOf("") }
    var pass by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = YMColors.card,
        title = { Text("直连个人音乐 NAS", color = YMColors.fg) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    kinds.forEach { k ->
                        val on = k == kind
                        Box(
                            Modifier
                                .clip(CircleShape)
                                .background(if (on) YMColors.Lime else YMColors.fill)
                                .clickable { kind = k }
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                        ) {
                            Text(k.label, fontSize = 12.sp, fontWeight = FontWeight.Bold, color = if (on) Color.Black else YMColors.secondary)
                        }
                    }
                }
                OutlinedTextField(name, { name = it }, label = { Text("显示名称") }, singleLine = true)
                OutlinedTextField(url, { url = it }, label = { Text("服务器地址 (https://...)") }, singleLine = true)
                OutlinedTextField(user, { user = it }, label = { Text("用户名") }, singleLine = true)
                OutlinedTextField(pass, { pass = it }, label = { Text("密码 / API Token") }, singleLine = true)
            }
        },
        confirmButton = {
            TextButton(
                enabled = url.isNotBlank(),
                onClick = {
                    onSave(
                        MusicNASConfig(
                            id = "nas-${System.currentTimeMillis()}",
                            kindId = kind.id,
                            name = name.ifBlank { kind.label },
                            serverURL = url.trim(),
                            username = user.trim(),
                            passwordOrToken = pass.trim(),
                        ),
                    )
                },
            ) { Text("连接并保存", color = YMColors.accent, fontWeight = FontWeight.Bold) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消", color = YMColors.secondary) } },
    )
}

// ── 6. Dedicated Daily Recommendations Screen (每日推荐详情页) ──────────────────────────────────────

@Composable
fun MusicDailyRecScreen(onBack: () -> Unit) {
    val player = IdjApp.instance.musicPlayer
    val store = IdjApp.instance.musicStore
    val metrics = LocalLayoutMetrics.current
    val scope = rememberCoroutineScope()

    var tracks by remember {
        mutableStateOf(MusicProviderHub.cachedDailyTracks(30))
    }
    var isPersonalized by remember { mutableStateOf(false) }
    var subtitle by remember { mutableStateOf("正在拉取今日专属推荐…") }
    var loading by remember { mutableStateOf(tracks.isEmpty()) }
    var toast by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        loading = true
        val res = MusicProviderHub.fetchDailyRecommendations(store.enabledOnlineSources, store.cookieMap(), force = false)
        if (res.tracks.isNotEmpty()) {
            tracks = res.tracks
            isPersonalized = res.isPersonalized
            subtitle = res.subtitle
        } else if (tracks.isNotEmpty()) {
            subtitle = "多源今日混排精选 · 共 ${tracks.size} 首"
        }
        loading = false
    }

    val cal = remember { java.util.Calendar.getInstance() }
    val month = cal.get(java.util.Calendar.MONTH) + 1
    val day = String.format(java.util.Locale.US, "%02d", cal.get(java.util.Calendar.DAY_OF_MONTH))
    val wkNames = arrayOf("", "周日", "周一", "周二", "周三", "周四", "周五", "周六")
    val wk = wkNames[cal.get(java.util.Calendar.DAY_OF_WEEK)]
    val bottomPad = if (player.shouldShowGlobalMiniBar) 96.dp else 32.dp

    Box(Modifier.fillMaxSize().background(YMColors.base)) {
        Column(Modifier.fillMaxSize().statusBarsPadding()) {
            MusicSecondaryTopBar(title = "每日推荐", onBack = onBack)
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = metrics.pagePadding, end = metrics.pagePadding, top = 8.dp, bottom = bottomPad),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item("banner") {
                    YMDashedCard(Modifier.fillMaxWidth()) {
                        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                            Column(
                                Modifier
                                    .size(68.dp, 78.dp)
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(YMColors.fill)
                                    .border(1.dp, YMColors.accent.copy(alpha = 0.35f), RoundedCornerShape(14.dp)),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center,
                            ) {
                                Text("${month}月", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = YMColors.accent)
                                Text(day, fontSize = 30.sp, fontWeight = FontWeight.Black, color = YMColors.fg)
                                Text(wk, fontSize = 10.sp, color = YMColors.secondary)
                            }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text("每日推荐", fontSize = 20.sp, fontWeight = FontWeight.ExtraBold, color = YMColors.fg)
                                    if (isPersonalized) YMQualityPill("私人日推", isLossless = true)
                                }
                                Text(subtitle, fontSize = 12.5.sp, color = YMColors.secondary)
                                Text("点任意单曲播放，右侧 ··· 可看歌手与专辑", fontSize = 11.sp, color = YMColors.tertiary)
                            }
                        }
                    }
                }
                item("actions") {
                    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Box(
                            Modifier
                                .weight(1f)
                                .height(44.dp)
                                .clip(CircleShape)
                                .background(if (YMColors.dark) Color.White else Color.Black)
                                .clickable(enabled = tracks.isNotEmpty()) {
                                    tracks.firstOrNull()?.let { player.play(it, tracks) }
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text("全部播放", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = if (YMColors.dark) Color.Black else Color.White)
                        }
                        Box(
                            Modifier
                                .height(44.dp)
                                .clip(CircleShape)
                                .background(YMColors.fill)
                                .clickable(enabled = tracks.isNotEmpty()) {
                                    tracks = tracks.shuffled()
                                    toast = "已重排今日推荐顺序"
                                    scope.launch { delay(2000); toast = null }
                                }
                                .padding(horizontal = 14.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text("换一批", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = YMColors.fg)
                        }
                        Box(
                            Modifier
                                .height(44.dp)
                                .clip(CircleShape)
                                .background(YMColors.fill)
                                .clickable(enabled = tracks.isNotEmpty()) {
                                    val (added, _) = store.cloneChartAsPlaylist("每日推荐 $month/$day", tracks)
                                    toast = "已存为歌单：导入 $added 首"
                                    scope.launch { delay(2000); toast = null }
                                }
                                .padding(horizontal = 14.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text("存歌单", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = YMColors.accent)
                        }
                    }
                }
                if (loading && tracks.isEmpty()) {
                    item("loading") {
                        Box(Modifier.fillMaxWidth().padding(vertical = 48.dp), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(Modifier.size(22.dp), color = YMColors.accent, strokeWidth = 2.dp)
                        }
                    }
                } else {
                    itemsIndexed(tracks, key = { _, t -> "daily-${t.id}" }) { idx, track ->
                        TrackRowItem(rank = idx + 1, track = track, onClick = { player.play(track, tracks) })
                    }
                }
            }
        }
        toast?.let { msg ->
            Text(
                msg,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (YMColors.dark) Color.Black else Color.White,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(top = 56.dp)
                    .clip(CircleShape)
                    .background(if (YMColors.dark) YMColors.Lime else Color.Black)
                    .padding(horizontal = 14.dp, vertical = 8.dp),
            )
        }
    }
}
