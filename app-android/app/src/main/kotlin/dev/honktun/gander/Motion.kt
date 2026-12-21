package dev.honktun.gander

import android.app.Activity
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import androidx.compose.animation.core.tween as coreTween
import androidx.compose.animation.core.spring
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.rememberUpdatedState
import kotlinx.coroutines.launch

/**
 * 动效系统：移植自 webroot/css/motion.css + app.css/bento.css 的动画，以及 app.js 的 Motion 档位与掉帧守卫。
 *
 * 档位（设置 →「动画效果」）：
 *  - full（标准）：全部动效
 *  - lite（精简）：保留过渡（切页、开关、分段滑块、手风琴、弹层、按压），关掉装饰性的循环 / 交错 / 新行入场（同 web .motion-lite）
 *  - off（关闭）：所有动画瞬间完成；仅加载转圈保留（同 web .motion-off）
 * 系统「移除动画」（动画时长缩放 = 0）时按 off 处理；其他缩放值由 Compose 自己乘到时长上。
 * 只动 transform / alpha：动画值都在 graphicsLayer / draw 阶段读取，不触发整页重组。
 */
object Motion {
    // motion.css 的时长与缓动
    const val FAST = 160
    const val BASE = 280
    const val SLOW = 420
    val EaseOut = CubicBezierEasing(0.22f, 1f, 0.36f, 1f)
    val EaseInOut = CubicBezierEasing(0.65f, 0f, 0.35f, 1f)
    val EaseIn = CubicBezierEasing(0.4f, 0f, 1f, 1f)
    val EaseSpring = CubicBezierEasing(0.34f, 1.36f, 0.64f, 1f)

    /** 系统「移除动画」/ 动画时长缩放为 0 */
    var systemReduce by mutableStateOf(false)

    // 只有开 / 关：开 = 全部动画（旧的「精简」也当作开），不随系统或掉帧自动关闭
    val tier: String get() = if (ThemeState.motion == "off") "off" else "full"
    /** 有过渡动画（full / lite） */
    val on: Boolean get() = tier != "off"
    /** 有装饰动画（只有 full） */
    val full: Boolean get() = tier == "full"

    /** 过渡：off 时瞬间完成 */
    fun <T> tween(ms: Int, easing: Easing = EaseOut, delay: Int = 0): FiniteAnimationSpec<T> =
        if (on) coreTween(ms, delay, easing) else snap()

    /** 装饰：只有 full 档位动 */
    fun <T> decor(ms: Int, easing: Easing = EaseOut, delay: Int = 0): FiniteAnimationSpec<T> =
        if (full) coreTween(ms, delay, easing) else snap()

    // ---- 系统动画缩放（prefers-reduced-motion 的安卓对应） ----
    private var observer: ContentObserver? = null

    fun readSystem(act: Activity) {
        val s = try { Settings.Global.getFloat(act.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) } catch (_: Exception) { 1f }
        systemReduce = s == 0f
    }

    fun observeSystem(act: Activity) {
        readSystem(act)
        if (observer != null) return
        val o = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) { readSystem(act) }
        }
        try {
            act.contentResolver.registerContentObserver(Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, o)
            observer = o
        } catch (_: Exception) { }
    }

    fun stopObserving(act: Activity) {
        observer?.let { try { act.contentResolver.unregisterContentObserver(it) } catch (_: Exception) { } }
        observer = null
    }
}

/** M3 组件（底部弹层等）的动效跟随档位：off 时瞬间完成，否则用 web 的时长 / 缓动 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
object GanderMotionScheme : MotionScheme {
    override fun <T> defaultSpatialSpec(): FiniteAnimationSpec<T> = Motion.tween(Motion.SLOW, Motion.EaseOut)
    override fun <T> fastSpatialSpec(): FiniteAnimationSpec<T> = Motion.tween(Motion.BASE, Motion.EaseOut)
    override fun <T> slowSpatialSpec(): FiniteAnimationSpec<T> = Motion.tween(500, Motion.EaseOut)
    override fun <T> defaultEffectsSpec(): FiniteAnimationSpec<T> = Motion.tween(220, Motion.EaseOut)
    override fun <T> fastEffectsSpec(): FiniteAnimationSpec<T> = Motion.tween(Motion.FAST, Motion.EaseOut)
    override fun <T> slowEffectsSpec(): FiniteAnimationSpec<T> = Motion.tween(320, Motion.EaseOut)
}

// ======================= 按压反馈（:active { transform: scale(..) }） =======================

/** 按下时缩小到 [scale]（graphicsLayer，不重组内容） */
fun Modifier.pressScale(src: InteractionSource, scale: Float): Modifier = composed {
    val pressed by src.collectIsPressedAsState()
    val s = animateFloatAsState(if (pressed && Motion.on) scale else 1f, Motion.tween(if (pressed) 140 else Motion.FAST, Motion.EaseOut), label = "press")
    Modifier.graphicsLayer { scaleX = s.value; scaleY = s.value }
}

/** 按压缩放 + 裁剪 + 底色（可平滑过渡）+ 点击（带水波纹） */
fun Modifier.pressable(
    shape: Shape,
    color: Color,
    scale: Float,
    enabled: Boolean = true,
    animateColor: Boolean = false,
    onClick: () -> Unit,
): Modifier = composed {
    val src = remember { MutableInteractionSource() }
    val bg = if (animateColor) {
        val c = animateColorAsState(color, Motion.tween(220), label = "bg")
        Modifier.drawBehind { drawRect(c.value) }
    } else Modifier.background(color)
    Modifier.pressScale(src, scale).clip(shape).then(bg)
        .clickable(interactionSource = src, indication = LocalIndication.current, enabled = enabled, onClick = onClick)
}

// ======================= 入场：.view>* riseIn 交错 / sheet>* riseIn =======================

private val RISE_DELAY = intArrayOf(0, 35, 70, 100, 125, 145)
private const val RISE_MS = 360f
private const val RISE_END = 360f + 145f

/** 页面入场时钟：full 档位从 0 走到 RISE_END（ms），其他档位直接在终点 */
@Composable
fun rememberEnterClock(): Animatable<Float, AnimationVector1D> {
    val a = remember { Animatable(if (Motion.full) 0f else RISE_END) }
    LaunchedEffect(Unit) { if (a.value < RISE_END) a.animateTo(RISE_END, coreTween(RISE_END.toInt(), 0, LinearEasing)) }
    return a
}

fun riseProgress(clock: Float, index: Int): Float {
    val d = RISE_DELAY[index.coerceIn(0, RISE_DELAY.lastIndex)]
    return Motion.EaseOut.transform(((clock - d) / RISE_MS).coerceIn(0f, 1f))
}

/** 第 [index] 个块按页面时钟淡入上浮 10dp（只在 graphicsLayer 读时钟） */
fun Modifier.riseIn(clock: Animatable<Float, AnimationVector1D>, index: Int): Modifier = graphicsLayer {
    val p = riseProgress(clock.value, index)
    alpha = p
    translationY = (1f - p) * 10.dp.toPx()
}

/**
 * 竖向排列的页面主体，直接子项按 web 的 .view>* 规则交错入场（0/35/70/100/125/145ms，360ms ease-out，上浮 10dp）。
 * 子项放在各自的图层里，动画只改图层属性，不重新测量也不重组。
 */
@Composable
fun RiseColumn(modifier: Modifier = Modifier, spacing: Dp = 0.dp, content: @Composable () -> Unit) {
    val clock = rememberEnterClock()
    Layout(content, modifier) { measurables, constraints ->
        val c = constraints.copy(minWidth = 0, minHeight = 0)
        val gap = spacing.roundToPx()
        val ps = measurables.map { it.measure(c) }
        val w = if (constraints.hasBoundedWidth) constraints.maxWidth else (ps.maxOfOrNull { it.width } ?: 0)
        val h = ps.sumOf { it.height } + gap * (ps.size - 1).coerceAtLeast(0)
        layout(w.coerceAtLeast(constraints.minWidth), h.coerceIn(constraints.minHeight, constraints.maxHeight)) {
            var y = 0
            ps.forEachIndexed { i, p ->
                p.placeWithLayer(0, y) {
                    val pr = riseProgress(clock.value, i)
                    alpha = pr
                    translationY = (1f - pr) * 10.dp.toPx()
                }
                y += p.height + gap
            }
        }
    }
}

/** 一次性入场：淡入 + 上浮（弹层内容 .sheet.show>*：420ms，延迟 60ms；仅 full） */
fun Modifier.enterRise(delayMs: Int = 60, durMs: Int = Motion.SLOW, dy: Dp = 10.dp): Modifier = composed {
    val a = remember { Animatable(if (Motion.full) 0f else 1f) }
    LaunchedEffect(Unit) { if (a.value < 1f) a.animateTo(1f, coreTween(durMs, delayMs, Motion.EaseOut)) }
    Modifier.graphicsLayer { alpha = a.value; translationY = (1f - a.value) * dy.toPx() }
}

// ======================= 列表项出现 / 移除 =======================

/** LazyColumn 项：新增淡入、位置变化滑动、移除淡出（.conn.new / .ngrid.enter / 手风琴） */
fun LazyItemScope.listItemMotion(fadeIn: Boolean = true): Modifier = when {
    !Motion.on -> Modifier
    else -> Modifier.animateItem(
        fadeInSpec = if (fadeIn) coreTween(320, 0, Motion.EaseOut) else null,
        placementSpec = coreTween(Motion.BASE, 0, Motion.EaseOut),
        fadeOutSpec = coreTween(Motion.FAST, 0, Motion.EaseIn),
    )
}

/** 展开 / 收起（.collapsible：grid-rows 0fr→1fr，280ms ease-out） */
@Composable
fun Collapse(visible: Boolean, content: @Composable () -> Unit) {
    AnimatedVisibility(
        visible = visible,
        enter = if (Motion.on) expandVertically(Motion.tween(Motion.BASE), expandFrom = Alignment.Top) + fadeIn(Motion.tween(Motion.BASE)) else EnterTransition.None,
        exit = if (Motion.on) shrinkVertically(Motion.tween(220), shrinkTowards = Alignment.Top) + fadeOut(Motion.tween(Motion.FAST, Motion.EaseIn)) else ExitTransition.None,
    ) { content() }
}

// ======================= 数值变化 / 循环 / 抖动 =======================

/** 值变化时淡入 + 上浮 4dp（.d.fresh / .dpill.fresh：numIn 360ms）；首次显示不动 */
fun Modifier.freshOnChange(key: Any?, from: Float = 0f): Modifier = composed {
    val a = remember { Animatable(1f) }
    val prev = remember { arrayOf(key) }
    LaunchedEffect(key) {
        if (prev[0] != key) {
            prev[0] = key
            if (Motion.on) { a.snapTo(from); a.animateTo(1f, coreTween(360, 0, Motion.EaseOut)) }
        }
    }
    Modifier.graphicsLayer {
        alpha = a.value
        val k = ((a.value - from) / (1f - from).coerceAtLeast(0.01f)).coerceIn(0f, 1f)
        translationY = (1f - k) * 4.dp.toPx()
    }
}

/** 骨架闪烁（.skeleton shimmer 1.2s；精简 / 关闭时不动） */
fun Modifier.shimmer(active: Boolean): Modifier = composed {
    if (!active || !Motion.full) return@composed Modifier
    val t = rememberInfiniteTransition(label = "shimmer")
    val a = t.animateFloat(0.5f, 1f, infiniteRepeatable(coreTween(600, 0, Motion.EaseInOut), RepeatMode.Reverse), label = "shimmerA")
    Modifier.graphicsLayer { alpha = a.value }
}

/** 呼吸透明度循环（节点切换中 nodepend .9s / 电源忙 pwBusy 1s / 测速 boltPulse）；off 时为静态 [rest] */
fun Modifier.pulseAlpha(active: Boolean, min: Float, periodMs: Int, rest: Float = 1f, scaleTo: Float = 1f): Modifier = composed {
    if (!active) return@composed Modifier
    if (!Motion.on) return@composed Modifier.graphicsLayer { alpha = rest }
    val t = rememberInfiniteTransition(label = "pulse")
    val p = t.animateFloat(0f, 1f, infiniteRepeatable(coreTween(periodMs / 2, 0, Motion.EaseInOut), RepeatMode.Reverse), label = "pulseP")
    Modifier.graphicsLayer {
        alpha = 1f - (1f - min) * p.value
        val s = 1f - (1f - scaleTo) * p.value
        scaleX = s; scaleY = s
    }
}

/** 错误条抖动（.shake：180ms × 2，±4dp）；trigger 变化时触发 */
fun Modifier.shake(trigger: Int): Modifier = composed {
    val x = remember { Animatable(0f) }
    LaunchedEffect(trigger) {
        if (trigger > 0 && Motion.on) repeat(2) {
            x.animateTo(0f, keyframes {
                durationMillis = 180
                0f at 0 using Motion.EaseInOut
                -4f at 45 using Motion.EaseInOut
                4f at 135 using Motion.EaseInOut
            })
        }
    }
    Modifier.graphicsLayer { translationX = x.value * density }
}

/** 测速中的闪电图标：透明度 + 缩放脉冲（.bolt-btn.busy boltPulse 900ms） */
@Composable
fun PulsingIcon(icon: ImageVector, tint: Color, modifier: Modifier = Modifier) {
    Icon(icon, null, modifier.pulseAlpha(true, 0.35f, 900, scaleTo = 0.86f), tint = tint)
}

/** 保存成功的勾（.check path stroke-dashoffset 描线 420ms，800ms 后消失）；trigger 递增触发 */
@Composable
fun SuccessCheck(trigger: Int, color: Color, modifier: Modifier = Modifier) {
    var show by remember { mutableStateOf(false) }
    val p = remember { Animatable(0f) }
    LaunchedEffect(trigger) {
        if (trigger <= 0 || !Motion.on) return@LaunchedEffect
        show = true
        p.snapTo(0f)
        p.animateTo(1f, coreTween(Motion.SLOW, 0, Motion.EaseOut))
        delay(380)
        show = false
    }
    if (!show) return
    val path = remember { Path().apply { moveTo(5f, 13f); lineTo(9f, 17f); lineTo(19f, 7f) } }
    val measure = remember { PathMeasure() }
    val seg = remember { Path() }
    Canvas(modifier.size(22.dp)) {
        val k = size.width / 24f
        scale(k, pivot = Offset.Zero) {
            measure.setPath(path, false)
            seg.reset()
            measure.getSegment(0f, measure.length * p.value, seg, true)
            drawPath(seg, color, style = Stroke(width = 3f, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}

// ======================= Toast（toastIn 340ms spring / toastOut 200ms ease-in） =======================

data class ToastMsg(val text: String, val kind: String, val id: Long)

object ToastBus {
    var current by mutableStateOf<ToastMsg?>(null)
    fun show(text: String, kind: String = guess(text)) { current = ToastMsg(text, kind, SystemClock.elapsedRealtimeNanos()) }
    private fun guess(t: String) = when {
        Regex("失败|错误|无法|异常|未能").containsMatchIn(t) -> "err"
        Regex("^请|已存在|未连接|未运行|不能|超时").containsMatchIn(t) -> "warn"
        else -> "ok"
    }
}

@Composable
fun ToastHost(modifier: Modifier = Modifier) {
    val msg = ToastBus.current
    var shown by remember { mutableStateOf<ToastMsg?>(null) }
    val vis = remember { MutableTransitionState(false) }
    val px12 = with(LocalDensity.current) { 12.dp.roundToPx() }
    val px8 = with(LocalDensity.current) { 8.dp.roundToPx() }
    LaunchedEffect(msg?.id) {
        val m = msg ?: return@LaunchedEffect
        if (vis.currentState || vis.targetState) {
            vis.targetState = false
            snapshotFlow { vis.isIdle }.first { it }
        }
        shown = m
        vis.targetState = true
        delay(if (m.text.length > 24) 4500 else 3000)
        vis.targetState = false
    }
    AnimatedVisibility(
        visibleState = vis,
        modifier = modifier,
        enter = if (Motion.on) fadeIn(Motion.tween(340, Motion.EaseSpring)) + slideInVertically(Motion.tween(340, Motion.EaseSpring)) { -px12 } +
            scaleIn(Motion.tween(340, Motion.EaseSpring), initialScale = 0.96f) else EnterTransition.None,
        exit = if (Motion.on) fadeOut(Motion.tween(200, Motion.EaseIn)) + slideOutVertically(Motion.tween(200, Motion.EaseIn)) { -px8 } +
            scaleOut(Motion.tween(200, Motion.EaseIn), targetScale = 0.98f) else ExitTransition.None,
    ) {
        val m = shown ?: return@AnimatedVisibility
        val (icon, tint) = when (m.kind) {
            "err" -> Glyph.Warn to Color(0xFFF07167)
            "warn" -> Glyph.Warn to Color(0xFFE8B13A)
            else -> Glyph.Check to Color(0xFF4ADE80)
        }
        Row(
            Modifier.clip(RoundedCornerShape(16.dp)).background(Color(0xF01F1D1A)).padding(horizontal = 14.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(icon, null, Modifier.size(16.dp), tint = tint)
            SpacerW(8.dp)
            Text(m.text, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, lineHeight = 18.sp)
        }
    }
}


// ======================= 滑动高亮（底栏 / 分段 / 筛选标签 / 开关 共用） =======================

/**
 * 统一的“滑块”节奏：左右两条边各用一根弹簧，前沿（运动方向那一侧）快、后沿稍慢，
 * 移动中轻微拉长、到位后收拢；和策略组浮层的弹簧手感一致。
 * 全部基于 animateFloatAsState / Animatable：目标中途改变时从当前值和当前速度继续，连点不跳、不乱。
 */
object Glide {
    fun lead(threshold: Float = 0.001f) = spring<Float>(dampingRatio = 0.82f, stiffness = 620f, visibilityThreshold = threshold)
    fun trail(threshold: Float = 0.001f) = spring<Float>(dampingRatio = 0.92f, stiffness = 300f, visibilityThreshold = threshold)
    /** 无回弹的状态过渡（颜色 / 描边等），与滑块同速 */
    val settle = spring<Float>(dampingRatio = 1f, stiffness = 520f, visibilityThreshold = 0.002f)

    /** [l, r+1]（索引单位）覆盖第 i 格的比例 0..1 */
    fun cover(l: Float, r: Float, i: Int): Float = (minOf(r + 1f, i + 1f) - maxOf(l, i.toFloat())).coerceIn(0f, 1f)
}

class GlideEdges internal constructor(val left: State<Float>, val right: State<Float>)

/** 等宽格子：以索引为单位的左右边（首帧就在正确位置，无需测量） */
@Composable
fun rememberGlideIndex(index: Float): GlideEdges {
    val last = remember { floatArrayOf(index) }
    val dir = when { index > last[0] -> 1; index < last[0] -> -1; else -> 0 }
    SideEffect { last[0] = index }
    val none = snap<Float>()
    val l = animateFloatAsState(index, if (!Motion.on) none else if (dir < 0) Glide.lead() else Glide.trail(), label = "glideL")
    val r = animateFloatAsState(index, if (!Motion.on) none else if (dir > 0) Glide.lead() else Glide.trail(), label = "glideR")
    return remember(l, r) { GlideEdges(l, r) }
}

/** 不等宽格子：以像素为单位的左右边；目标未测量（NaN）时不动，第一次测到直接落位（不从 0 滑过来） */
class GlidePx internal constructor() {
    internal val l = Animatable(0f)
    internal val r = Animatable(0f)
    internal var ready by mutableStateOf(false)
    val left: Float get() = l.value
    val right: Float get() = r.value
    val isReady: Boolean get() = ready
}

@Composable
fun rememberGlidePx(targetL: Float, targetR: Float): GlidePx {
    val g = remember { GlidePx() }
    val tl = rememberUpdatedState(targetL)
    val tr = rememberUpdatedState(targetR)
    LaunchedEffect(g) {
        snapshotFlow { tl.value to tr.value }.collect { (a, b) ->
            if (a.isNaN() || b.isNaN()) return@collect
            if (!g.ready || !Motion.on) {
                g.l.snapTo(a); g.r.snapTo(b); g.ready = true
                return@collect
            }
            val dir = (a + b) - (g.l.targetValue + g.r.targetValue)
            // 子协程里起动画：新的 animateTo 会接管上一段，并以上一段此刻的速度为初速度
            launch { g.l.animateTo(a, if (dir < 0) Glide.lead(0.5f) else Glide.trail(0.5f)) }
            launch { g.r.animateTo(b, if (dir > 0) Glide.lead(0.5f) else Glide.trail(0.5f)) }
        }
    }
    return g
}
