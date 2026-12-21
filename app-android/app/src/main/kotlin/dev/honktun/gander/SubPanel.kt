package dev.honktun.gander

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// ======================= 节点订阅（proxy-providers）：卡片 + 浮层 =======================
// 卡片点按后和策略组一样「长大」成浮层（GroupPopover 里按 PxPop.PROV 前缀分支）

internal fun provKey(name: String) = PxPop.PROV + name
internal fun provName(key: String) = key.removePrefix(PxPop.PROV)

/** 只要 http / file 订阅；内核自带的 default（Compatible）是配置里的全部节点，不算订阅 */
internal fun nodeSubs(list: List<Provider>?): List<Provider> =
    list.orEmpty().filter { it.vehicleType == "HTTP" || it.vehicleType == "File" }

private fun expireText(info: SubInfo?): String =
    if (info != null && info.expire > 0) SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(info.expire * 1000)) + " 到期" else ""

/** 卡片与浮层头部共用的内容：标题行（固定高度）+ 节点数 / 更新时间 / 最低延迟 + 流量 */
@Composable
internal fun ProvCardContent(vm: AppVm, p: Provider, trailing: @Composable () -> Unit) {
    val info = p.sub
    val minMs = p.proxies.mapNotNull { vm.delayOf(it.name)?.takeIf { d -> d > 0 } }.minOrNull()
    Row(Modifier.fillMaxWidth().height(30.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(p.name, Modifier.weight(1f), color = Ink, fontSize = Type.CardTitle, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        SpacerW(8.dp)
        trailing()
    }
    val line = buildList {
        add("${p.proxies.size} 个节点")
        if (p.vehicleType != "HTTP") add("本地")
        agoUpdated(p.updatedAt).takeIf { it.isNotEmpty() }?.let { add(it) }
        if (minMs != null) add("最低 $minMs ms")
    }.joinToString(" · ")
    Text(line, color = Gray, fontSize = Type.Small, maxLines = 1, overflow = TextOverflow.Ellipsis)
    val exp = expireText(info)
    if (info != null && info.total > 0) {
        val used = info.upload + info.download
        val pct = (used.toFloat() / info.total).coerceIn(0f, 1f)
        SpacerH(10.dp)
        Box(Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(Beige)) {
            Box(Modifier.fillMaxWidth(pct).height(6.dp).clip(RoundedCornerShape(3.dp)).background(if (pct > 0.9f) Red else Orange))
        }
        SpacerH(8.dp)
        Row {
            Text("已用 ${gb(used)} / ${gb(info.total)}", Modifier.weight(1f), color = Gray, fontSize = Type.Small, maxLines = 1)
            if (exp.isNotEmpty()) Text(exp, color = Gray, fontSize = Type.Small, maxLines = 1)
        }
    } else if (exp.isNotEmpty()) {
        SpacerH(4.dp)
        Text(exp, color = Gray, fontSize = Type.Small, maxLines = 1)
    }
}

@Composable
private fun ProvTag(vm: AppVm, p: Provider) {
    val inUse = vm.subsExit?.let { ex -> p.proxies.any { it.name == ex } } == true
    when {
        vm.updatingProvider == p.name -> CircularProgressIndicator(Modifier.size(14.dp), color = Orange, strokeWidth = 2.dp)
        inUse -> Tag("使用中", GreenSoft, Green)
        else -> Tag("待机")
    }
}

/** 订阅管理页里的一张节点订阅卡 */
@Composable
internal fun ProvCard(vm: AppVm, p: Provider) {
    val key = provKey(p.name)
    var rect by remember { mutableStateOf(Rect.Zero) }
    val src = remember { MutableInteractionSource() }
    Column(
        Modifier.fillMaxWidth()
            .onGloballyPositioned { val b = it.boundsInRoot(); rect = b; PxPop.track(key, b) }
            .graphicsLayer { alpha = PxPop.cardAlpha(key) }
            .pressScale(src, 0.98f)
            .clip(RoundedCornerShape(Dim.CardRadius)).background(Card)
            .clickable(interactionSource = src, indication = LocalIndication.current) { PxPop.open(key, rect, "") }
            .padding(Dim.CardPad),
    ) {
        ProvCardContent(vm, p) { ProvTag(vm, p) }
    }
}

/** 「节点订阅」分区：标题 + 全部更新 + 卡片 */
@Composable
internal fun ProvSection(vm: AppVm) {
    val list = nodeSubs(vm.providers)
    if (list.isEmpty()) return
    Row(Modifier.fillMaxWidth().padding(start = 4.dp, top = 18.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("节点订阅", Modifier.weight(1f), color = Gray, fontSize = Type.Section, fontWeight = FontWeight.SemiBold)
        if (list.any { it.vehicleType == "HTTP" }) {
            ActionPill(Glyph.Sync, "全部更新", accent = true, bg = Card, busy = vm.updatingAll, enabled = vm.updatingProvider == null) { vm.updateAllProviders(false) }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(Dim.Gap)) {
        list.forEach { p -> ProvCard(vm, p) }
    }
}

/** 图标 + 文字的胶囊按钮 */
@Composable
internal fun ActionPill(
    icon: ImageVector,
    text: String,
    modifier: Modifier = Modifier,
    accent: Boolean = false,
    enabled: Boolean = true,
    busy: Boolean = false,
    bg: Color? = null,
    onClick: () -> Unit,
) {
    val fg = if (!enabled) Gray else if (accent) Orange else Ink
    Row(
        modifier.height(38.dp)
            .pressable(RoundedCornerShape(19.dp), bg ?: if (accent) OrangeSoft else Beige, 0.97f, enabled = enabled && !busy, onClick = onClick)
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        if (busy) CircularProgressIndicator(Modifier.size(15.dp), color = fg, strokeWidth = 2.dp)
        else Icon(icon, null, Modifier.size(17.dp), tint = fg)
        SpacerW(6.dp)
        Text(text, color = fg, fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1)
    }
}

/** 浮层头部：与原卡片同高同内容；右上角「使用中」随展开淡出、测速按钮淡入 */
@Composable
internal fun ProvPanelHead(vm: AppVm, key: String, headH: Dp, prog: () -> Float) {
    val name = provName(key)
    val p = nodeSubs(vm.providers).firstOrNull { it.name == name }
    Column(
        Modifier.fillMaxWidth().height(headH)
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { PxPop.close() }
            .padding(Dim.CardPad),
    ) {
        if (p == null) {
            Text(name, color = Ink, fontSize = Type.CardTitle, fontWeight = FontWeight.Bold, maxLines = 1)
        } else {
            ProvCardContent(vm, p) {
                Box(contentAlignment = Alignment.CenterEnd) {
                    Box(Modifier.graphicsLayer { alpha = 1f - ((prog() - 0.25f) / 0.5f).coerceIn(0f, 1f) }) { ProvTag(vm, p) }
                    Box(Modifier.graphicsLayer { alpha = ((prog() - 0.25f) / 0.5f).coerceIn(0f, 1f) }) {
                        RoundButton(Glyph.Zap, Beige, Ink, size = 30.dp, busy = vm.provTesting == name, desc = "测速", pulse = true) { vm.testProvider(name) }
                    }
                }
            }
        }
    }
}

/** 浮层操作行：更新订阅、编辑链接 */
@Composable
internal fun ProvPanelActions(vm: AppVm, key: String, modifier: Modifier) {
    val name = provName(key)
    val p = nodeSubs(vm.providers).firstOrNull { it.name == name }
    var edit by remember { mutableStateOf(false) }
    val remote = p?.vehicleType == "HTTP"
    Row(modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        ActionPill(Glyph.Sync, "更新订阅", Modifier.weight(1f), accent = true, enabled = remote, busy = vm.updatingProvider == name) { vm.updateProvider(name) { } }
        ActionPill(Glyph.Edit, "编辑链接", Modifier.weight(1f), enabled = remote && vm.providerUrls[name] != null) { edit = true }
    }
    if (edit && p != null) SubSheet(vm, p) { edit = false }
}
