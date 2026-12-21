package dev.honktun.gander

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.pow
import kotlin.math.roundToInt

/** 策略页的视图：列表（一行一个）/ 小卡片（两列） */
object PxView {
    val OPTIONS = listOf(
        Triple("list", "列表", Glyph.ListView),
        Triple("small", "小卡片", Glyph.GridView),
    )
    var mode by mutableStateOf(runCatching { Prefs.get("px.view") }.getOrNull() ?: "small")
        private set
    fun set(m: String) { mode = m; Prefs.set("px.view", m) }
}

/** 小卡片：图标 + 名称 + 当前节点；点按同样变形成浮层 */
@Composable
internal fun GroupTile(vm: AppVm, g: String, p: Px, modifier: Modifier, onOpen: (Rect) -> Unit) {
    var rect by remember { mutableStateOf(Rect.Zero) }
    val src = remember { MutableInteractionSource() }
    Row(
        modifier
            .onGloballyPositioned { val b = it.boundsInRoot(); rect = b; PxPop.track(g, b) }
            .graphicsLayer { alpha = PxPop.cardAlpha(g) }
            .pressScale(src, 0.96f)
            .clip(RoundedCornerShape(Dim.CardRadius)).background(Card)
            .heightIn(min = 66.dp)
            .clickable(interactionSource = src, indication = LocalIndication.current) { onOpen(rect) }
            .padding(horizontal = 12.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (IconStyle.show) { GroupIcon(g, p.icon, 38.dp); SpacerW(10.dp) }
        Column(Modifier.weight(1f)) {
            Text(g, color = Ink, fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            TileSub(p.now ?: p.type, vm.delayOf(g))
        }
    }
}

/** 小卡片第二行：当前节点 + 右侧延迟数字（与节点卡同样的配色）；浮层头部用同一个，收回时逐像素对齐 */
@Composable
internal fun TileSub(now: String, ms: Int?, textMod: Modifier = Modifier, numAlpha: () -> Float = { 1f }) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(now, Modifier.weight(1f).then(textMod), color = Gray, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (ms != null) {
            SpacerW(6.dp)
            Text(
                if (ms == -1) "直连" else if (ms <= 0) "超时" else ms.toString(),
                Modifier.graphicsLayer { alpha = numAlpha() },
                color = delayColor(ms), fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1,
            )
        }
    }
}
