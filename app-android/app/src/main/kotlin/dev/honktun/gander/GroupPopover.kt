package dev.honktun.gander

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.foundation.basicMarquee
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.TransformOrigin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

/** 只露出左上角 w×h 的圆角矩形（随进度每帧换一个实例，graphicsLayer 会重算轮廓） */
private data class PartShape(val x: Float, val w: Float, val h: Float, val r: Float) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline =
        Outline.Rounded(RoundRect(x, 0f, x + w.coerceAtLeast(0f), h.coerceAtLeast(0f), CornerRadius(r)))
}

/**
 * 策略组浮层（容器变形）：点按策略组卡片，卡片本身「长大」成浮在页面上的节点面板，背景压暗；
 * 关闭时面板缩回原卡片的位置。全部在绘制阶段读进度（背景圆角矩形插值 + 内容裁剪），不逐帧重排。
 */
object PxPop {
    /** 节点订阅浮层的 key 前缀（与策略组名区分） */
    const val PROV = "\u0001sub:"
    fun isProv(g: String) = g.startsWith(PROV)
    var group by mutableStateOf<String?>(null)
        private set
    var visible by mutableStateOf(false)
        private set
    /** 来源卡片在根坐标系里的位置；列表滚动时由卡片自己更新 */
    var origin by mutableStateOf(Rect.Zero)
    var query by mutableStateOf("")
        private set

    /** 展开进度（0 = 原卡片，1 = 面板）；原卡片也读它来做交叉淡化 */
    val prog = Animatable(0f)
    /** 景深进度（0 = 页面正常，1 = 页面压暗并退后）：独立于 prog，切换策略组时不会跟着几何进度跳变 */
    val depth = Animatable(0f)
    /** 页面退后的最大缩放量 */
    const val RECEDE = 0.035f
    /** 页面中心（根坐标）：页面退后时以它为缩放中心，宿主量好后写入 */
    internal var pageCenter = Offset.Zero
    /** 切换到另一个策略组：几何进度要从 0 重新开始，否则新面板会从上一个的半途尺寸冒出来 */
    internal var restart = false

    /** 宿主在根坐标里的偏移：宿主常驻（不随浮层销毁），第一次打开的第一帧也不会因为偏移未量好而错位 */
    internal var hostOff by mutableStateOf(Offset.Zero)

    /** 收起阶段：景深不再单独跑一条动画，而是按几何进度等比推导，三者（外框、内容、遮罩）同一帧归零 */
    private var closing by mutableStateOf(false)
    private var closeDepth = 1f
    private var closeProg = 1f
    internal fun beginClose() {
        closeDepth = depth.value; closeProg = prog.value.coerceAtLeast(0.0001f); closing = true
    }
    internal suspend fun endClose() { closing = false; depth.snapTo(0f) }
    /** 中途重新打开：把推导出的景深落回 depth，从当前值继续 */
    internal suspend fun resumeDepth() { if (closing) { val v = depthNow(); closing = false; depth.snapTo(v) } }

    /** 当前景深（压暗 / 退后都读它） */
    fun depthNow(): Float =
        if (closing) (closeDepth * (prog.value / closeProg)).coerceIn(0f, 1f) else depth.value.coerceIn(0f, 1f)

    fun pageScale(): Float = 1f - RECEDE * depthNow()

    /** 卡片在根坐标里的矩形 → 去掉页面退后的缩放（面板里统一按未缩放坐标算，绘制时再套当前缩放） */
    private fun unscale(r: Rect): Rect {
        val s = pageScale(); if (s == 1f) return r
        val c = pageCenter
        return Rect(c.x + (r.left - c.x) / s, c.y + (r.top - c.y) / s, c.x + (r.right - c.x) / s, c.y + (r.bottom - c.y) / s)
    }

    /** 卡片位置变化时更新来源矩形；浮层开着时页面在缩放，量到的是缩放后的值，忽略 */
    fun track(g: String, r: Rect) { if (group == g && depth.value == 0f) origin = r }

    /**
     * 原卡片的透明度：硬交接，不做交叉淡化。
     * 浮层存在期间（group == g）原卡片始终完全隐藏；收起动画彻底结束后 done() 把 group 置空，
     * 同一帧里浮层停止绘制、原卡片恢复为 1 —— 两者从不同时半透明叠在一起，所以不会闪。
     */
    fun cardAlpha(g: String): Float = if (group == g) 0f else 1f

    fun open(g: String, from: Rect, q: String) {
        if (group != null && group != g) restart = true
        origin = unscale(from); query = q; group = g; visible = true
    }
    fun close() { visible = false }
    internal fun done() { if (!visible) group = null }
}

private fun mix(a: Float, b: Float, t: Float) = a + (b - a) * t
private fun mixRect(a: Rect, b: Rect, t: Float) =
    Rect(mix(a.left, b.left, t), mix(a.top, b.top, t), mix(a.right, b.right, t), mix(a.bottom, b.bottom, t))
/** 以 c 为中心缩放矩形（页面退后时原卡片的实际位置） */
private fun scaleRect(r: Rect, s: Float, c: Offset) =
    if (s == 1f) r else Rect(c.x + (r.left - c.x) * s, c.y + (r.top - c.y) * s, c.x + (r.right - c.x) * s, c.y + (r.bottom - c.y) * s)
private fun ease(t: Float) = t.coerceIn(0f, 1f).let { it * it * (3f - 2f * it) }

/** 开合节奏：打开轻微过冲后落定，关闭无回弹；两段都用弹簧，中途反向时保留速度，不会顿一下 */
private val OpenSpec = spring<Float>(dampingRatio = 0.84f, stiffness = 340f, visibilityThreshold = 0.001f)
private val CloseSpec = spring<Float>(dampingRatio = 1f, stiffness = 460f, visibilityThreshold = 0.001f)
private val DepthIn = spring<Float>(dampingRatio = 1f, stiffness = 260f, visibilityThreshold = 0.002f)

/** 页面层：浮层打开时轻微退后（缩小），和压暗一起形成景深；只在绘制阶段读进度 */
fun Modifier.popoverRecede(): Modifier = graphicsLayer {
    val s = PxPop.pageScale()
    scaleX = s; scaleY = s
}

@Composable
fun GroupPopoverHost(vm: AppVm) {
    // 宿主常驻只负责量位置；没有浮层时什么都不画、不拦截触摸
    Box(Modifier.fillMaxSize().onGloballyPositioned {
        val off = it.positionInRoot()
        PxPop.hostOff = off
        PxPop.pageCenter = off + Offset(it.size.width / 2f, it.size.height / 2f)
    }) {
        val g = PxPop.group
        if (g != null) PopoverBody(vm, g)
    }
}

@Composable
private fun PopoverBody(vm: AppVm, g: String) {
    val visible = PxPop.visible
    val opening = visible
    val prog = PxPop.prog
    var contentH by remember(g) { mutableStateOf(0f) }
    LaunchedEffect(g, visible) {
        if (visible) {
            // 切换策略组：新面板从它自己的卡片起步（景深不重置，背景保持压暗，不闪）
            if (PxPop.restart) { PxPop.restart = false; prog.snapTo(0f) }
            PxPop.resumeDepth()
            // 先等内容量好真实高度再起动画，避免中途目标变化导致整体跳一下
            withTimeoutOrNull(48) { snapshotFlow { contentH }.first { it > 0f } }
            coroutineScope {
                launch { PxPop.depth.animateTo(1f, if (Motion.on) DepthIn else snap()) }
                prog.animateTo(1f, if (Motion.on) OpenSpec else snap())
            }
        } else {
            // 只跑一条几何动画；遮罩和页面退后按它等比推导（depthNow），保证同一帧结束
            PxPop.beginClose()
            prog.animateTo(0f, if (Motion.on) CloseSpec else snap())
            prog.snapTo(0f)
            // 动画已完全结束（面板此刻与原卡片逐像素重合）：同一帧里收掉浮层、恢复原卡片
            PxPop.endClose()
            PxPop.done()
        }
    }
    BackHandler(enabled = visible) { PxPop.close() }

    val d = LocalDensity.current
    val hostOff = PxPop.hostOff
    val navPx = with(d) { navClearance().toPx() }
    val p = vm.P[g]
    val prov = PxPop.isProv(g)
    val members = if (prov) nodeSubs(vm.providers).firstOrNull { it.name == provName(g) }?.proxies?.map { it.name }.orEmpty()
                  else vm.members(g, PxPop.query.trim().lowercase())

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val w = constraints.maxWidth.toFloat()
        val h = constraints.maxHeight.toFloat()
        val pad = with(d) { Dim.Page.toPx() }
        val r0 = with(d) { Dim.CardRadius.toPx() }
        val r1 = with(d) { 26.dp.toPx() }
        val rows = ((members.size + 1) / 2).coerceAtLeast(1)
        val wantH = with(d) { (72.dp + 72.dp * rows + 14.dp + (if (prov) 50.dp else 0.dp)).toPx() }
        val bottomLimit = h - navPx + with(d) { 40.dp.toPx() }
        val maxH = minOf(h * 0.72f, bottomLimit - pad).coerceAtLeast(with(d) { 220.dp.toPx() })
        val o = PxPop.origin.translate(-hostOff)
        val src0 = if (o.width <= 0f) Rect(pad, h / 3f, w - pad, h / 3f + with(d) { 62.dp.toPx() }) else o
        val center = Offset(w / 2f, h / 2f)
        // 原卡片此刻在屏幕上的真实位置（页面正在退后）：t=0 时面板仍与它逐像素重合
        fun src(): Rect = scaleRect(src0, PxPop.pageScale(), center)
        // 展开方向跟着卡片所在的角走：左列向右、右列向左；上半部向下、下半部向上
        val fromRight = src0.center.x > w / 2f + 1f
        val growUp = src0.center.y > (pad + bottomLimit) / 2f
        val e = with(d) { 6.dp.toPx() }
        // 目标矩形只在布局/绘制阶段读取：量到真实高度时不会让整个浮层重组（下方卡片向上长时不再卡一下）
        fun tgt(): Rect {
            val tH = (if (contentH > 0f) contentH else wantH).coerceAtMost(maxH)
            val tTop = (if (growUp) src0.bottom + e - tH else src0.top - e).coerceIn(pad, (bottomLimit - tH).coerceAtLeast(pad))
            return Rect(pad, tTop, w - pad, tTop + tH)
        }
        // 几何插值：t 可能因过冲略大于 1，矩形跟着轻微外扩，到位后回落
        // 下限钳到 0：收尾时矩形绝不会比原卡片更小，最后一帧正好落在原卡片上
        fun cur(t: Float): Rect = mixRect(src(), tgt(), t.coerceAtLeast(0f))
        fun rad(t: Float): Float = mix(r0 * PxPop.pageScale(), r1, t.coerceIn(0f, 1f))
        val tW = w - 2 * pad
        val narrow = src0.width < (w - 2 * pad) * 0.8f
        // 头部高度 = 原卡片高度：t=0 时头部与原卡片逐像素重合
        val headH = if (o.height > 0f) with(d) { o.height.toDp() } else 68.dp
        val dark = ThemeState.dark

        // 面板全程不透明（不做 alpha 交叉淡化）：半透明叠加会让面板和原卡片同时变淡、露出背景，就是收尾那一下闪；
        // 另外 alpha<1 会让 graphicsLayer 走离屏合成，文字抗锯齿和直接绘制不同，交接时也会“跳”一下
        // 压暗背景，点按关闭
        // 宿主在 statusBarsPadding 里面：往上多画一截，把状态栏也一起压暗（否则顶部一条是亮的）
        val sbPx = WindowInsets.statusBars.getTop(d).toFloat()
        Box(
            // 不用 graphicsLayer(alpha)：半透明时会开离屏层并裁到自身边界，状态栏那截在动画中被裁掉（先亮后暗）。
            // 直接把进度乘进颜色透明度里画。
            Modifier.fillMaxSize()
                .drawBehind {
                    val up = maxOf(sbPx, hostOff.y)
                    // 跟景深进度走（不跟几何进度）：切换策略组时背景保持压暗，开合时比面板稍慢、更柔和
                    val a = (if (dark) 0.5f else 0.3f) * ease(PxPop.depthNow())
                    drawRect(Color.Black.copy(alpha = a), Offset(0f, -up), Size(size.width, size.height + up))
                }
                .pointerInput(Unit) { detectTapGestures { PxPop.close() } },
        )
        // 面板底：从卡片矩形插值到目标矩形，圆角同步放大，带一层柔和投影
        Box(
            Modifier.fillMaxSize().drawBehind {
                val t = prog.value
                val r = cur(t)
                val cr = CornerRadius(rad(t))
                val sh = ease(t)
                drawRoundRect(Color.Black.copy(alpha = 0.06f * sh), Offset(r.left, r.top + 10.dp.toPx() * sh), r.size, cr)
                drawRoundRect(Color.Black.copy(alpha = 0.05f * sh), Offset(r.left, r.top + 3.dp.toPx() * sh), r.size, cr)
                drawRoundRect(Card, r.topLeft, r.size, cr)
                if (dark) drawRoundRect(Color.White.copy(alpha = 0.08f * sh), r.topLeft, r.size, cr, style = Stroke(1.dp.toPx()))
            },
        )
        // 内容：按最终尺寸排版，整体跟着当前矩形的左上角走（右侧卡片向左长、下方卡片向上长），
        // 并裁到当前矩形里；头部从第一帧就可见，所以不会出现空白卡片，也不会错位叠字
        Box(
            Modifier
                .offset { tgt().let { IntOffset(it.left.roundToInt(), it.top.roundToInt()) } }
                .width(with(d) { tW.toDp() })
                .heightIn(max = with(d) { maxH.toDp() })
                .onSizeChanged { contentH = it.height.toFloat() }
                .graphicsLayer {
                    val t = prog.value
                    val r = cur(t)
                    // 节点区锚在卡片那一侧，只往外“揭开”，不横向滑动
                    translationX = if (fromRight) r.right - tgt().right else r.left - tgt().left
                    translationY = r.top - tgt().top
                    // 裁剪框必须和当前矩形重合：右列从右侧开始的那一段，左列从左侧
                    // 裁剪框与面板底逐像素一致（同一个 cur / rad），内容不会探出圆角或被错位切掉
                    shape = PartShape(if (fromRight) tW - r.width else 0f, r.width, r.height, rad(t))
                    clip = true
                }
                .pointerInput(Unit) { detectTapGestures { } },
        ) {
            Column(Modifier.fillMaxWidth()) {
                // 节点订阅：头部与原卡片同内容同高度，下面多一行操作
                if (prov) {
                    ProvPanelHead(vm, g, headH) { prog.value }
                    ProvPanelActions(vm, g, Modifier.graphicsLayer { alpha = ease(if (opening) (prog.value - 0.3f) / 0.45f else (prog.value - 0.62f) / 0.3f) })
                } else
                // 头部：再点一次（原卡片的位置）就收回
                Row(
                    Modifier.fillMaxWidth().height(headH)
                        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { PxPop.close() }
                        .padding(horizontal = if (narrow) 12.dp else Dim.RowPadH),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // 图标 + 名称贴着当前矩形的左边走，和原卡片对齐
                    val hx = Modifier.graphicsLayer {
                        val r = cur(prog.value)
                        translationX = (r.left - tgt().left) - (if (fromRight) r.right - tgt().right else r.left - tgt().left)
                    }
                    // 名称区：占满头部剩余宽度，但实际排版宽度随几何进度从“原卡片内宽”插值到“全部可用宽度”。
                    // t=0 时与原卡片逐像素一致（交接不闪）；展开后名称有整行可用，不再被卡片宽度截断。
                    // 只在 layout 阶段读进度，不触发重组。
                    val nameStartPx = if (narrow && o.width > 0f) o.width - with(d) { 24.dp.toPx() } else -1f
                    val growName = Modifier.layout { m, c ->
                        val full = c.maxWidth
                        val wPx = if (nameStartPx <= 0f || full == Constraints.Infinity) full
                                  else mix(nameStartPx, full.toFloat(), prog.value.coerceIn(0f, 1f)).roundToInt().coerceIn(0, full)
                        val pl = m.measure(Constraints.fixedWidth(wPx).copy(minHeight = c.minHeight, maxHeight = c.maxHeight))
                        layout(full, pl.height) { pl.place(0, 0) }
                    }
                    // 完全展开后仍放不下的超长名称：自动横向滚动完整展示（不换行，头部高度保持与原卡片一致，不影响开合几何）
                    // derivedStateOf：只在越过阈值时重组一次，不会每帧重组
                    val settled by remember { derivedStateOf { PxPop.visible && PxPop.prog.value >= 0.995f } }
                    val mq = if (settled && Motion.on) Modifier.basicMarquee(iterations = Int.MAX_VALUE, initialDelayMillis = 900, repeatDelayMillis = 1600) else Modifier
                    val ov = if (settled) TextOverflow.Clip else TextOverflow.Ellipsis
                    Row(hx.weight(1f).then(growName), verticalAlignment = Alignment.CenterVertically) {
                    // 头部和原卡片用完全相同的尺寸、字号、内边距与高度，收回时文字图标落在原位，不会跳
                    if (narrow) {
                        if (IconStyle.show) { GroupIcon(g, p?.icon, 38.dp); SpacerW(10.dp) }
                        Column(Modifier.weight(1f)) {
                            Text(g, mq, color = Ink, fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = ov)
                            // 延迟数字随右上角胶囊淡入而淡出，避免展开后重复显示
                            TileSub(p?.now ?: p?.type ?: "", vm.delayOf(g), mq) { 1f - ((prog.value - 0.25f) / 0.5f).coerceIn(0f, 1f) }
                        }
                    } else {
                        if (IconStyle.show) { GroupIcon(g, p?.icon, Dim.Badge); SpacerW(12.dp) }
                        Column(Modifier.weight(1f)) {
                            Text(g, mq, color = Ink, fontSize = Type.CardTitle, fontWeight = FontWeight.Bold, maxLines = 1, overflow = ov)
                            Text((p?.type ?: "") + " · " + (p?.now ?: "—"), mq, color = Gray, fontSize = 12.sp, maxLines = 1, overflow = ov)
                        }
                    }
                    }
                    SpacerW(8.dp)
                    // 延迟胶囊贴着当前矩形的右边走；小卡片没有它，所以随展开淡入
                    Box(Modifier.graphicsLayer {
                        val t = prog.value
                        val r = cur(t)
                        translationX = (r.right - tgt().right) - (if (fromRight) r.right - tgt().right else r.left - tgt().left)
                        alpha = if (narrow) ((t - 0.25f) / 0.5f).coerceIn(0f, 1f) else 1f
                    }) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            DelayPill(vm.delayOf(g))
                            // 列表样式：箭头朝下（展开），打开后转成朝上（收起）
                            if (!narrow) {
                                SpacerW(6.dp)
                                Icon(Glyph.Chevron, "收起", Modifier.size(18.dp).graphicsLayer { rotationZ = 90f + 180f * prog.value.coerceIn(0f, 1f) }, tint = Gray)
                            }
                        }
                    }
                }
                if (members.isEmpty()) {
                    Text(
                        if (PxPop.query.isNotBlank()) "没有匹配的节点" else "没有节点",
                        Modifier.padding(Dim.RowPadH).graphicsLayer { alpha = ease(if (opening) (prog.value - 0.4f) / 0.5f else (prog.value - 0.62f) / 0.3f) },
                        color = Gray, fontSize = Type.Body,
                    )
                } else {
                    // 全部节点：两列，所有卡片统一高度（取最高那张），超出最大高度时可滚动
                    Box(
                        Modifier.fillMaxWidth().weight(1f, fill = false)
                            .verticalScroll(rememberScrollState())
                            .padding(start = 12.dp, end = 12.dp, bottom = 14.dp),
                    ) {
                        androidx.compose.ui.layout.Layout(
                            content = {
                                members.forEachIndexed { i, n ->
                                    // 打开：等外框长到一半多再交错淡入 + 上浮 + 微放大；
                                    // 关闭：在外框收窄、裁到它们之前就整体淡出并向头部收拢，不会出现被切掉一半的节点卡
                                    val stag = if (Motion.full) 0.03f * minOf(i, 8) else 0f
                                    NodeCard(
                                        vm, g, n, p?.testUrl,
                                        Modifier.graphicsLayer {
                                            val t = prog.value
                                            val k = if (opening) ease((t - 0.38f - stag) / 0.42f)
                                                    else ease((t - 0.62f) / 0.3f)
                                            alpha = k
                                            val s = 0.94f + 0.06f * k
                                            scaleX = s; scaleY = s
                                            transformOrigin = TransformOrigin(if (fromRight) 1f else 0f, 0f)
                                            translationY = (1f - k) * (if (opening) 8.dp.toPx() else -6.dp.toPx())
                                        },
                                        nameLines = 3,
                                    )
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) { ms, c ->
                            val gap = 8.dp.roundToPx()
                            val w = ((c.maxWidth - gap) / 2).coerceAtLeast(0)
                            val h = ms.maxOfOrNull { it.maxIntrinsicHeight(w) } ?: 0
                            val ps = ms.map { it.measure(Constraints.fixed(w, h)) }
                            val rows = (ps.size + 1) / 2
                            val total = (rows * h + (rows - 1).coerceAtLeast(0) * gap).coerceAtLeast(0)
                            layout(c.maxWidth, total) {
                                ps.forEachIndexed { i, pl -> pl.place((i % 2) * (w + gap), (i / 2) * (h + gap)) }
                            }
                        }
                    }
                }
            }
        }
    }
}
