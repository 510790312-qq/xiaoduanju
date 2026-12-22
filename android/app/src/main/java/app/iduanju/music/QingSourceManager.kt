package app.iduanju.music

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import app.iduanju.IdjApp
import app.iduanju.ui.components.gradientBorderBrush
import app.iduanju.ui.components.gradientFieldBorder
import app.iduanju.ui.components.gradientTextFieldColors
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/** 青听音源线路：配置本身无接口地址，searchApi/detailApi 为青听内置适配器名，
 *  本机解析委托同平台音乐插件 / 洛雪脚本，如实标注。 */
data class QingLine(
    val id: String, val name: String, val platform: String,
    val searchApi: String = "", val detailApi: String = "",
    val levels: List<String> = emptyList(), val enabled: Boolean = true,
) {
    val platformLabel: String get() = when (platform) {
        "kw" -> "酷我"; "kg" -> "酷狗"; "wy" -> "网易云"; "tx" -> "QQ音乐"
        "qs" -> "汽水音乐"; "bili" -> "哔哩哔哩"; "mg" -> "咪咕"; else -> platform
    }
    val kind: MusicSourceKind? get() = when (platform) {
        "wy" -> MusicSourceKind.NETEASE; "tx" -> MusicSourceKind.QQ
        "kg" -> MusicSourceKind.KUGOU; "qs" -> MusicSourceKind.QISHUI; else -> null
    }
}

enum class QingLineStatus { OK, BAD, UNCHECKED }

class QingSourceStore private constructor(ctx: Context) {
    private val appCtx = ctx.applicationContext
    private val sp = appCtx.getSharedPreferences("idj_qing_source", Context.MODE_PRIVATE)
    private val file = File(appCtx.filesDir, "qing_lines.json")
    private val gson = Gson()

    var lines by mutableStateOf(loadLines()); private set
    var cardEnabled by mutableStateOf(sp.getBoolean("card_enabled", true)); private set
    var autoCheck by mutableStateOf(sp.getBoolean("auto_check", true)); private set
    var checkIntervalHours by mutableIntStateOf(sp.getInt("check_hours", 24)); private set
    var lastCheckAt by mutableLongStateOf(sp.getLong("last_check", 0L)); private set
    /** 平台 -> 首选线路 id；缺省/空 = 自动（按已安装顺序）。 */
    var routing by mutableStateOf(loadRouting()); private set
    var statuses by mutableStateOf<Map<String, Pair<QingLineStatus, String>>>(emptyMap()); private set
    var checking by mutableStateOf(false); private set

    private fun loadLines(): List<QingLine> {
        val saved = runCatching {
            if (!file.isFile) null else gson.fromJson<List<QingLine>>(
                file.readText(), object : TypeToken<List<QingLine>>() {}.type)
        }.getOrNull()
        return if (saved.isNullOrEmpty()) builtinLines() else saved
    }
    private fun loadRouting(): Map<String, String> = runCatching {
        gson.fromJson<Map<String, String>>(sp.getString("routing", "{}"),
            object : TypeToken<Map<String, String>>() {}.type) ?: emptyMap()
    }.getOrDefault(emptyMap())

    private fun persist() { runCatching { file.writeText(gson.toJson(lines)) } }
    fun updateCardEnabled(on: Boolean) { cardEnabled = on; sp.edit().putBoolean("card_enabled", on).apply() }
    fun setLineEnabled(id: String, on: Boolean) {
        lines = lines.map { if (it.id == id) it.copy(enabled = on) else it }; persist()
    }
    fun move(from: Int, to: Int) {
        if (from !in lines.indices || to !in lines.indices || from == to) return
        val next = lines.toMutableList(); next.add(to, next.removeAt(from)); lines = next; persist()
    }
    fun setRouting(platform: String, lineId: String?) {
        routing = if (lineId.isNullOrBlank()) routing - platform else routing + (platform to lineId)
        sp.edit().putString("routing", gson.toJson(routing)).apply()
    }
    fun updateAutoCheck(on: Boolean) { autoCheck = on; sp.edit().putBoolean("auto_check", on).apply() }
    fun setInterval(hours: Int) { checkIntervalHours = hours; sp.edit().putInt("check_hours", hours).apply() }

    /** 启用且卡片开关开的线路，按播放路由排序（首选置前，其余按已安装顺序）。 */
    fun activeLines(): List<QingLine> {
        if (!cardEnabled) return emptyList()
        val enabled = lines.filter { it.enabled }
        return enabled.sortedBy { if (routing[it.platform] == it.id) 0 else 1 }
    }

    /** 搜索线路行展示的青听线路：青听排前常显，不因卡片开关/启停状态异常而消失；
     *  有启用线路时只显启用，无启用/无保存时回退全部/内置 7 条。 */
    fun searchLines(): List<QingLine> {
        val all = lines.ifEmpty { builtinLines() }
        val enabled = all.filter { it.enabled }
        return enabled.ifEmpty { all }
    }

    /** 线路委托可用性：同平台插件或声明该平台的洛雪脚本存在才可解析。 */
    fun delegateReason(line: QingLine): String? {
        val ia = IdjApp.instance
        val hasPlugin = line.kind?.let { k ->
            ia.plugins.musicPluginsAll().any { MusicSourceKind.fromPluginId(it.id) == k }
        } ?: false
        if (hasPlugin) return null
        val lxKey = if (line.platform == "bili") null else line.platform
        val hasLx = lxKey != null && ia.lxMusicStore.sources.any { it.sources.containsKey(lxKey) }
        if (hasLx) return null
        return "无${line.platformLabel}插件/洛雪源委托（青听配置无接口地址）"
    }

    suspend fun checkLines() {
        if (checking) return
        checking = true
        try {
            val next = withContext(Dispatchers.IO) {
                lines.associate { line ->
                    val reason = delegateReason(line)
                    line.id to if (reason == null) QingLineStatus.OK to "委托可用"
                        else QingLineStatus.BAD to reason
                }
            }
            statuses = next
            lastCheckAt = System.currentTimeMillis()
            sp.edit().putLong("last_check", lastCheckAt).apply()
        } finally { checking = false }
    }

    fun maybeAutoCheck(scope: kotlinx.coroutines.CoroutineScope) {
        if (!autoCheck) return
        val due = System.currentTimeMillis() - lastCheckAt >= checkIntervalHours * 3_600_000L
        if (due) scope.launch { checkLines() }
    }

    /** 导入青听配置（music.json 的 lines[]）；返回导入条数。 */
    fun importQingConfig(raw: String): Int {
        val parsed = parseQingConfig(raw)
        require(parsed.isNotEmpty()) { "未识别到青听线路（lines 为空）" }
        val byId = lines.associateBy { it.id }
        lines = parsed.map { p -> byId[p.id]?.let { p.copy(enabled = it.enabled) } ?: p }
        persist()
        return parsed.size
    }

    companion object {
        @Volatile private var inst: QingSourceStore? = null
        fun get(ctx: Context): QingSourceStore =
            inst ?: synchronized(this) { inst ?: QingSourceStore(ctx).also { inst = it } }

        fun builtinLines(): List<QingLine> = listOf(
            QingLine("xiaowo", "小窝源", "kw", "kw", "kw", listOf("128k", "320k", "flac")),
            QingLine("xiaogou", "小狗源", "kg", "kg", "kg", listOf("128k", "320k", "flac")),
            QingLine("xiaoyun", "小云源", "wy", "wy", "wy", listOf("128k", "320k", "flac", "hires")),
            QingLine("xiaoq", "小Q源", "tx", "tx", "tx", listOf("128k", "320k", "flac")),
            QingLine("qishui", "汽水源", "qs", "qs", "qs", listOf("128k", "320k")),
            QingLine("bili", "哔哩哔哩", "bili", "bili", "bili", listOf("128k", "320k")),
            QingLine("xiaofen", "小粉源", "mg", "mg", "mg", listOf("128k", "320k", "flac")),
        )

        /** 解析青听 music.json：容忍头部注释，取首个含 lines 的 JSON 对象。 */
        fun parseQingConfig(raw: String): List<QingLine> {
            val start = raw.indexOf('{'); if (start < 0) return emptyList()
            val obj = runCatching { JSONObject(raw.substring(start)) }.getOrNull() ?: return emptyList()
            val arr: JSONArray = obj.optJSONArray("lines") ?: return emptyList()
            val out = mutableListOf<QingLine>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val search = o.optString("searchApi"); val detail = o.optString("detailApi")
                val platform = platformOf(search.ifBlank { detail }, o.optString("name"))
                val levels = o.optJSONArray("levels")?.let { a ->
                    (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() }
                } ?: emptyList()
                out += QingLine(
                    id = o.optString("id").ifBlank { "qing-$i" },
                    name = o.optString("name").ifBlank { "青听线路${i + 1}" },
                    platform = platform, searchApi = search, detailApi = detail,
                    levels = levels, enabled = o.optBoolean("enabled", true),
                )
            }
            return out
        }

        fun platformOf(api: String, name: String): String {
            val a = api.lowercase()
            return when {
                a.contains("kw") || a.contains("kuwo") || name.contains("小窝") -> "kw"
                a.contains("kg") || a.contains("kugou") || name.contains("小狗") -> "kg"
                a.contains("wy") || a.contains("netease") || a.contains("163") || name.contains("小云") -> "wy"
                a.contains("tx") || a.contains("qq") || name.contains("小Q") -> "tx"
                a.contains("qs") || a.contains("qishui") || a.contains("luna") || name.contains("汽水") -> "qs"
                a.contains("bili") || name.contains("哔哩") -> "bili"
                a.contains("mg") || a.contains("migu") || name.contains("小粉") -> "mg"
                else -> a.ifBlank { "wy" }
            }
        }

        /** 导入内容类型识别：qing / lx / musicfree / unknown。 */
        fun detectImportKind(raw: String): String {
            val t = raw.trim()
            return when {
                parseQingConfig(t).isNotEmpty() -> "qing"
                t.contains("lx.on") || t.contains("EVENT_NAMES") || t.contains("@name") -> "lx"
                t.contains("\"plugins\"") || t.contains("pluginID") || t.contains("MusicFree") -> "musicfree"
                t.startsWith("[") && t.contains("http") -> "musicfree"
                else -> "unknown"
            }
        }
    }
}

private val qingHttp = OkHttpClient.Builder()
    .connectTimeout(10, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).build()

suspend fun fetchImportText(url: String): String = withContext(Dispatchers.IO) {
    qingHttp.newCall(Request.Builder().url(url.trim())
        .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/126.0 Mobile Safari/537.36")
        .build()).execute().use { resp ->
        if (!resp.isSuccessful) error("下载失败（HTTP ${resp.code}）")
        resp.body?.string().orEmpty()
    }
}

/** 音源管理（青听式）：播放路由 / 导入 / 已安装青听音源卡片 / 线路详情 / 功能说明。 */
@Composable
fun QingSourceManagerSection(notify: (String) -> Unit) {
    val ctx = LocalContext.current
    val store = remember { QingSourceStore.get(ctx) }
    val scope = rememberCoroutineScope()
    var showLines by remember { mutableStateOf(false) }
    var showRouting by remember { mutableStateOf(false) }
    var showImport by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { store.maybeAutoCheck(scope) }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("音源管理", fontSize = 16.sp, fontWeight = FontWeight.ExtraBold, color = YMColors.fg)
                Text("青听音源内置已安装 · 优先播放", fontSize = 11.5.sp, color = YMColors.secondary)
            }
            IconButton(onClick = { showSettings = true }) {
                Icon(Icons.Filled.Settings, "更新检测设置", tint = YMColors.secondary)
            }
        }
        // 播放路由
        QingCard {
            Row(Modifier.fillMaxWidth().clickable { showRouting = true }.padding(14.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("播放路由", fontSize = 14.5.sp, fontWeight = FontWeight.Bold, color = YMColors.fg)
                    Text("线路首选音源 · 默认自动（按已安装顺序）", fontSize = 11.5.sp, color = YMColors.secondary)
                }
                Text(if (store.routing.isEmpty()) "自动" else "已指定 ${store.routing.size} 个平台",
                    fontSize = 12.sp, color = YMColors.accent)
                Icon(Icons.Filled.ChevronRight, null, tint = YMColors.tertiary)
            }
        }
        // 导入
        QingCard {
            Row(Modifier.fillMaxWidth().clickable { showImport = true }.padding(14.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("导入音源配置", fontSize = 14.5.sp, fontWeight = FontWeight.Bold, color = YMColors.fg)
                    Text("网络 / 本地文件，自动识别青听 · 洛雪 · MusicFree", fontSize = 11.5.sp, color = YMColors.secondary)
                }
                Icon(Icons.Filled.ChevronRight, null, tint = YMColors.tertiary)
            }
        }
        // 已安装青听音源卡片
        Text("已安装音源", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = YMColors.secondary)
        QingCard {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(40.dp).clip(RoundedCornerShape(10.dp)).background(YMColors.accent.copy(alpha = 0.18f)),
                        contentAlignment = Alignment.Center) {
                        Icon(Icons.Filled.LibraryMusic, null, tint = YMColors.accent)
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("青听音源", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = YMColors.fg)
                            YMQualityPill("优先播放源", isLossless = true)
                        }
                        val enabledCount = store.lines.count { it.enabled }
                        Text(
                            if (store.cardEnabled) "运行中 · 1.1 · $enabledCount/${store.lines.size} 个启用"
                            else "已停用 · $enabledCount/${store.lines.size} 个启用",
                            fontSize = 11.5.sp, color = YMColors.secondary)
                    }
                    Switch(checked = store.cardEnabled, onCheckedChange = { store.updateCardEnabled(it) },
                        colors = SwitchDefaults.colors(checkedThumbColor = Color.White, checkedTrackColor = YMColors.accent))
                }
                Text(store.lines.joinToString(" · ") { it.name },
                    fontSize = 11.5.sp, color = YMColors.tertiary, maxLines = 2)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(onClick = { showLines = true }, modifier = Modifier.weight(1f)) {
                        Text("线路详情", color = YMColors.accent, fontSize = 13.sp)
                    }
                    OutlinedButton(onClick = { scope.launch { store.checkLines(); notify("线路检测完成") } },
                        modifier = Modifier.weight(1f), enabled = !store.checking) {
                        Text(if (store.checking) "检测中…" else "检测线路", color = YMColors.accent, fontSize = 13.sp)
                    }
                }
            }
        }
        // 功能说明
        QingCard {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("功能说明", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = YMColors.fg)
                listOf(
                    "播放路由：为各平台指定首选线路，默认自动按已安装顺序优先直解即播。",
                    "音源导入：网络链接或本地文件，自动识别青听 / 洛雪 / MusicFree 配置。",
                    "排序与启停：线路详情里逐条开关，长按拖动排序，顺序即优先顺序。",
                    "线路检测：绿正常、红异常（附原因）、灰未检测。青听配置无接口地址，线路委托同平台插件/洛雪源解析。",
                ).forEach { Text(it, fontSize = 11.5.sp, color = YMColors.secondary, lineHeight = 16.sp) }
            }
        }
    }

    if (showLines) QingLinesDialog(store, onDismiss = { showLines = false }, notify)
    if (showRouting) QingRoutingDialog(store, onDismiss = { showRouting = false })
    if (showImport) QingImportDialog(store, onDismiss = { showImport = false }, notify)
    if (showSettings) QingUpdateSettingsDialog(store, onDismiss = { showSettings = false }, notify)
}

@Composable
private fun QingCard(content: @Composable () -> Unit) {
    Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(YMColors.card)
        .border(0.5.dp, gradientBorderBrush(YMColors.border), RoundedCornerShape(14.dp))) { content() }
}

@Composable
private fun QingLinesDialog(store: QingSourceStore, onDismiss: () -> Unit, notify: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    var dragIndex by remember { mutableIntStateOf(-1) }
    var dragOffset by remember { mutableFloatStateOf(0f) }
    AlertDialog(onDismissRequest = onDismiss, containerColor = YMColors.card,
        title = { Text("青听线路详情", color = YMColors.fg, fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("长按拖动排序 · 逐条启停", fontSize = 11.5.sp, color = YMColors.secondary)
                store.lines.forEachIndexed { idx, line ->
                    val (status, reason) = store.statuses[line.id] ?: (QingLineStatus.UNCHECKED to "未检测")
                    val dot = when (status) {
                        QingLineStatus.OK -> Color(0xFF2ECC71)
                        QingLineStatus.BAD -> Color(0xFFE74C3C)
                        QingLineStatus.UNCHECKED -> Color(0xFF9E9E9E)
                    }
                    Row(
                        Modifier.fillMaxWidth()
                            .zIndex(if (idx == dragIndex) 1f else 0f)
                            .offset { IntOffset(0, if (idx == dragIndex) dragOffset.roundToInt() else 0) }
                            .clip(RoundedCornerShape(10.dp)).background(YMColors.fill)
                            .pointerInput(line.id, store.lines.size) {
                                val rowH = 64.dp.toPx()
                                detectDragGesturesAfterLongPress(
                                    onDragStart = { dragIndex = idx; dragOffset = 0f },
                                    onDragEnd = { dragIndex = -1; dragOffset = 0f },
                                    onDragCancel = { dragIndex = -1; dragOffset = 0f },
                                ) { change, drag ->
                                    change.consume()
                                    dragOffset += drag.y
                                    val cur = store.lines.indexOfFirst { it.id == line.id }
                                    val target = (cur + (dragOffset / rowH).roundToInt())
                                        .coerceIn(0, store.lines.lastIndex)
                                    if (target != cur) {
                                        store.move(cur, target)
                                        dragIndex = target
                                        dragOffset -= (target - cur) * rowH
                                    }
                                }
                            }
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(Modifier.size(9.dp).clip(CircleShape).background(dot))
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text("${line.name} · ${line.platformLabel}", fontSize = 13.5.sp,
                                fontWeight = FontWeight.SemiBold, color = YMColors.fg)
                            Text(reason, fontSize = 11.sp, color = YMColors.secondary, maxLines = 1)
                        }
                        Icon(Icons.Filled.DragHandle, null, tint = YMColors.tertiary, modifier = Modifier.size(18.dp))
                        Switch(checked = line.enabled, onCheckedChange = { store.setLineEnabled(line.id, it) },
                            colors = SwitchDefaults.colors(checkedThumbColor = Color.White, checkedTrackColor = YMColors.accent))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { scope.launch { store.checkLines(); notify("线路检测完成") } },
                enabled = !store.checking) {
                Text(if (store.checking) "检测中…" else "检测全部", color = YMColors.accent, fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("关闭", color = YMColors.secondary) } })
}

@Composable
private fun QingRoutingDialog(store: QingSourceStore, onDismiss: () -> Unit) {
    val platforms = store.lines.map { it.platform to it.platformLabel }.distinct()
    AlertDialog(onDismissRequest = onDismiss, containerColor = YMColors.card,
        title = { Text("播放路由", color = YMColors.fg, fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("为各平台指定首选线路；自动 = 按已安装顺序。", fontSize = 11.5.sp, color = YMColors.secondary)
                platforms.forEach { (platform, label) ->
                    var expanded by remember(platform) { mutableStateOf(false) }
                    val current = store.lines.firstOrNull { it.id == store.routing[platform] }
                    Box {
                        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(YMColors.fill)
                            .clickable { expanded = true }.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(label, fontSize = 13.5.sp, color = YMColors.fg, modifier = Modifier.weight(1f))
                            Text(current?.name ?: "自动", fontSize = 13.sp, color = YMColors.accent)
                            Icon(Icons.Filled.ArrowDropDown, null, tint = YMColors.tertiary)
                        }
                        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                            DropdownMenuItem(text = { Text("自动（按已安装顺序）") },
                                onClick = { store.setRouting(platform, null); expanded = false })
                            store.lines.filter { it.platform == platform }.forEach { line ->
                                DropdownMenuItem(text = { Text(line.name) },
                                    onClick = { store.setRouting(platform, line.id); expanded = false })
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("完成", color = YMColors.accent, fontWeight = FontWeight.Bold) } })
}

@Composable
private fun QingImportDialog(store: QingSourceStore, onDismiss: () -> Unit, notify: (String) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var url by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }

    fun handle(raw: String, sourceUrl: String?) {
        scope.launch {
            busy = true
            try {
                val msg = withContext(Dispatchers.IO) {
                    when (QingSourceStore.detectImportKind(raw)) {
                        "qing" -> "已导入青听音源 ${store.importQingConfig(raw)} 条线路"
                        "lx" -> { IdjApp.instance.lxMusicStore.importScript(raw, sourceURL = sourceUrl)
                            "已识别洛雪音源并导入" }
                        "musicfree" -> {
                            if (sourceUrl != null) IdjApp.instance.musicFreeStore.importFromURL(sourceUrl)
                            else IdjApp.instance.musicFreeStore.importScript(raw)
                            "已识别 MusicFree 并导入" }
                        else -> error("无法识别的音源配置（支持青听 / 洛雪 / MusicFree）")
                    }
                }
                notify(msg); onDismiss()
            } catch (e: Exception) {
                notify(e.message ?: "导入失败")
            } finally { busy = false }
        }
    }
    val picker = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            val text = withContext(Dispatchers.IO) {
                runCatching { ctx.contentResolver.openInputStream(uri)?.bufferedReader()?.readText() }.getOrNull()
            }
            if (text.isNullOrBlank()) notify("文件读取失败") else handle(text, null)
        }
    }
    AlertDialog(onDismissRequest = onDismiss, containerColor = YMColors.card,
        title = { Text("导入音源配置", color = YMColors.fg, fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(url, { url = it }, placeholder = { Text("网络链接（music.json / .js）") },
                    singleLine = true, modifier = Modifier.fillMaxWidth().gradientFieldBorder(),
                    colors = gradientTextFieldColors())
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(onClick = {
                        if (url.isBlank()) notify("请输入链接") else scope.launch {
                            busy = true
                            try { handle(fetchImportText(url), url.trim()) }
                            catch (e: Exception) { notify(e.message ?: "下载失败"); busy = false }
                        }
                    }, modifier = Modifier.weight(1f), enabled = !busy) {
                        Text(if (busy) "导入中…" else "网络导入", color = YMColors.accent)
                    }
                    OutlinedButton(onClick = { picker.launch(arrayOf("*/*")) },
                        modifier = Modifier.weight(1f), enabled = !busy) {
                        Text("本地文件", color = YMColors.accent)
                    }
                }
                Text("自动识别青听 / 洛雪 / MusicFree 配置。", fontSize = 11.5.sp, color = YMColors.secondary)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消", color = YMColors.secondary) } },
        confirmButton = {})
}

@Composable
private fun QingUpdateSettingsDialog(store: QingSourceStore, onDismiss: () -> Unit, notify: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    AlertDialog(onDismissRequest = onDismiss, containerColor = YMColors.card,
        title = { Text("更新检测设置", color = YMColors.fg, fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("进入音源管理自动检查", fontSize = 13.5.sp, color = YMColors.fg)
                        Text("按间隔检测线路状态", fontSize = 11.5.sp, color = YMColors.secondary)
                    }
                    Switch(checked = store.autoCheck, onCheckedChange = { store.updateAutoCheck(it) },
                        colors = SwitchDefaults.colors(checkedThumbColor = Color.White, checkedTrackColor = YMColors.accent))
                }
                Text("检测间隔", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = YMColors.secondary)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(6 to "6小时", 24 to "每天", 72 to "3天", 168 to "每周").forEach { (h, label) ->
                        FilterChip(selected = store.checkIntervalHours == h,
                            onClick = { store.setInterval(h) }, label = { Text(label, fontSize = 12.sp) })
                    }
                }
                if (store.lastCheckAt > 0) Text(
                    "上次检测：${java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.CHINA).format(java.util.Date(store.lastCheckAt))}",
                    fontSize = 11.5.sp, color = YMColors.tertiary)
            }
        },
        confirmButton = {
            TextButton(onClick = { scope.launch { store.checkLines(); notify("线路检测完成") } },
                enabled = !store.checking) {
                Text(if (store.checking) "检测中…" else "立即检查", color = YMColors.accent, fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("关闭", color = YMColors.secondary) } })
}
