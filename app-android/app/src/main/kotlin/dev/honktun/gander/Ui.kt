package dev.honktun.gander

import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.asAndroidBitmap

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import com.caverock.androidsvg.RenderOptions
import com.caverock.androidsvg.SVG
import android.util.Base64
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.selection.toggleable
import androidx.compose.runtime.State
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.lerp

// ======================= 主题（取自 Honk Box，加深色 / 强调色） =======================

/** 外观偏好：跟随系统 / 浅色 / 深色、强调色、动画档位。值是 snapshot state，改了全局重组。 */
object ThemeState {
    var mode by mutableStateOf("system")      // system | light | dark
    var accent by mutableStateOf("orange")
    var motion by mutableStateOf("full")      // full | lite | off
    var systemDark by mutableStateOf(false)
    val dark get() = mode == "dark" || (mode == "system" && systemDark)

    val ACCENTS = listOf(
        Triple("orange", Color(0xFFFF6B3D), "橘橙"),
        Triple("green", Color(0xFF1FA463), "翠绿"),
        Triple("blue", Color(0xFF3B6FF5), "天蓝"),
        Triple("cyan", Color(0xFF0FA5A0), "青碧"),
        Triple("purple", Color(0xFF7C5CE6), "雾紫"),
        Triple("pink", Color(0xFFE24D93), "樱粉"),
        Triple("gold", Color(0xFFD69A00), "琥珀"),
    )

    fun load() {
        mode = Prefs.get("theme") ?: "system"
        accent = Prefs.get("accent") ?: "orange"
        motion = if (Prefs.get("motion") == "off") "off" else "full"
    }

    fun setTheme(v: String) { mode = v; Prefs.set("theme", v) }
    fun setAccentColor(v: String) { accent = v; Prefs.set("accent", v) }
    fun setMotionTier(v: String) { motion = v; Prefs.set("motion", v) }
}

private fun pick(light: Long, dark: Long) = Color(if (ThemeState.dark) dark else light)

val Cream: Color get() = pick(0xFFF5F1EA, 0xFF17150F)
val Card: Color get() = pick(0xFFFFFFFF, 0xFF24211B)
val Ink: Color get() = pick(0xFF1F1D1A, 0xFFF2EEE6)
val Gray: Color get() = pick(0xFF8C877F, 0xFF9A958C)
val Muted: Color get() = pick(0xFF5E5A53, 0xFFC9C3B9)
val Beige: Color get() = pick(0xFFEDE7DD, 0xFF322E27)
val Line: Color get() = pick(0xFFEFEAE2, 0xFF2F2B24)
/** 深色实底（底栏、选中的分段、电源卡），浅色主题是近黑，深色主题略亮于背景 */
val Solid: Color get() = pick(0xFF1F1D1A, 0xFF3A352D)
val Orange: Color get() = ThemeState.ACCENTS.firstOrNull { it.first == ThemeState.accent }?.second ?: Color(0xFFFF6B3D)
val OrangeSoft: Color get() = Orange.copy(alpha = if (ThemeState.dark) 0.22f else 0.14f)
val Green: Color get() = pick(0xFF1E9E4A, 0xFF4ADE80)
val GreenSoft: Color get() = pick(0xFFE2F5E8, 0xFF1D3527)
val Amber: Color get() = pick(0xFFC98400, 0xFFE8B13A)
val AmberSoft: Color get() = pick(0xFFFBF0D9, 0xFF3A3020)
val Red: Color get() = pick(0xFFD93B30, 0xFFF07167)
val RedSoft: Color get() = pick(0xFFFBE3E1, 0xFF3F2220)
val OnSolid = Color.White

// ---- icons: 24dp stroke glyphs ----

object Glyph {
    private fun icon(name: String, path: String, width: Float = 2f) = ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
        .addPath(
            pathData = addPathNodes(path),
            stroke = SolidColor(Color.Black),
            strokeLineWidth = width,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        )
        .build()

    val Home = icon("home", "M3 10.5L12 3l9 7.5V20a1 1 0 0 1-1 1h-5v-6H9v6H4a1 1 0 0 1-1-1z")
    val Globe = icon("globe", "M12 2a10 10 0 1 0 0 20a10 10 0 1 0 0-20z M2 12h20 M12 2a15 15 0 0 1 4 10a15 15 0 0 1-4 10a15 15 0 0 1-4-10a15 15 0 0 1 4-10z")
    val Swap = icon("swap", "M17 3l4 4-4 4 M3 7h18 M7 21l-4-4 4-4 M21 17H3")
    val Gear = icon("gear", "M12 8a4 4 0 1 0 0 8a4 4 0 1 0 0-8z M12 2v2 M12 20v2 M4.9 4.9l1.4 1.4 M17.7 17.7l1.4 1.4 M2 12h2 M20 12h2 M6.3 17.7l-1.4 1.4 M19.1 4.9l-1.4 1.4")
    val Power = icon("power", "M12 2v10 M18.4 6.6a9 9 0 1 1-12.8 0", 2.6f)
    val Doc = icon("doc", "M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z M14 2v6h6 M16 13H8 M16 17H8")
    val Zap = icon("zap", "M13 2L3 14h9l-1 8 10-12h-9l1-8z")
    val Chevron = icon("chevron", "M9 18l6-6-6-6")
    val Back = icon("back", "M15 18l-6-6 6-6")
    val Close = icon("close", "M18 6L6 18 M6 6l12 12")
    val Refresh = icon("refresh", "M21 12a9 9 0 1 1-3-6.7L21 8 M21 3v5h-5")
    val Sync = icon("sync", "M3 12a9 9 0 0 1 15.5-6.2L21 8 M21 3v5h-5 M21 12a9 9 0 0 1-15.5 6.2L3 16 M3 21v-5h5", 2.2f)
    val Edit = icon("edit", "M12 20h9 M16.5 3.5a2.12 2.12 0 0 1 3 3L7 19l-4 1 1-4z", 2.2f)
    val Copy = icon("copy", "M9 9h11v11H9z M5 15H4a1 1 0 0 1-1-1V4a1 1 0 0 1 1-1h10a1 1 0 0 1 1 1v1")
    val Search = icon("search", "M11 4a7 7 0 1 0 0 14a7 7 0 1 0 0-14z M21 21l-5-5")
    val Filter = icon("filter", "M4 7h16 M7 12h10 M10 17h4")
    val Pause = icon("pause", "M9 6v12 M15 6v12")
    val Play = icon("play", "M8 5.5v13l10-6.5z")
    val Plus = icon("plus", "M12 5v14 M5 12h14")
    val Check = icon("check", "M5 12l5 5 9-10", 2.4f)
    val Info = icon("info", "M12 3a9 9 0 1 0 0 18a9 9 0 1 0 0-18z M12 11v5 M12 8h.01")
    val Warn = icon("warn", "M12 4l9 16H3z M12 10v4 M12 17h.01")
    val Wifi = icon("wifi", "M5 12.5a7 7 0 0 1 14 0 M2 9.5a11 11 0 0 1 20 0 M12 16.6a1.4 1.4 0 1 0 0 2.8a1.4 1.4 0 1 0 0-2.8z")
    val Cell = icon("cell", "M6 18v-3 M10 18v-6 M14 18V9 M18 18V6")
    val More = icon("more", "M5 12h.01 M12 12h.01 M19 12h.01", 3.2f)
    val ListView = icon("listview", "M9 6h11 M9 12h11 M9 18h11 M4 6h.01 M4 12h.01 M4 18h.01", 2.2f)
    val GridView = icon("gridview", "M4 4h6.5v6.5H4z M13.5 4H20v6.5h-6.5z M4 13.5h6.5V20H4z M13.5 13.5H20V20h-6.5z", 1.8f)
    val WifiOff = icon("wifioff", "M4 4l16 16 M8.5 12.5a5 5 0 0 1 6.9-.4 M5 9.5A10 10 0 0 1 9 7.3 M19 9.5a10 10 0 0 0-5.5-2.9 M12 16.6a1.4 1.4 0 1 0 0 2.8a1.4 1.4 0 1 0 0-2.8z")
    val Shield = icon("shield", "M12 3l8 3v6c0 5-3.5 8-8 9-4.5-1-8-4-8-9V6z")
    val ShieldCheck = icon("shieldcheck", "M12 3l8 3v6c0 5-3.5 8-8 9-4.5-1-8-4-8-9V6z M9 12l2 2 4-4")
    val Apps = icon("apps", "M4 4h6v6H4z M14 4h6v6h-6z M4 14h6v6H4z M14 14h6v6h-6z", 1.8f)
    val Code = icon("code", "M16 18l6-6-6-6 M8 6l-6 6 6 6")
    val Terminal = icon("terminal", "M4 17l6-6-6-6 M12 19h8")
    val Sliders = icon("sliders", "M4 21v-7 M4 10V3 M12 21v-9 M12 8V3 M20 21v-5 M20 12V3 M1 14h6 M9 8h6 M17 16h6")
    val Server = icon("server", "M3 4h18v6H3z M3 14h18v6H3z M7 7h.01 M7 17h.01")
    val Layers = icon("layers", "M12 2l10 5-10 5L2 7z M2 17l10 5 10-5 M2 12l10 5 10-5")
    val Plug = icon("plug", "M9 2v6 M15 2v6 M6 8h12v4a6 6 0 0 1-12 0z M12 18v4")
    val Activity = icon("activity", "M22 12h-4l-3 9L9 3l-3 9H2")
    val Lan = icon("lan", "M9 2h6v6H9z M2 16h6v6H2z M16 16h6v6h-6z M12 8v4 M5 16v-4h14v4")
    val Hotspot = icon("hotspot", "M12 11a1 1 0 1 0 0 2a1 1 0 1 0 0-2z M8.5 8.5a5 5 0 0 0 0 7 M15.5 8.5a5 5 0 0 1 0 7 M5.6 5.6a9 9 0 0 0 0 12.8 M18.4 5.6a9 9 0 0 1 0 12.8")
    val Ban = icon("ban", "M12 3a9 9 0 1 0 0 18a9 9 0 1 0 0-18z M5.6 5.6l12.8 12.8")
    val Tag = icon("tag", "M20.6 13.4l-7.2 7.2a2 2 0 0 1-2.8 0L2 12V2h10l8.6 8.6a2 2 0 0 1 0 2.8z M7 7h.01")
    val Table = icon("table", "M3 3h18v18H3z M3 9h18 M3 15h18 M9 3v18")
    val Cpu = icon("cpu", "M6 6h12v12H6z M10 10h4v4h-4z M9 2v4 M15 2v4 M9 18v4 M15 18v4 M2 9h4 M2 15h4 M18 9h4 M18 15h4", 1.8f)
    val Timer = icon("timer", "M12 3a9 9 0 1 0 0 18a9 9 0 1 0 0-18z M12 7v5l3 2")
    val Repeat = icon("repeat", "M17 2l4 4-4 4 M3 11V9a3 3 0 0 1 3-3h15 M7 22l-4-4 4-4 M21 13v2a3 3 0 0 1-3 3H3")
    val Download = icon("download", "M12 3v12 M7 10l5 5 5-5 M5 21h14")
    val MapIcon = icon("map", "M9 4L3 6v14l6-2 6 2 6-2V4l-6 2z M9 4v14 M15 6v14")
    val External = icon("external", "M15 3h6v6 M10 14L21 3 M18 13v6a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V8a2 2 0 0 1 2-2h6")
    val Link = icon("link", "M10 13a5 5 0 0 0 7.5.5l3-3a5 5 0 0 0-7-7l-1.7 1.7 M14 11a5 5 0 0 0-7.5-.5l-3 3a5 5 0 0 0 7 7l1.7-1.7")
    val Folder = icon("folder", "M3 6a2 2 0 0 1 2-2h4l2 3h8a2 2 0 0 1 2 2v9a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z")
    val Package = icon("package", "M21 8l-9-5-9 5 9 5z M3 8v8l9 5 9-5V8 M12 13v8")
    val Database = icon("database", "M12 3c5 0 8 1.3 8 3s-3 3-8 3-8-1.3-8-3 3-3 8-3z M4 6v12c0 1.7 3 3 8 3s8-1.3 8-3V6 M4 12c0 1.7 3 3 8 3s8-1.3 8-3")
    val ArrowDown = icon("arrowdown", "M12 5v14 M6 13l6 6 6-6", 2.4f)
    val ArrowUp = icon("arrowup", "M12 19V5 M6 11l6-6 6 6", 2.4f)
    val Route = icon("route", "M6 17a2 2 0 1 0 0 4a2 2 0 1 0 0-4z M18 3a2 2 0 1 0 0 4a2 2 0 1 0 0-4z M6 17V10a4 4 0 0 1 4-4h6")
    val Sort = icon("sort", "M3 6h13 M3 12h9 M3 18h5 M18 9v12 M15 18l3 3 3-3")
    val Image = icon("image", "M3 5h18v14H3z M3 16l5-5 5 5 3-3 5 5 M15 9h.01")
    val EyeOff = icon("eyeoff", "M3 3l18 18 M10.6 6.1A9.7 9.7 0 0 1 12 6c5 0 9 6 9 6a17 17 0 0 1-2.4 3 M6.6 6.6C4.2 8.2 3 12 3 12s4 6 9 6a9 9 0 0 0 4.3-1.1 M9.9 9.9a3 3 0 0 0 4.2 4.2")
    val Sparkle = icon("sparkle", "M12 3l1.8 5.2L19 10l-5.2 1.8L12 17l-1.8-5.2L5 10l5.2-1.8z M19 16l.7 2.3L22 19l-2.3.7L19 22l-.7-2.3L16 19l2.3-.7z")
    val Palette = icon("palette", "M12 3a9 9 0 1 0 0 18c1.1 0 2-.9 2-2 0-.5-.2-1-.5-1.3-.3-.4-.5-.8-.5-1.3 0-1.1.9-2 2-2h2.4A4.6 4.6 0 0 0 22 9.8C22 6 17.5 3 12 3z M7.5 11h.01 M10 7h.01 M15 7h.01")
    val Moon = icon("moon", "M21 12.8A9 9 0 1 1 11.2 3a7 7 0 0 0 9.8 9.8z")

    /** 设置行 / 小标题按文字自动配图标（找不到就不显示） */
    fun forTitle(t: String): ImageVector? = TITLE_ICONS.firstOrNull { t.contains(it.first, ignoreCase = true) }?.second
    private val TITLE_ICONS: List<Pair<String, ImageVector>> by lazy { listOf(
        "订阅管理" to Layers, "代理模式" to Shield, "分应用" to Apps, "代理范围" to Apps, "应用名单" to Apps,
        "开机" to Power, "Wi‑Fi" to Wifi, "Wi-Fi" to Wifi, "config.yaml" to Code, "编辑配置" to Code, "日志" to Terminal, "通用设置" to Sliders,
        "按模式调整" to Layers, "DNS 模式" to Server, "调整内容" to Doc, "DNS 劫持" to Server, "DNS 监听" to Server, "TUN" to Cpu,
        "port" to Plug, "端口" to Plug, "自检" to Activity, "代理 IPv6" to Globe, "局域网" to Lan, "共享网络" to Hotspot,
        "阻止" to Ban, "fwmark" to Tag, "routing-mark" to Tag, "路由表" to Table, "运行组" to Cpu,
        "移动数据" to Cell, "无网络" to WifiOff, "防抖" to Timer, "启动延迟" to Timer, "动画" to Sparkle, "主题" to Palette, "深色" to Moon, "外观" to Palette, "强调色" to Palette,
        "看门狗" to ShieldCheck, "重启上限" to Repeat, "内核更新" to Download, "GeoData" to MapIcon, "在线面板" to External,
        "外部控制器" to Link, "控制器连接" to Plug, "数据目录" to Folder, "App 版本" to Info, "内置模块" to Package, "模块内核" to Package,
        "隐藏超时" to EyeOff, "本次流量" to Database, "流量" to Database, "内存" to Cpu, "连接" to Link, "实时速率" to Activity, "速率" to Activity,
        "出站模式" to Route, "当前出口" to Globe, "排序" to Sort, "图标样式" to Image, "测速" to Zap,
        "MTU" to Cpu, "规则优先级" to Table, "API" to Link, "SECRET" to Tag, "引擎" to Package, "回退 DNS" to Server, "覆写" to Layers, "诊断" to Activity, "重启 honk" to Repeat,
    ) }
}

// ---- sizing tokens: every screen draws from these（与 Honk Box 相同） ----

object Dim {
    val Page = 16.dp
    val CardRadius = 20.dp
    val CardPad = 16.dp
    val Gap = 10.dp
    val RowH = 54.dp
    val RowPadH = 16.dp
    val IconButton = 40.dp
    val ButtonH = 44.dp
    val Badge = 36.dp
    /** 浮动底栏占的高度（胶囊 + 边距 + 留白） */
    val NavClear = 96.dp
}

object Type {
    val PageTitle = 22.sp
    val Overline = 12.sp
    val Section = 13.sp
    val CardTitle = 15.sp
    val Body = 13.sp
    val Small = 11.sp
    val Number = 22.sp
}

@Composable
fun navClearance(): Dp = Dim.NavClear + WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

// ---- layout pieces ----

@Composable
fun Header(overline: String?, title: String, subtitle: String? = null, action: (@Composable () -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            if (overline != null) Text(overline, color = Gray, fontSize = Type.Overline, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(title, color = Ink, fontSize = Type.PageTitle, fontWeight = FontWeight.Black, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (subtitle != null) Text(subtitle, Modifier.padding(top = 2.dp), color = Gray, fontSize = Type.Small, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (action != null) Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) { action() }
    }
}

@Composable
fun SubHeader(title: String, onBack: () -> Unit, action: (@Composable () -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        RoundButton(Glyph.Back, Card, Ink, onClick = onBack)
        Text(title, Modifier.weight(1f).padding(start = 12.dp), color = Ink, fontSize = 18.sp, fontWeight = FontWeight.Black, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (action != null) Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) { action() }
    }
}

@Composable
fun BentoCard(
    modifier: Modifier = Modifier,
    color: Color = Card,
    onClick: (() -> Unit)? = null,
    padding: Dp = Dim.CardPad,
    colorState: State<Color>? = null,
    pressScale: Float = 0.98f,
    content: @Composable ColumnScope.() -> Unit,
) {
    val src = remember { MutableInteractionSource() }
    Column(
        modifier
            .then(if (onClick != null) Modifier.pressScale(src, pressScale) else Modifier)
            .clip(RoundedCornerShape(Dim.CardRadius))
            .then(if (colorState != null) Modifier.drawBehind { drawRect(colorState.value) } else Modifier.background(color))
            .then(if (onClick != null) Modifier.clickable(interactionSource = src, indication = LocalIndication.current, onClick = onClick) else Modifier)
            .padding(padding),
        content = content,
    )
}

@Composable
fun Label(text: String, color: Color = Gray, icon: ImageVector? = Glyph.forTitle(text)) {
    if (icon == null) Text(text, color = color, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
    else Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(14.dp), tint = color)
        Spacer(Modifier.width(5.dp))
        Text(text, color = color, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
    }
}

/** 设置行左侧的小图标：强调色淡底圆角方块 */
@Composable
fun RowIcon(icon: ImageVector, tint: Color = Orange, size: Dp = 30.dp) {
    Box(Modifier.size(size).clip(RoundedCornerShape(size * 0.3f)).background(tint.copy(alpha = if (ThemeState.dark) 0.16f else 0.12f)), contentAlignment = Alignment.Center) {
        Icon(icon, null, Modifier.size(size * 0.57f), tint = tint)
    }
}

/** 卡片组上方的灰色小标题，可带右侧链接（"＋ 添加当前网络"） */
@Composable
fun SectionTitle(text: String, link: String? = null, onLink: (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().padding(start = 4.dp, top = 14.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(text, Modifier.weight(1f), color = Gray, fontSize = Type.Section, fontWeight = FontWeight.SemiBold)
        if (link != null && onLink != null) {
            Text(link, Modifier.pressable(RoundedCornerShape(8.dp), Color.Transparent, 0.94f, onClick = onLink).padding(horizontal = 6.dp, vertical = 2.dp), color = Orange, fontSize = Type.Section, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
fun RoundButton(icon: ImageVector, bg: Color, tint: Color, size: Dp = Dim.IconButton, busy: Boolean = false, desc: String? = null, pulse: Boolean = false, onClick: () -> Unit) {
    // .ib:active scale(.92)；底色（搜索开关等）平滑过渡；pulse=忙时图标呼吸（测速 boltPulse），关闭动画时退回转圈
    Box(Modifier.size(size).pressable(CircleShape, bg, 0.92f, enabled = !busy, animateColor = true, onClick = onClick), contentAlignment = Alignment.Center) {
        if (busy && pulse && Motion.on) PulsingIcon(icon, tint, Modifier.size(size * 0.48f))
        else if (busy) CircularProgressIndicator(Modifier.size(size * 0.45f), color = tint, strokeWidth = 2.dp)
        else Icon(icon, desc, Modifier.size(size * 0.48f), tint = tint)
    }
}

/** 整行按钮：主色 / 幽灵 / 危险 */
@Composable
fun PrimaryButton(
    text: String,
    modifier: Modifier = Modifier,
    bg: Color = Orange,
    fg: Color = Color.White,
    enabled: Boolean = true,
    busy: Boolean = false,
    onClick: () -> Unit,
) {
    Box(
        modifier.fillMaxWidth().height(Dim.ButtonH)
            .pressable(RoundedCornerShape(Dim.ButtonH / 2), if (enabled) bg else Gray.copy(alpha = 0.5f), 0.97f, enabled = enabled && !busy, animateColor = true, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (busy) CircularProgressIndicator(Modifier.size(20.dp), color = fg, strokeWidth = 2.dp)
        else Text(text, color = if (enabled) fg else Color.White, fontSize = 14.sp, fontWeight = FontWeight.Bold, maxLines = 1)
    }
}

@Composable
fun GhostButton(text: String, modifier: Modifier = Modifier, enabled: Boolean = true, busy: Boolean = false, onClick: () -> Unit) =
    PrimaryButton(text, modifier, bg = Beige, fg = Ink, enabled = enabled, busy = busy, onClick = onClick)

@Composable
fun DangerButton(text: String, modifier: Modifier = Modifier, enabled: Boolean = true, busy: Boolean = false, onClick: () -> Unit) =
    PrimaryButton(text, modifier, bg = Red, enabled = enabled, busy = busy, onClick = onClick)

/** 小胶囊按钮（编辑器工具栏 / 页眉） */
@Composable
fun Pill(text: String, primary: Boolean = false, enabled: Boolean = true, busy: Boolean = false, onClick: () -> Unit) {
    Row(
        Modifier.height(34.dp).pressable(RoundedCornerShape(17.dp), if (primary) Orange else Card, 0.97f, enabled = enabled && !busy, onClick = onClick)
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (busy) {
            CircularProgressIndicator(Modifier.size(14.dp), color = if (primary) Color.White else Orange, strokeWidth = 2.dp)
            SpacerW(6.dp)
        }
        Text(text, color = if (!enabled) Gray else if (primary) Color.White else Ink, fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1)
    }
}

/** 右上角状态小标签（"规则已生效"） */
@Composable
fun StatusPill(text: String, tone: String = "") {
    val (bg, fg) = when (tone) {
        "ok" -> GreenSoft to Green
        "warn", "busy" -> AmberSoft to Amber
        "err" -> RedSoft to Red
        else -> Beige to Muted
    }
    Text(text, Modifier.clip(RoundedCornerShape(10.dp)).background(bg).padding(horizontal = 10.dp, vertical = 5.dp), color = fg, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1)
}

fun segmentShape(first: Boolean, last: Boolean) = RoundedCornerShape(
    topStart = if (first) Dim.CardRadius else 0.dp,
    topEnd = if (first) Dim.CardRadius else 0.dp,
    bottomStart = if (last) Dim.CardRadius else 0.dp,
    bottomEnd = if (last) Dim.CardRadius else 0.dp,
)

/** 等宽分段：选中黑底，其余米色。黑底是一个滑块，和底栏同款：两边各一根弹簧，移动中轻微拉长；
 *  文字黑 / 白按滑块实际覆盖比例在绘制阶段混合（不再每格各跑一个颜色动画），连点不乱、不闪 */
@Composable
fun Segmented(options: List<String>, selected: Int, enabled: Boolean = true, onSelect: (Int) -> Unit) {
    val gap = 8.dp
    val shape = RoundedCornerShape(12.dp)
    val glide = rememberGlideIndex(selected.coerceAtLeast(0).toFloat())
    val vis = animateFloatAsState(if (selected in options.indices) 1f else 0f, Glide.settle, label = "segVis")
    BoxWithConstraints(Modifier.fillMaxWidth().height(38.dp)) {
        val n = options.size.coerceAtLeast(1)
        val itemW = (maxWidth - gap * (n - 1)) / n
        // 底层：米色按钮（负责点按）
        Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(gap)) {
            options.forEachIndexed { i, _ ->
                Box(Modifier.weight(1f).fillMaxHeight().clip(shape).background(Beige).clickable(enabled = enabled) { if (i != selected) onSelect(i) })
            }
        }
        // 中层：滑块，只在绘制阶段读两条边
        Box(
            Modifier.fillMaxSize().drawBehind {
                val step = (itemW + gap).toPx(); val w = itemW.toPx()
                val l = glide.left.value * step
                val r = glide.right.value * step + w
                drawRoundRect(Solid.copy(alpha = Solid.alpha * vis.value), Offset(l, 0f), Size(maxOf(r - l, w * 0.5f), size.height), CornerRadius(12.dp.toPx()))
            },
        )
        // 顶层：文字，两层叠放，按覆盖比例交叉
        Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(gap)) {
            options.forEachIndexed { i, label ->
                Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.Center) {
                    val k = { Glide.cover(glide.left.value, glide.right.value, i) * vis.value }
                    Text(label, Modifier.graphicsLayer { alpha = 1f - k() }, color = if (enabled) Muted else Gray, fontWeight = FontWeight.Bold, fontSize = 13.sp, maxLines = 1)
                    Text(label, Modifier.graphicsLayer { alpha = k() }, color = OnSolid, fontWeight = FontWeight.Bold, fontSize = 13.sp, maxLines = 1)
                }
            }
        }
    }
}

@Composable
fun Tag(text: String, bg: Color = Beige, fg: Color = Muted) {
    Text(
        text,
        Modifier.clip(RoundedCornerShape(6.dp)).background(bg).padding(horizontal = 5.dp, vertical = 1.dp),
        color = fg,
        fontSize = 10.sp,
        lineHeight = 14.sp,
        maxLines = 1,
    )
}

/** 开关：滑钮左右两条边各一根弹簧（同底栏胶囊），拨动时轻微拉长后收拢；底色由滑钮位置在绘制阶段混合，
 *  不另跑颜色动画，快速连拨时颜色与位置始终一致；按下 scale .9 */
@Composable
fun OrangeSwitch(checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    val glide = rememberGlideIndex(if (checked) 1f else 0f)
    val off = if (ThemeState.dark) Color(0xFF4A453D) else Color(0xFFDDD7CE)
    val src = remember { MutableInteractionSource() }
    Box(
        Modifier.pressScale(src, 0.9f).size(46.dp, 28.dp)
            .graphicsLayer { alpha = if (enabled) 1f else 0.5f }
            .clip(RoundedCornerShape(14.dp))
            .drawBehind {
                val l = glide.left.value; val r = glide.right.value
                drawRect(lerp(off, Orange, ((l + r) / 2f).coerceIn(0f, 1f)))
                val p = 3.dp.toPx(); val k = 22.dp.toPx(); val travel = 18.dp.toPx()
                val x0 = p + l * travel; val x1 = p + r * travel + k
                drawRoundRect(Color.Black.copy(alpha = 0.10f), Offset(x0, p + 1.dp.toPx()), Size(x1 - x0, k), CornerRadius(k / 2f))
                drawRoundRect(Color.White, Offset(x0, p), Size(x1 - x0, k), CornerRadius(k / 2f))
            }
            .toggleable(value = checked, interactionSource = src, indication = null, enabled = enabled, role = Role.Switch) { onChange(it) },
    )
}

@Composable
fun Divider() = Box(Modifier.fillMaxWidth().height(1.dp).background(Line))

@Composable
fun InsetDivider() = Box(Modifier.padding(horizontal = Dim.RowPadH)) { Divider() }

@Composable
fun RadioDot(on: Boolean) {
    Box(
        Modifier.size(20.dp).clip(CircleShape)
            .then(if (on) Modifier.background(Orange) else Modifier.border(2.dp, if (ThemeState.dark) Color(0xFF4A453D) else Color(0xFFDCD5CA), CircleShape)),
        contentAlignment = Alignment.Center,
    ) {
        val k = animateFloatAsState(if (on) 1f else 0f, Motion.tween(220, Motion.EaseSpring), label = "radio")
        Box(Modifier.size(7.dp).graphicsLayer { scaleX = k.value; scaleY = k.value; alpha = if (k.value > 0.01f) 1f else 0f }.clip(CircleShape).background(Color.White))
    }
}

/** 设置卡：白底圆角、行间分隔（来自 Honk Box SettingsCard） */
@Composable
fun SettingsCard(content: @Composable ColumnScope.() -> Unit) {
    BentoCard(Modifier.fillMaxWidth(), padding = 0.dp, content = content)
}

/** 设置行：标题、可选灰色说明、右侧值、箭头 */
@Composable
fun NavRow(
    title: String,
    desc: String? = null,
    value: String? = null,
    enabled: Boolean = true,
    chevron: Boolean = true,
    danger: Boolean = false,
    busy: Boolean = false,
    mono: Boolean = false,
    valueColor: Color? = null,
    icon: ImageVector? = Glyph.forTitle(title),
    onClick: (() -> Unit)? = null,
) {
    val tappable = enabled && onClick != null
    Row(
        Modifier.fillMaxWidth().heightIn(min = Dim.RowH)
            .then(if (tappable) Modifier.clickable { onClick?.invoke() } else Modifier)
            .padding(horizontal = Dim.RowPadH, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) { RowIcon(icon, if (danger) Red else Orange); Spacer(Modifier.width(12.dp)) }
        Column(Modifier.weight(1f)) {
            Text(title, color = if (!enabled) Gray else if (danger) Red else Ink, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (!desc.isNullOrEmpty()) Text(desc, color = Gray, fontSize = Type.Small, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if (!value.isNullOrEmpty()) {
            SpacerW(8.dp)
            Text(
                value,
                color = valueColor ?: Muted,
                fontSize = 13.sp,
                fontFamily = if (mono) FontFamily.Monospace else FontFamily.Default,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.End,
                modifier = Modifier.widthIn(max = 170.dp),
            )
        }
        if (busy) CircularProgressIndicator(Modifier.padding(start = 6.dp).size(16.dp), color = if (danger) Red else Orange, strokeWidth = 2.dp)
        else if (chevron && onClick != null) Icon(Glyph.Chevron, null, Modifier.padding(start = 4.dp).size(18.dp), tint = Gray)
    }
}

@Composable
fun SwitchRow(title: String, desc: String?, checked: Boolean, enabled: Boolean = true, icon: ImageVector? = Glyph.forTitle(title), onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = Dim.RowH).padding(start = Dim.RowPadH, end = 12.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) { RowIcon(icon); Spacer(Modifier.width(12.dp)) }
        Column(Modifier.weight(1f)) {
            Text(title, color = if (enabled) Ink else Gray, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
            if (!desc.isNullOrEmpty()) Text(desc, color = Gray, fontSize = Type.Small, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        SpacerW(8.dp)
        OrangeSwitch(checked, enabled, onChange)
    }
}

/** 提示条：info / warn / err */
@Composable
fun Note(text: String, kind: String = "info", modifier: Modifier = Modifier) {
    val (bg, fg) = when (kind) {
        "warn" -> AmberSoft to Amber
        "err" -> RedSoft to Red
        else -> Beige to Muted
    }
    Row(modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(bg).padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.Top) {
        Icon(if (kind == "info") Glyph.Info else Glyph.Warn, null, Modifier.padding(top = 1.dp).size(16.dp), tint = fg)
        SpacerW(8.dp)
        Text(text, color = if (kind == "info") Muted else fg, fontSize = 12.sp, lineHeight = 17.sp)
    }
}

@Composable
fun EmptyCard(text: String) {
    // 「正在读取…」类占位做骨架闪烁（.skeleton shimmer）
    BentoCard(Modifier.fillMaxWidth()) { Text(text, Modifier.shimmer(text.endsWith("…")), color = Gray, fontSize = Type.Body) }
}

/** 搜索框（Honk Box AppsScreen 同款） */
@Composable
fun SearchField(value: String, placeholder: String, modifier: Modifier = Modifier, mono: Boolean = false, keyboard: KeyboardType = KeyboardType.Text, onChange: (String) -> Unit) {
    Row(
        modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Card).padding(horizontal = 14.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Glyph.Search, null, Modifier.size(18.dp), tint = Gray)
        SpacerW(10.dp)
        Box(Modifier.weight(1f)) {
            if (value.isEmpty()) Text(placeholder, color = Gray, fontSize = 14.sp, maxLines = 1)
            BasicTextField(
                value, onChange, singleLine = true,
                textStyle = TextStyle(color = Ink, fontSize = 14.sp, fontFamily = if (mono) FontFamily.Monospace else FontFamily.Default),
                keyboardOptions = KeyboardOptions(keyboardType = keyboard),
                cursorBrush = SolidColor(Orange),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (value.isNotEmpty()) Icon(Glyph.Close, "清除", Modifier.size(16.dp).clip(CircleShape).clickable { onChange("") }, tint = Gray)
    }
}

/** 普通输入框（底部弹层里用） */
@Composable
fun InputField(value: String, placeholder: String, modifier: Modifier = Modifier, mono: Boolean = true, keyboard: KeyboardType = KeyboardType.Text, onChange: (String) -> Unit) {
    Box(modifier.fillMaxWidth().heightIn(min = 46.dp).clip(RoundedCornerShape(14.dp)).background(Beige).padding(horizontal = 14.dp, vertical = 12.dp), contentAlignment = Alignment.CenterStart) {
        if (value.isEmpty()) Text(placeholder, color = Gray, fontSize = 14.sp, maxLines = 1)
        BasicTextField(
            value, onChange, singleLine = true,
            textStyle = TextStyle(color = Ink, fontSize = 14.sp, fontFamily = if (mono) FontFamily.Monospace else FontFamily.Default),
            keyboardOptions = KeyboardOptions(keyboardType = keyboard),
            cursorBrush = SolidColor(Orange),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

// ---- 地区徽标（取自 Honk Box，叠加 Clarity 原来的地区词表） ----

private val countryWords = listOf(
    "HK" to listOf("香港", "港", "Hong Kong", "HongKong"),
    "TW" to listOf("台湾", "台灣", "Taiwan", "台北"),
    "JP" to listOf("日本", "Japan", "东京", "東京", "大阪", "Tokyo", "Osaka"),
    "SG" to listOf("新加坡", "狮城", "Singapore"),
    "US" to listOf("美国", "美國", "United States", "America", "洛杉矶", "硅谷", "纽约", "西雅图", "圣何塞"),
    "KR" to listOf("韩国", "韓國", "Korea", "首尔"),
    "GB" to listOf("英国", "英國", "United Kingdom", "Britain", "伦敦", "London"),
    "DE" to listOf("德国", "Germany", "法兰克福"),
    "FR" to listOf("法国", "France", "巴黎"),
    "NL" to listOf("荷兰", "Netherlands"),
    "CA" to listOf("加拿大", "Canada"),
    "AU" to listOf("澳大利亚", "澳洲", "Australia"),
    "RU" to listOf("俄罗斯", "Russia"),
    "IN" to listOf("印度", "India"),
    "TR" to listOf("土耳其", "Turkey"),
    "MY" to listOf("马来西亚", "Malaysia"),
    "TH" to listOf("泰国", "Thailand"),
    "VN" to listOf("越南", "Vietnam"),
    "PH" to listOf("菲律宾", "Philippines"),
    "AR" to listOf("阿根廷", "Argentina"),
    "BR" to listOf("巴西", "Brazil"),
    "CN" to listOf("中国", "回国", "China"),
)

fun countryOf(name: String): String? {
    val cps = name.codePoints().toArray()
    for (i in 0 until cps.size - 1) {
        val a = cps[i] - 0x1F1E6
        val b = cps[i + 1] - 0x1F1E6
        if (a in 0..25 && b in 0..25) return "${'A' + a}${'A' + b}"
    }
    for ((code, words) in countryWords) if (words.any { name.contains(it, ignoreCase = true) }) return code
    val token = Regex("(?<![A-Za-z])([A-Z]{2})(?![A-Za-z])").findAll(name).map { it.value }
    val known = countryWords.map { it.first }.toSet() + "UK"
    return token.firstOrNull { it in known }?.let { if (it == "UK") "GB" else it }
}

/** 出口徽标文字：直连显示「直」，否则地区码，最后退回名字前两个字符 */
fun regionOf(name: String, type: String?): String {
    if (type == "Direct" || name == "DIRECT") return "直"
    countryOf(name)?.let { return it }
    return name.replace(Regex("[^A-Za-z0-9\\u4e00-\\u9fa5]"), "").take(2).uppercase(Locale.ROOT).ifEmpty { "?" }
}

// ---- 延迟：Clarity 语义（-1 = 直连，0 = 超时，null = 未测） ----

fun delayColor(ms: Int?): Color = when {
    ms == null -> Gray
    ms == -1 -> Green
    ms <= 0 -> Red
    ms < 150 -> Green
    ms < 400 -> Amber
    else -> Red
}

fun delayText(ms: Int?): String = when {
    ms == null -> "—"
    ms == -1 -> "直连"
    ms <= 0 -> "超时"
    else -> "$ms ms"
}

@Composable
fun DelayPill(ms: Int?) {
    val good = ms != null && (ms == -1 || ms in 1..149)
    val warn = ms != null && ms in 150..399
    Text(
        delayText(ms),
        Modifier.freshOnChange(ms).clip(RoundedCornerShape(10.dp)).background(if (good) GreenSoft else if (warn) AmberSoft else if (ms == null) Beige else RedSoft)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        color = delayColor(ms),
        fontWeight = FontWeight.Bold,
        fontSize = 12.sp,
        maxLines = 1,
    )
}

// ---- formatting（与 ui.js 相同的规则） ----

fun fmtBytes(n0: Long): String {
    val n = n0.toDouble().coerceAtLeast(0.0)
    return when {
        n < 1024 -> String.format(Locale.US, "%.0f B", n)
        n < 1048576 -> String.format(Locale.US, if (n < 10240) "%.1f KB" else "%.0f KB", n / 1024)
        n < 1073741824 -> String.format(Locale.US, "%.2f MB", n / 1048576)
        else -> String.format(Locale.US, "%.2f GB", n / 1073741824)
    }
}

/** (数字, 单位) */
fun fmtSpeed(n0: Double): Pair<String, String> {
    val n = n0.coerceAtLeast(0.0)
    return when {
        n < 1024 -> String.format(Locale.US, "%.0f", n) to "B/s"
        n < 1048576 -> String.format(Locale.US, if (n < 102400) "%.1f" else "%.0f", n / 1024) to "KB/s"
        else -> String.format(Locale.US, if (n < 104857600) "%.1f" else "%.0f", n / 1048576) to "MB/s"
    }
}

fun splitNum(s: String): Pair<String, String> {
    val m = Regex("^([\\d.]+)\\s*(.*)$").find(s) ?: return s to ""
    return m.groupValues[1] to m.groupValues[2]
}

/** 订阅 updatedAt -> "x 分钟前更新" */
fun agoUpdated(ts: String?): String {
    val t = parseIso(ts) ?: return ""
    val s = ((System.currentTimeMillis() - t) / 1000).coerceAtLeast(0)
    return when {
        s < 90 -> "刚刚更新"
        s < 3600 -> "${Math.round(s / 60.0)} 分钟前更新"
        s < 86400 -> "${Math.round(s / 3600.0)} 小时前更新"
        s < 172800 -> "昨天更新"
        else -> "${Math.round(s / 86400.0)} 天前更新"
    }
}

fun parseIso(ts: String?): Long? {
    if (ts.isNullOrBlank()) return null
    return try {
        java.time.OffsetDateTime.parse(ts).toInstant().toEpochMilli()
    } catch (_: Exception) {
        try { java.time.Instant.parse(ts).toEpochMilli() } catch (_: Exception) { null }
    }
}

private val PTYPE = mapOf(
    "Hysteria2" to "Hy2", "Hysteria" to "Hy", "Shadowsocks" to "SS", "ShadowsocksR" to "SSR", "Vless" to "VLESS", "Vmess" to "VMess",
    "Trojan" to "Trojan", "Tuic" to "TUIC", "WireGuard" to "WireGuard", "Socks5" to "SOCKS5", "Http" to "HTTP", "Snell" to "Snell",
    "AnyTLS" to "AnyTLS", "Ssh" to "SSH", "Mieru" to "Mieru", "Direct" to "DIRECT", "Reject" to "REJECT", "RejectDrop" to "REJECT",
    "Pass" to "PASS", "Compatible" to "COMPATIBLE",
)
fun ptype(t: String?): String = PTYPE[t] ?: t ?: ""

/** 屏幕处于 STARTED（前台可见）时每 [intervalMs] 跑一次 [block]；退到后台自动暂停，回来立刻跑一次 */
@Composable
fun Polling(intervalMs: Long, block: suspend () -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val current = rememberUpdatedState(block)
    LaunchedEffect(lifecycle, intervalMs) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                try { current.value() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { }
                delay(intervalMs)
            }
        }
    }
}

@Composable
fun SpacerH(h: Dp) = Spacer(Modifier.height(h))

@Composable
fun SpacerW(w: Dp) = Spacer(Modifier.width(w))

// ======================= 底部弹层 =======================
/** 底部弹层（替代 web 的 sheet）：标题 + 可选说明 + 内容，内容可滚动 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Sheet(title: String, desc: String? = null, onDismiss: () -> Unit, scroll: Boolean = true, content: @Composable ColumnScope.() -> Unit) {
    val state = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = state, containerColor = Cream) {
        Column(
            Modifier.fillMaxWidth().enterRise().imePadding().navigationBarsPadding()
                .then(if (scroll) Modifier.verticalScroll(rememberScrollState()) else Modifier)
                .padding(horizontal = Dim.Page).padding(bottom = 16.dp),
        ) {
            Text(title, color = Ink, fontSize = 18.sp, fontWeight = FontWeight.Black)
            if (!desc.isNullOrEmpty()) {
                SpacerH(4.dp)
                Text(desc, color = Gray, fontSize = 12.sp, lineHeight = 17.sp)
            }
            SpacerH(12.dp)
            content()
        }
    }
}

/** 选项弹层：opts = (value, label, desc) */
@Composable
fun PickSheet(title: String, opts: List<Triple<String, String, String?>>, selected: String?, desc: String? = null, onDismiss: () -> Unit, onPick: (String) -> Unit) {
    Sheet(title, desc, onDismiss) {
        SettingsCard {
            opts.forEachIndexed { i, o ->
                if (i > 0) InsetDivider()
                Row(
                    Modifier.fillMaxWidth().heightIn(min = Dim.RowH).clickable {
                        onDismiss()
                        if (o.first != selected) onPick(o.first)
                    }.padding(horizontal = Dim.RowPadH, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(o.second, color = Ink, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                        if (!o.third.isNullOrEmpty()) Text(o.third!!, color = Gray, fontSize = Type.Small)
                    }
                    RadioDot(o.first == selected)
                }
            }
        }
    }
}

/** 数字输入弹层 */
@Composable
fun NumberSheet(title: String, value: Int, min: Int, max: Int, unit: String = "", desc: String? = null, onDismiss: () -> Unit, onSave: (Int) -> Unit) {
    var text by remember { mutableStateOf(value.toString()) }
    var err by remember { mutableStateOf<String?>(null) }
    Sheet(title, desc, onDismiss) {
        InputField(text, "$min–$max", keyboard = KeyboardType.Number) { text = it.filter { c -> c.isDigit() }.take(6) }
        SpacerH(8.dp)
        Text(err ?: ("范围 $min–$max" + if (unit.isNotEmpty()) " $unit" else ""), color = if (err != null) Red else Gray, fontSize = 12.sp)
        SpacerH(12.dp)
        PrimaryButton("保存") {
            val n = text.toIntOrNull()
            if (n == null || n < min || n > max) err = "请输入 $min–$max 之间的整数"
            else { onDismiss(); onSave(n) }
        }
    }
}

/** 文本输入弹层（链接、fwmark…）；validate 返回错误文字，null 表示通过 */
@Composable
fun TextSheet(
    title: String,
    initial: String = "",
    placeholder: String = "",
    desc: String? = null,
    okText: String = "保存",
    busy: Boolean = false,
    keyboard: KeyboardType = KeyboardType.Text,
    message: String? = null,
    validate: (String) -> String? = { null },
    onDismiss: () -> Unit,
    onOk: (String) -> Unit,
) {
    var text by remember { mutableStateOf(initial) }
    var err by remember { mutableStateOf<String?>(null) }
    Sheet(title, desc, onDismiss) {
        InputField(text, placeholder, keyboard = keyboard) { text = it; err = null }
        val m = err ?: message
        if (m != null) {
            SpacerH(8.dp)
            Text(m, color = if (err != null) Red else Gray, fontSize = 12.sp)
        }
        SpacerH(12.dp)
        PrimaryButton(okText, busy = busy) {
            val v = text.trim()
            val e = validate(v)
            if (e != null) err = e else onOk(v)
        }
    }
}

/** 确认弹层 */
@Composable
fun ConfirmSheet(title: String, desc: String, okText: String = "确定", danger: Boolean = false, onDismiss: () -> Unit, onOk: () -> Unit) {
    Sheet(title, desc, onDismiss) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            GhostButton("取消", Modifier.weight(1f)) { onDismiss() }
            PrimaryButton(okText, Modifier.weight(1f), bg = if (danger) Red else Orange) { onDismiss(); onOk() }
        }
    }
}

/** 弹层里的一行键值（连接详情等） */
@Composable
fun KvRow(k: String, v: String) {
    Row(Modifier.fillMaxWidth().padding(horizontal = Dim.RowPadH, vertical = 10.dp), verticalAlignment = Alignment.Top) {
        Text(k, Modifier.padding(end = 12.dp), color = Gray, fontSize = 13.sp)
        Text(v, Modifier.weight(1f), color = Ink, fontSize = 13.sp, textAlign = androidx.compose.ui.text.style.TextAlign.End)
    }
}

/** 圆形勾选（应用名单等） */
@Composable
fun CheckDot(on: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.size(24.dp).pressable(RoundedCornerShape(7.dp), if (on) Orange else Beige, 0.9f, animateColor = true, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        val k = animateFloatAsState(if (on) 1f else 0f, Motion.tween(260, Motion.EaseSpring), label = "check")
        Icon(Glyph.Check, null, Modifier.size(16.dp).graphicsLayer { scaleX = k.value; scaleY = k.value; alpha = k.value.coerceIn(0f, 1f) }, tint = androidx.compose.ui.graphics.Color.White)
    }
}

// ======================= 策略组图标 =======================
/**
 * 策略组图标（proxy-groups[].icon）：内存 + 磁盘缓存，一个 URL 只取一次。
 * 先由 App 直接下载；失败时交给模块 icon.sh（curl / busybox wget）；都失败则 24 小时内不再尝试，显示首字。
 * 不支持 SVG（BitmapFactory 解不了）→ 显示首字。
 */
object GroupIcons {
    private val mem = ConcurrentHashMap<String, ImageBitmap>()
    private val failed = ConcurrentHashMap<String, Long>()
    private val slots = Semaphore(3)

    fun peek(url: String): ImageBitmap? = mem[url]

    private val lightMap = ConcurrentHashMap<ImageBitmap, Boolean>()
    /** 图标本身是不是浅色（白 / 浅灰图标在浅色卡片上看不见，需要压暗） */
    fun isLight(b: ImageBitmap): Boolean = lightMap.getOrPut(b) {
        try {
            val a = b.asAndroidBitmap()
            val step = maxOf(1, minOf(a.width, a.height) / 24)
            var sum = 0.0; var n = 0
            var y = 0
            while (y < a.height) {
                var x = 0
                while (x < a.width) {
                    val c = a.getPixel(x, y)
                    if ((c ushr 24) > 96) {
                        val r = (c shr 16) and 0xff; val g = (c shr 8) and 0xff; val bl = c and 0xff
                        sum += 0.299 * r + 0.587 * g + 0.114 * bl; n++
                    }
                    x += step
                }
                y += step
            }
            n > 0 && sum / n > 185
        } catch (_: Exception) { false }
    }

    private fun key(url: String) = MessageDigest.getInstance("MD5").digest(url.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun decode(b: ByteArray?): ImageBitmap? = try {
        b?.let { if (isSvg(it)) svgBitmap(it) else BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() }
    } catch (_: Exception) { null }

    private fun isSvg(b: ByteArray): Boolean {
        val head = String(b, 0, minOf(b.size, 1024), Charsets.UTF_8).trimStart('\uFEFF', ' ', '\n', '\r', '\t')
        return head.startsWith("<svg") || ((head.startsWith("<?xml") || head.startsWith("<!")) && head.contains("<svg"))
    }

    /** SVG → 位图（AndroidSVG）：按 viewBox 等比渲染，长边 [px] 像素 */
    private fun svgBitmap(b: ByteArray, px: Int = 128): ImageBitmap? {
        val svg = SVG.getFromString(String(b, Charsets.UTF_8))
        val vb = svg.documentViewBox
        val w0 = vb?.width()?.takeIf { it > 0f } ?: svg.documentWidth.takeIf { it > 0f } ?: px.toFloat()
        val h0 = vb?.height()?.takeIf { it > 0f } ?: svg.documentHeight.takeIf { it > 0f } ?: px.toFloat()
        if (vb == null) svg.setDocumentViewBox(0f, 0f, w0, h0)
        // 根 <svg> 自带 width/height（如 512）时会按原尺寸绘制，只露出左上角；改成 100% 让它缩放填满视口
        svg.setDocumentWidth("100%"); svg.setDocumentHeight("100%")
        val k = px / maxOf(w0, h0)
        val w = maxOf(1, Math.round(w0 * k)); val h = maxOf(1, Math.round(h0 * k))
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        svg.renderToCanvas(Canvas(bmp), RenderOptions().viewPort(0f, 0f, w.toFloat(), h.toFloat()))
        return bmp.asImageBitmap()
    }

    suspend fun load(ctx: Context, url: String): ImageBitmap? {
        mem[url]?.let { return it }
        val dir = File(ctx.cacheDir, "icons").apply { mkdirs() }
        val f = File(dir, key(url))
        val failF = File(dir, key(url) + ".fail")
        failed[url]?.let { if (System.currentTimeMillis() - it < 120_000L) return null }
        return withContext(Dispatchers.IO) {
            slots.withPermit {
                mem[url]?.let { return@withPermit it }
                if (failF.exists()) failF.delete()
                var bmp: ImageBitmap? = if (f.exists()) decode(f.readBytes()) else null
                if (bmp == null) {
                    var bytes: ByteArray? = null
                    if (url.startsWith("data:image/")) {
                        bytes = try { Base64.decode(url.substringAfter(","), Base64.DEFAULT) } catch (_: Exception) { null }
                    } else if (url.startsWith("http://") || url.startsWith("https://")) {
                        bytes = try { download(url) } catch (_: Exception) { null }
                        if (decode(bytes) == null) bytes = try { Root.iconData(url) } catch (_: Exception) { null }
                    }
                    bmp = decode(bytes)
                    if (bmp != null && bytes != null && !url.startsWith("data:")) try { f.writeBytes(bytes) } catch (_: Exception) { }
                }
                if (bmp != null) mem[url] = bmp
                else failed[url] = System.currentTimeMillis()
                bmp
            }
        }
    }

    private fun download(url: String): ByteArray? {
        val c = URL(url).openConnection() as HttpURLConnection
        return try {
            c.connectTimeout = 5000
            c.readTimeout = 8000
            c.instanceFollowRedirects = true
            if (c.responseCode !in 200..299) null else c.inputStream.use { it.readBytes() }
        } finally { c.disconnect() }
    }
}

/** 策略组图标；没有 / 加载失败时显示首字（与 web 相同） */
@Composable
fun GroupIcon(name: String, url: String?, size: Dp) {
    val ctx = LocalContext.current
    val valid = url != null && Regex("^(https?:|data:image/)").containsMatchIn(url)
    val cached = remember(url) { if (valid) GroupIcons.peek(url!!) else null }
    val bmp by produceState(cached, url) {
        if (valid && value == null) value = GroupIcons.load(ctx, url!!)
    }
    val style = IconStyle.mode
    val shape = if (style == "circle") CircleShape else RoundedCornerShape(size * 0.3f)
    val bare = style == "plain"
    Box(
        Modifier.size(size).then(if (bare) Modifier else Modifier.clip(shape).background(Beige)),
        contentAlignment = Alignment.Center,
    ) {
        val b = bmp
        val inner = when (style) { "plain" -> 0.92f; "circle" -> 0.6f; else -> 0.72f }
        // 已在缓存里的图标直接画出（不做入场动画），避免浮层和原卡片之间闪一下
        val m = Modifier.size(size * inner).let { if (cached == null) it.enterRise(0, 220, 0.dp) else it }
        if (b != null) Image(
            b, null, m, contentScale = ContentScale.Fit,
            colorFilter = when {
                style == "mono" -> ColorFilter.tint(Ink)
                // 浅色模式下的白色 / 浅灰图标：按比例压暗（保留明暗层次），否则在白卡片上看不见
                !ThemeState.dark && GroupIcons.isLight(b) -> ColorFilter.colorMatrix(ColorMatrix(floatArrayOf(
                    0.32f, 0f, 0f, 0f, 0f,
                    0f, 0.32f, 0f, 0f, 0f,
                    0f, 0f, 0.32f, 0f, 0f,
                    0f, 0f, 0f, 1f, 0f,
                )))
                else -> null
            },
        )
        else Text(
            (name.replace(Regex("[^\\w\\u4e00-\\u9fa5]"), "").take(1).ifEmpty { "?" }).uppercase(),
            color = if (bare) Ink else Muted, fontWeight = FontWeight.Black, fontSize = (size.value * (if (bare) 0.5f else 0.38f)).sp,
        )
    }
}

/** 出口 IP 国旗（圆形，HatScripts/circle-flags SVG，走 GroupIcons 缓存）；国家代码无效或加载失败时不显示 */
@Composable
fun ExitFlag(cc: String?, size: Dp, modifier: Modifier = Modifier) {
    val code = cc?.trim()?.lowercase()?.takeIf { Regex("^[a-z]{2}$").matches(it) }
    if (code != null) {
        val ctx = LocalContext.current
        val url = "https://hatscripts.github.io/circle-flags/flags/$code.svg"
        val bmp by produceState(GroupIcons.peek(url), url) {
            if (value == null) value = GroupIcons.load(ctx, url)
        }
        bmp?.let { Image(it, code.uppercase(), modifier.size(size).clip(CircleShape), contentScale = ContentScale.Crop) }
    }
}

/** 策略组图标样式：圆角方形 / 圆形 / 无底 / 单色 / 隐藏 */
object IconStyle {
    val OPTIONS = listOf("square" to "方形", "circle" to "圆形", "plain" to "无底", "mono" to "单色", "none" to "隐藏")
    var mode by mutableStateOf(runCatching { Prefs.get("px.icon") }.getOrNull() ?: "square")
        private set
    val show get() = mode != "none"
    fun set(m: String) { mode = m; Prefs.set("px.icon", m) }
}
