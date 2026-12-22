package dev.honktun.gander

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.LocalIndication
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.Image
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.animation.core.snap

// ======================= 概览（home.js） =======================

@Composable
fun HomeScreen(vm: AppVm, openLog: () -> Unit, openProxies: () -> Unit) {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        vm.loadCoreInfo()
        vm.refreshStatus(true)
    }
    Polling(Api.pollMs(1000)) { now = System.currentTimeMillis(); vm.homeTick() }

    val st = vm.status
    val running = st.running
    val upSec = st.uptime + (if (running && st.at > 0) (now - st.at) / 1000 else 0)

    // 内容块交错入场（.view>* riseIn）；未运行时卡片半透明，透明度 280ms 过渡
    val dim = animateFloatAsState(if (running) 1f else 0.55f, Motion.tween(Motion.BASE), label = "dim")
    RiseColumn(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = Dim.Page).padding(bottom = navClearance()),
        spacing = Dim.Gap,
    ) {
        Header(null, "Gander", "基于 honk 引擎的代理") {
            RoundButton(Glyph.Doc, Card, Ink, desc = "运行日志", onClick = openLog)
            RoundButton(Glyph.Refresh, Card, Ink, desc = "刷新") { vm.homeRefresh() }
        }


        // 主卡（方案 B）：居中大开关 + 外圈运行环、00:00:00、当前出口胶囊；下面一排下行 / 上行 / 本次流量
        HeroCard(vm, upSec, openProxies)

        if (!running && st.lastError.isNotBlank() && vm.powerBusy == null) Note(st.lastError, "err")
        vm.statusError?.let { Note(it, "warn") }

        BentoCard(Modifier.fillMaxWidth().graphicsLayer { alpha = dim.value }, padding = 10.dp) {
            val modes = listOf("rule", "global", "direct")
            Segmented(listOf("规则", "全局", "直连"), modes.indexOf(vm.runMode), enabled = running) { vm.setRunModeTo(modes[it]) }
        }

        Row(Modifier.fillMaxWidth().graphicsLayer { alpha = dim.value }, horizontalArrangement = Arrangement.spacedBy(Dim.Gap)) {
            val memB = vm.memBytes ?: if (st.rss > 0) st.rss * 1024 else null
            StatTile(Glyph.Link, "连接", if (running) (vm.connCount ?: "—") to "" else "—" to "", Modifier.weight(1f))
            StatTile(Glyph.Cpu, "内存", if (running && memB != null) splitNum(fmtBytes(memB).replace(Regex("\\.\\d+ MB"), " MB")) else "—" to "", Modifier.weight(1f))
        }

        // 版本默认只显示 vX.Y.Z（去掉 -日期-提交 后缀），点按切换完整版本
        var fullVer by remember { mutableStateOf(false) }
        val v0 = st.version.replace(Regex("^v?"), "v")
        val ver = if (st.version.isNotEmpty()) "honk " + (if (fullVer) v0 else v0.replace(Regex("[-+].*$"), "")) else "honk-tund"
        Text(if (running) "$ver · PID ${st.pid}" else ver, Modifier.fillMaxWidth().clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { fullVer = !fullVer }, color = Gray, fontSize = Type.Small, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
    }
}

@Composable
private fun HeroCard(vm: AppVm, upSec: Long, openProxies: () -> Unit) {
    val st = vm.status
    val running = st.running
    val busy = vm.powerBusy
    val active = running && busy == null
    val k = animateFloatAsState(if (active) 1f else 0f, Motion.tween(420, Motion.EaseOut), label = "heroK")
    val btnSrc = remember { MutableInteractionSource() }
    BentoCard(
        Modifier.fillMaxWidth().drawBehind {
            // 运行时卡片中上部一团柔和的强调色光晕
            if (k.value > 0f) drawCircle(
                androidx.compose.ui.graphics.Brush.radialGradient(
                    listOf(Orange.copy(alpha = 0.22f * k.value), Color.Transparent),
                    center = Offset(size.width / 2f, 84.dp.toPx()), radius = size.width * 0.62f,
                ),
                radius = size.width * 0.62f, center = Offset(size.width / 2f, 84.dp.toPx()),
            )
        },
        padding = 0.dp,
    ) {
        Column(Modifier.fillMaxWidth().padding(top = 16.dp, bottom = 14.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            // 开关 + 运行环
            Box(Modifier.size(136.dp).then(if (active && Motion.on) Modifier.runRing() else Modifier.staticRing(k.value)), contentAlignment = Alignment.Center) {
                Box(
                    Modifier.size(96.dp)
                        .pressScale(btnSrc, 0.94f)
                        .drawBehind {
                            if (k.value > 0f) drawCircle(Orange.copy(alpha = 0.35f * k.value), radius = size.minDimension / 2f + 10.dp.toPx() * k.value)
                        }
                        .clip(CircleShape)
                        .background(androidx.compose.ui.graphics.lerp(Beige, Orange, k.value))
                        .clickable(interactionSource = btnSrc, indication = LocalIndication.current) { vm.togglePower() }
                        .pulseAlpha(busy != null, 0.5f, 1000),
                    contentAlignment = Alignment.Center,
                ) {
                    if (busy != null) CircularProgressIndicator(Modifier.size(28.dp), color = if (running) Color.White else Orange, strokeWidth = 2.5.dp)
                    else Icon(Glyph.Power, "启动或停止代理", Modifier.size(36.dp), tint = androidx.compose.ui.graphics.lerp(Gray, Color.White, k.value))
                }
            }
            SpacerH(8.dp)
            Text(
                hms(if (running) upSec else 0),
                color = androidx.compose.ui.graphics.lerp(Gray, Ink, k.value), fontSize = 28.sp, fontWeight = FontWeight.Black, maxLines = 1,
                style = androidx.compose.ui.text.TextStyle(fontFeatureSettings = "tnum", letterSpacing = 1.sp),
            )
            SpacerH(6.dp)
            // 当前出口胶囊：点按去节点页
            val ex = vm.exit
            Row(
                Modifier.height(32.dp).graphicsLayer { alpha = 0.35f + 0.65f * k.value }
                    .pressable(RoundedCornerShape(12.dp), Beige.copy(alpha = 0.7f), 0.95f, onClick = openProxies)
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Glyph.Globe, null, Modifier.size(14.dp), tint = Gray)
                SpacerW(6.dp)
                Text(
                    if (!running) "未连接" else ex?.name ?: (if (vm.exitError != null) "无法读取" else "读取中…"),
                    Modifier.widthIn(max = 200.dp).freshOnChange(ex?.name),
                    color = Ink, fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                val dl = ex?.delay
                if (running && dl != null) {
                    SpacerW(6.dp)
                    Text(when { dl == -1 -> "直连"; dl <= 0 -> "超时"; else -> "$dl ms" }, color = delayColor(dl), fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                }
                SpacerW(2.dp)
                Icon(Glyph.Chevron, null, Modifier.size(14.dp), tint = Gray)
            }
            // 出口 IP 质量：住宅/机房 · 原生/广播 · 质量；下一行组织 · ASN。点按重新查询
            Box(Modifier.fillMaxWidth().animateContentSize(Motion.tween(Motion.BASE)), contentAlignment = Alignment.Center) {
                if (running && ex != null && ex.badge != "直") IpQualityRow(vm)
            }
            SpacerH(12.dp)
            Box(Modifier.padding(horizontal = 16.dp)) { Divider() }
            SpacerH(10.dp)
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                val dn = if (running) vm.speedDn else null
                val up = if (running) vm.speedUp else null
                HeroStat(Glyph.ArrowDown, "下行", dn ?: ("—" to ""), Modifier.weight(1f))
                VLine()
                HeroStat(Glyph.ArrowUp, "上行", up ?: ("—" to ""), Modifier.weight(1f))
                VLine()
                HeroStat(Glyph.Database, "本次流量", if (running) vm.trafficTotal?.let { splitNum(it) } ?: ("—" to "") else ("—" to ""), Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun IpQualityRow(vm: AppVm) {
    val q = vm.ipq
    Column(
        Modifier.padding(top = 6.dp).clip(RoundedCornerShape(10.dp))
            .clickable(enabled = !vm.ipqLoading) { vm.loadIpQuality(force = true) }
            .padding(horizontal = 8.dp, vertical = 2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (q == null) {
            Text(
                if (vm.ipqFailed && !vm.ipqLoading) "IP 类型查询失败 · 点按重试" else "正在查询 IP 类型…",
                Modifier.pulseAlpha(vm.ipqLoading, 0.45f, 1000),
                color = Gray, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
            )
            return@Column
        }
        Row(Modifier.freshOnChange(q.ip), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            val good = q.type != IpType.Hosting
            QChip(q.type.label, if (good) Green else Amber, if (good) GreenSoft else AmberSoft)
            q.native?.let { n -> if (n) QChip("原生", NativeBlue, NativeBlueSoft) else QChip("广播", Muted, Beige) }
            val (fg, bg) = when (q.level) {
                IpLevel.Good -> Green to GreenSoft
                IpLevel.Normal -> Amber to AmberSoft
                IpLevel.Risky -> Red to RedSoft
            }
            QChip("质量 " + q.level.label, fg, bg)
        }
        val org = listOfNotNull(q.org, q.asn?.let { "AS$it" }).joinToString(" · ")
        if (org.isNotEmpty()) {
            SpacerH(4.dp)
            Row(Modifier.pulseAlpha(vm.ipqLoading, 0.45f, 1000), verticalAlignment = Alignment.CenterVertically) {
                ExitFlag(q.geo, 14.dp, Modifier.padding(end = 5.dp))
                Text(
                    org, Modifier.widthIn(max = 260.dp),
                    color = Gray, fontSize = 11.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

private val NativeBlue: Color get() = Color(if (ThemeState.dark) 0xFF7FB2FF else 0xFF2F6BE0)
private val NativeBlueSoft: Color get() = Color(if (ThemeState.dark) 0xFF1E2C44 else 0xFFE3ECFC)

@Composable
private fun QChip(text: String, fg: Color, bg: Color) {
    Box(Modifier.height(22.dp).clip(RoundedCornerShape(11.dp)).background(bg).padding(horizontal = 9.dp), contentAlignment = Alignment.Center) {
        Text(text, color = fg, fontSize = 11.5.sp, fontWeight = FontWeight.Bold, maxLines = 1)
    }
}

@Composable
private fun VLine() = Box(Modifier.width(1.dp).height(34.dp).background(Gray.copy(alpha = 0.18f)))

@Composable
private fun HeroStat(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, v: Pair<String, String>, modifier: Modifier) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Row(verticalAlignment = Alignment.Bottom) {
            Text(v.first, Modifier.freshOnChange(v.first, 0.4f), color = Ink, fontSize = 18.sp, fontWeight = FontWeight.Black, maxLines = 1,
                style = androidx.compose.ui.text.TextStyle(fontFeatureSettings = "tnum"))
            if (v.second.isNotBlank()) Text(" " + v.second.trim(), color = Gray, fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1, modifier = Modifier.padding(bottom = 2.dp))
        }
        SpacerH(2.dp)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, Modifier.size(12.dp), tint = Gray)
            SpacerW(3.dp)
            Text(label, color = Gray, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
        }
    }
}

@Composable
private fun StatTile(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, v: Pair<String, String>, modifier: Modifier) {
    BentoCard(modifier, padding = 14.dp) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            RowIcon(icon)
            SpacerW(10.dp)
            Text(label, Modifier.weight(1f), color = Gray, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
            Text(v.first, Modifier.freshOnChange(v.first, 0.4f), color = Ink, fontSize = 19.sp, fontWeight = FontWeight.Black, maxLines = 1)
            if (v.second.isNotBlank()) Text(" " + v.second.trim(), color = Gray, fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1)
        }
    }
}

private fun hms(sec0: Long): String {
    val s = sec0.coerceAtLeast(0)
    return "%02d:%02d:%02d".format(s / 3600, s % 3600 / 60, s % 60)
}

/** 运行环：底圈 + 一段强调色弧，匀速旋转（只在绘制阶段读角度） */
@Composable
private fun Modifier.runRing(): Modifier {
    val t = rememberInfiniteTransition(label = "ring")
    val a = t.animateFloat(0f, 360f, infiniteRepeatable(tween(2600, easing = androidx.compose.animation.core.LinearEasing), RepeatMode.Restart), label = "ringA")
    val track = Beige
    val c = Orange
    return this.drawBehind {
        val sw = 5.dp.toPx()
        val r = size.minDimension / 2f - sw
        drawCircle(track, radius = r, style = Stroke(sw))
        drawArc(c, a.value - 90f, 250f, false, topLeft = Offset(center.x - r, center.y - r), size = Size(r * 2, r * 2), style = Stroke(sw, cap = androidx.compose.ui.graphics.StrokeCap.Round))
    }
}

private fun Modifier.staticRing(k: Float): Modifier = this.drawBehind {
    val sw = 5.dp.toPx()
    val r = size.minDimension / 2f - sw
    drawCircle(Beige, radius = r, style = Stroke(sw))
    if (k > 0f) drawArc(Orange.copy(alpha = k), -90f, 250f, false, topLeft = Offset(center.x - r, center.y - r), size = Size(r * 2, r * 2), style = Stroke(sw, cap = androidx.compose.ui.graphics.StrokeCap.Round))
}

/** 运行中电源钮外的呼吸光环：透明度 .35↔.9、缩放 1↔1.05（motion.css breathe 2.4s ease-in-out），只在绘制阶段读值 */
@Composable
private fun Modifier.breatheRing(): Modifier {
    val t = rememberInfiniteTransition(label = "breathe")
    val p = t.animateFloat(0f, 1f, infiniteRepeatable(tween(2000, easing = Motion.EaseOut), RepeatMode.Restart), label = "breatheP")
    return this.drawBehind {
        val r = size.minDimension / 2f
        drawCircle(Color.White.copy(alpha = 0.16f * (1f - p.value)), radius = r * (1f + 0.22f * p.value))
    }
}

// ======================= 节点（proxies.js） =======================

@Composable
fun ProxiesScreen(vm: AppVm) {
    var search by rememberSaveable { mutableStateOf(false) }
    var q by rememberSaveable { mutableStateOf("") }
    var filterSheet by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    var lastTouch by remember { mutableLongStateOf(0L) }
    LaunchedEffect(listState.isScrollInProgress) { if (listState.isScrollInProgress) lastTouch = System.currentTimeMillis() }

    LaunchedEffect(Unit) {
        vm.showCachedProxies()
        vm.loadProxies()
        if (vm.silentDue()) { delay(600); vm.testAll(true) }
    }
    // 后台刷新，用户正在滑动列表时跳过
    var firstPoll by remember { mutableStateOf(true) }
    Polling(30_000) {
        if (firstPoll) { firstPoll = false; return@Polling }
        if (!vm.testing && vm.pendingNode.isEmpty() && System.currentTimeMillis() - lastTouch > 4000) {
            if (vm.silentDue()) vm.testAll(true) else vm.loadProxies()
        }
    }

    val ql = q.trim().lowercase()
    val sub = buildString {
        append("${vm.nodeCount} 个节点")
        val t = vm.lastTest
        if (t > 0) {
            val m = (System.currentTimeMillis() - t) / 60_000
            append(" · ").append(
                when {
                    m < 1 -> "刚刚测速"
                    m < 60 -> "$m 分钟前测速"
                    m < 1440 -> "${m / 60} 小时前测速"
                    else -> "${m / 1440} 天前测速"
                },
            )
        }
    }

  Box(Modifier.fillMaxSize()) {
    LazyColumn(Modifier.fillMaxSize(), state = listState, contentPadding = PaddingValues(start = Dim.Page, end = Dim.Page, bottom = navClearance())) {
        item(key = "header") {
            Header(sub, "节点") {
                RoundButton(Glyph.Zap, Card, Ink, busy = vm.testing, desc = "测速") { vm.testAll(false) }
                RoundButton(Glyph.Search, Card, Ink, desc = "搜索") { search = !search; if (!search) q = "" }
                RoundButton(Glyph.Filter, Card, Ink, desc = "排序与筛选") { filterSheet = true }
            }
            Collapse(search) {
                Column {
                    SearchField(q, "搜索节点") { q = it }
                    SpacerH(Dim.Gap)
                }
            }
        }
        val err = vm.pxError
        if (!vm.pxLoaded) {
            item(key = "state") {
                if (err != null) {
                    BentoCard(Modifier.fillMaxWidth()) {
                        Text(err, color = Ink, fontSize = Type.Body)
                        if (!vm.pxStopped) {
                            Text("请检查 external-controller。", color = Gray, fontSize = Type.Small)
                            SpacerH(10.dp)
                            val scope = rememberCoroutineScope()
                            GhostButton("重试") { scope.launch { vm.loadProxies() } }
                        }
                    }
                } else EmptyCard("正在读取节点…")
            }
            return@LazyColumn
        }
        if (vm.groups.isEmpty()) {
            item(key = "empty") { EmptyCard("配置中没有策略组。") }
            return@LazyColumn
        }
        val shownGroups = vm.groups.filter { g -> ql.isEmpty() || g == vm.openGroup || g.lowercase().contains(ql) || vm.members(g, ql).isNotEmpty() }
        if (PxView.mode == "small") {
            // 小卡片：两列
            val pairs = shownGroups.filter { vm.P[it] != null }.chunked(2)
            itemsIndexed(pairs, key = { _, r -> "gs:" + r.joinToString("\u0001") }) { i, r ->
                Row(
                    listItemMotion(fadeIn = false).fillMaxWidth().padding(top = if (i == 0) 0.dp else Dim.Gap),
                    horizontalArrangement = Arrangement.spacedBy(Dim.Gap),
                ) {
                    r.forEach { g -> GroupTile(vm, g, vm.P[g]!!, Modifier.weight(1f)) { rc -> PxPop.open(g, rc, q) } }
                    if (r.size == 1) Spacer(Modifier.weight(1f))
                }
            }
        } else shownGroups.forEachIndexed { gi, g ->
            val p = vm.P[g] ?: return@forEachIndexed
            item(key = "g:$g") {
                // 点按：卡片变形为浮层面板（GroupPopover.kt），不再手风琴展开
                GroupRow(vm, g, p, listItemMotion(fadeIn = false).padding(top = if (gi == 0) 0.dp else Dim.Gap)) { r -> PxPop.open(g, r, q) }
            }
        }
    }

  }

    if (filterSheet) {
        Sheet("排序与显示", onDismiss = { filterSheet = false }) {
            Label("卡片样式")
            SpacerH(8.dp)
            Segmented(PxView.OPTIONS.map { it.second }, PxView.OPTIONS.indexOfFirst { it.first == PxView.mode }.coerceAtLeast(0)) { PxView.set(PxView.OPTIONS[it].first) }
            SpacerH(14.dp)
            Label("排序")
            SpacerH(8.dp)
            val sorts = listOf("default", "delay", "name")
            Segmented(listOf("默认", "延迟", "名称"), sorts.indexOf(vm.pxSort).coerceAtLeast(0)) { vm.setSort(sorts[it]) }
            SpacerH(12.dp)
            SettingsCard { SwitchRow("隐藏超时节点", null, vm.hideTimeout) { vm.setHideTo(it) } }
            SpacerH(14.dp)
            Label("图标样式")
            SpacerH(8.dp)
            Segmented(IconStyle.OPTIONS.map { it.second }, IconStyle.OPTIONS.indexOfFirst { it.first == IconStyle.mode }.coerceAtLeast(0)) { IconStyle.set(IconStyle.OPTIONS[it].first) }
            SpacerH(14.dp)
            Label("进入本页时静默测速")
            SpacerH(8.dp)
            val opts = listOf(0, 5, 10, 30)
            Segmented(listOf("关闭", "5 分钟", "10 分钟", "30 分钟"), opts.indexOf(vm.silentMin).coerceAtLeast(0)) { vm.setSilent(opts[it]) }
        }
    }
}

/** 策略组一行：图标、名称、类型 · 当前选择、延迟、箭头；点按打开浮层 */
@Composable
private fun GroupRow(vm: AppVm, g: String, p: Px, modifier: Modifier, onOpen: (Rect) -> Unit) {
    var rect by remember { mutableStateOf(Rect.Zero) }
    val src = remember { MutableInteractionSource() }
    // 浮层打开时原卡片让位（面板就是它「长大」后的样子）
    Row(
        modifier.fillMaxWidth()
            .onGloballyPositioned { val b = it.boundsInRoot(); rect = b; PxPop.track(g, b) }
            .graphicsLayer { alpha = PxPop.cardAlpha(g) }
            .pressScale(src, 0.97f)
            .clip(segmentShape(true, true)).background(Card)
            .heightIn(min = 62.dp)
            .clickable(interactionSource = src, indication = LocalIndication.current) { onOpen(rect) }
            .padding(horizontal = Dim.RowPadH, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (IconStyle.show) { GroupIcon(g, p.icon, Dim.Badge); SpacerW(12.dp) }
        Column(Modifier.weight(1f)) {
            Text(g, color = Ink, fontSize = Type.CardTitle, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(p.type + " · " + (p.now ?: "—"), color = Gray, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        SpacerW(8.dp)
        DelayPill(vm.delayOf(g))
        SpacerW(6.dp)
        Icon(Glyph.Chevron, "展开", Modifier.size(18.dp).graphicsLayer { rotationZ = 90f }, tint = Gray)
    }
}

/** 节点卡（2 列网格）：名称、类型、延迟；当前节点描边 */
@Composable
internal fun NodeCard(vm: AppVm, g: String, n: String, gurl: String?, modifier: Modifier, nameLines: Int = 2) {
    val p = vm.P[n]
    val on = vm.P[g]?.now == n
    val pending = vm.pendingNode == n
    val dl = vm.delayOf(n, 0, gurl)
    // .node：按下 .965；选中底色 / 描边 220ms 过渡（绘制阶段读值）；切换中透明度脉冲（nodepend .9s）
    // 选中：一个进度值同时驱动底色和描边（无回弹弹簧，与滑块同速），连点切换时两者不会各走各的
    val sel = animateFloatAsState(if (on) 1f else 0f, if (Motion.on) Glide.settle else snap<Float>(), label = "nodeSel")
    val bgOff = Beige.copy(alpha = if (ThemeState.dark) 0.7f else 0.55f)
    val src = remember { MutableInteractionSource() }
    Column(
        modifier.pressScale(src, 0.965f)
            .pulseAlpha(pending, 0.55f, 900, rest = 0.6f)
            .clip(RoundedCornerShape(14.dp))
            .drawBehind {
                val k = sel.value.coerceIn(0f, 1f)
                drawRect(lerp(bgOff, OrangeSoft, k))
                val sw = 1.5.dp.toPx()
                if (k > 0f) drawRoundRect(
                    Orange.copy(alpha = Orange.alpha * k), topLeft = Offset(sw / 2, sw / 2), size = Size(size.width - sw, size.height - sw),
                    cornerRadius = CornerRadius(14.dp.toPx() - sw / 2), style = Stroke(sw),
                )
            }
            .clickable(interactionSource = src, indication = LocalIndication.current) { vm.pickNode(g, n) }
            .padding(horizontal = 10.dp, vertical = 9.dp),
    ) {
        Text(n, color = Ink, fontSize = 13.sp, fontWeight = if (on) FontWeight.Bold else FontWeight.SemiBold, minLines = 2, maxLines = nameLines, overflow = TextOverflow.Ellipsis, lineHeight = 17.sp)
        SpacerH(4.dp)
        // 类型 / 延迟固定在卡片底部，同一行的卡片无论名称几行都对齐
        androidx.compose.foundation.layout.Spacer(Modifier.weight(1f))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(if (p?.isGroup == true) (p?.type ?: "") else ptype(p?.type), Modifier.weight(1f), color = Gray, fontSize = Type.Small, maxLines = 1)
            if (pending) CircularProgressIndicator(Modifier.size(12.dp), color = Orange, strokeWidth = 1.5.dp)
            else Text(
                when { dl == null -> "—"; dl == -1 -> "直连"; dl <= 0 -> "超时"; else -> dl.toString() },
                Modifier.freshOnChange(dl),
                color = delayColor(dl), fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1,
            )
        }
    }
}

// ======================= 连接（conns.js） =======================

private const val MAX_CONNS = 150

@Composable
fun ConnsScreen(vm: AppVm) {
    var q by rememberSaveable { mutableStateOf("") }
    var cat by rememberSaveable { mutableStateOf("all") }
    var detail by remember { mutableStateOf<Conn?>(null) }
    var askKill by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    Polling(Api.pollMs(1000)) { vm.pollConns() }

    val list = vm.conns
    val counts = mapOf("all" to list.size, "proxy" to list.count { it.kind == "proxy" }, "direct" to list.count { it.kind == "direct" }, "reject" to list.count { it.kind == "reject" })
    val ql = q.trim().lowercase()
    val filtered = list.filter { c ->
        (cat == "all" || c.kind == cat) && (ql.isEmpty() ||
            listOf(c.hostText, c.dstIp, c.srcIp, vm.appOf(c), vm.appInfoOf(c)?.pkg ?: "", c.processPath, c.ruleText, c.chains.joinToString(" ")).joinToString(" ").lowercase().contains(ql))
    }
    // 手指在列表上时保持顺序（不在点按下跳动），否则按速率排
    var order by remember { mutableStateOf<List<String>>(emptyList()) }
    val sorted = if (listState.isScrollInProgress && order.isNotEmpty()) {
        val pos = order.withIndex().associate { it.value to it.index }
        filtered.sortedBy { pos[it.id] ?: Int.MAX_VALUE }
    } else filtered.sortedWith(compareByDescending<Conn> { vm.connSpeeds[it.id] ?: 0.0 }.thenByDescending { it.start })
    LaunchedEffect(sorted.map { it.id }) { order = sorted.map { it.id } }
    val shown = sorted.take(MAX_CONNS)

    LazyColumn(Modifier.fillMaxSize(), state = listState, contentPadding = PaddingValues(start = Dim.Page, end = Dim.Page, bottom = navClearance())) {
        item(key = "header") {
            Header("${list.size} 个活动连接", "连接") {
                RoundButton(if (vm.connsPaused) Glyph.Play else Glyph.Pause, Card, Ink, desc = if (vm.connsPaused) "继续刷新" else "暂停刷新") {
                    vm.connsPaused = !vm.connsPaused
                }
                RoundButton(Glyph.Close, Card, Ink, desc = "断开全部连接") { if (list.isNotEmpty()) askKill = true }
            }
            SearchField(q, "搜索域名、IP、进程") { q = it }
            SpacerH(Dim.Gap)
            // 筛选标签：一个黑色滑块在标签间滑动（宽度不等，按测量的位置走；两边各一根弹簧，同底栏）。
            // 标签底色和滑块都画在同一层，文字黑 / 白按滑块覆盖比例混合，连点不乱、不闪。
            val chips = listOf("all" to "全部", "proxy" to "代理", "direct" to "直连", "reject" to "拦截")
            val spans = remember { mutableStateListOf(*Array(chips.size) { Float.NaN to Float.NaN }) }
            val si = chips.indexOfFirst { it.first == cat }.coerceAtLeast(0)
            val glide = rememberGlidePx(spans[si].first, spans[si].second)
            val chipShape = RoundedCornerShape(16.dp)
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
                    .drawBehind {
                        val cr = CornerRadius(16.dp.toPx())
                        spans.forEach { (l, r) -> if (!l.isNaN()) drawRoundRect(Card, Offset(l, 0f), Size(r - l, size.height), cr) }
                        if (glide.isReady) drawRoundRect(Solid, Offset(glide.left, 0f), Size(glide.right - glide.left, size.height), cr)
                    },
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                chips.forEachIndexed { i, (k, l) ->
                    val src = remember { MutableInteractionSource() }
                    fun cov(): Float {
                        val (a, b) = spans[i]
                        if (!glide.isReady || a.isNaN() || b <= a) return if (cat == k) 1f else 0f
                        return ((minOf(glide.right, b) - maxOf(glide.left, a)) / (b - a)).coerceIn(0f, 1f)
                    }
                    Box(
                        Modifier.onPlaced {
                            val x = it.positionInParent().x
                            val v = x to (x + it.size.width)
                            if (spans[i] != v) spans[i] = v
                        }.pressScale(src, 0.96f).clip(chipShape)
                            .clickable(interactionSource = src, indication = LocalIndication.current) { if (cat != k) cat = k }
                            .padding(horizontal = 14.dp, vertical = 7.dp),
                    ) {
                        val t = "$l ${counts[k] ?: 0}"
                        Text(t, Modifier.graphicsLayer { alpha = 1f - cov() }, color = Muted, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                        Text(t, Modifier.graphicsLayer { alpha = cov() }, color = OnSolid, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
            SpacerH(Dim.Gap)
        }
        val msg = when {
            vm.connsStopped -> "honk 未运行。"
            vm.connsMsg != null && list.isEmpty() -> vm.connsMsg
            !vm.connsLoaded -> "正在读取连接…"
            shown.isEmpty() -> if (list.isNotEmpty()) "没有匹配的连接" else "暂无活动连接"
            else -> null
        }
        if (msg != null) {
            item(key = "msg") { EmptyCard(msg) }
            return@LazyColumn
        }
        // 新连接淡入（.conn.new，仅标准档）、重新排序平滑滑动、断开的连接淡出
        itemsIndexed(shown, key = { _, c -> c.id }) { i, c ->
            ConnRow(vm, c, first = i == 0, last = i == shown.lastIndex, modifier = listItemMotion(fadeIn = Motion.full)) { detail = c }
        }
        if (sorted.size > MAX_CONNS) item(key = "more") {
            Text("仅显示前 $MAX_CONNS 条，可用搜索缩小范围", Modifier.fillMaxWidth().padding(8.dp), color = Gray, fontSize = Type.Small, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        }
    }

    if (askKill) {
        ConfirmSheet("断开全部连接", "将断开当前 ${list.size} 个连接，应用会自动重新建立连接。", "全部断开", danger = true, onDismiss = { askKill = false }) { vm.closeAllConns() }
    }
    detail?.let { c0 ->
        val c = list.firstOrNull { it.id == c0.id } ?: c0
        Sheet("连接详情", onDismiss = { detail = null }) {
            SettingsCard {
                val rows = listOf(
                    "目标" to c.hostText + if (c.host.isNotEmpty() && c.dstIp.isNotEmpty()) "（${c.dstIp}:${c.dstPort}）" else "",
                    "来源" to c.srcIp.ifEmpty { "—" } + if (c.srcPort.isNotEmpty()) ":${c.srcPort}" else "",
                    "类型" to listOf(c.type, c.network).filter { it.isNotEmpty() }.joinToString(" · ").ifEmpty { "—" },
                    "规则" to c.ruleText.ifEmpty { "—" },
                    "链路" to c.chains.reversed().joinToString(" › ").ifEmpty { "—" },
                    "应用" to vm.appOf(c).ifEmpty { "—" } + (vm.appInfoOf(c)?.pkg?.let { "（$it）" } ?: ""),
                    "流量" to "↑ ${fmtBytes(c.upload)}  ↓ ${fmtBytes(c.download)}",
                    "开始" to (parseIso(c.start)?.let { java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.CHINA).format(java.util.Date(it)) } ?: "—"),
                )
                rows.forEachIndexed { i, (k, v) -> if (i > 0) InsetDivider(); KvRow(k, v) }
            }
            SpacerH(12.dp)
            DangerButton("断开此连接") { detail = null; vm.closeConn(c.id) }
        }
    }
}

/** 一条连接：左边应用图标；主机（或 ip:端口）；直连 / 代理标签 + 应用 · TCP/UDP；右边实时速率和断开按钮 */
@Composable
private fun ConnRow(vm: AppVm, c: Conn, first: Boolean, last: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val k = c.kind
    val app = vm.appInfoOf(c)
    val name = vm.appOf(c)
    val sub = listOf(name, c.network.uppercase()).filter { it.isNotEmpty() }.joinToString(" · ")
    // .conn:active scale(.985)
    Column(modifier.fillMaxWidth().pressable(segmentShape(first, last), Card, 0.985f, onClick = onClick)) {
        Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 9.dp, bottom = 9.dp), verticalAlignment = Alignment.CenterVertically) {
            AppIconTile(app)
            SpacerW(10.dp)
            Column(Modifier.weight(1f)) {
                Text(c.hostText, color = Ink, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                SpacerH(3.dp)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    when (k) {
                        "reject" -> Tag("拦截", RedSoft, Red)
                        "direct" -> Tag("直连", GreenSoft, Green)
                        else -> Tag("代理", OrangeSoft, Orange)
                    }
                    if (sub.isNotEmpty()) {
                        SpacerW(6.dp)
                        Text(sub, color = Gray, fontSize = Type.Small, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            SpacerW(8.dp)
            val v = vm.connSpeeds[c.id] ?: 0.0
            Text(fmtSpeed(v).let { "${it.first} ${it.second}" }, color = if (v >= 1.0) Ink else Gray, fontSize = 12.sp, maxLines = 1)
            Box(Modifier.size(36.dp).clip(CircleShape).clickable { vm.closeConn(c.id) }, contentAlignment = Alignment.Center) {
                Icon(Glyph.Close, "断开", Modifier.size(14.dp), tint = Gray)
            }
        }
        if (!last) Box(Modifier.padding(start = 58.dp, end = 14.dp)) { Divider() }
    }
}

/** 圆角应用图标；root / 系统 / 未识别的连接用通用图标 */
@Composable
private fun AppIconTile(app: ConnApps.App?) {
    val ctx = LocalContext.current
    val pkg = app?.pkg
    val bmp by produceState(pkg?.let { ConnApps.cachedIcon(it) }, pkg) {
        if (pkg != null && value == null) value = withContext(Dispatchers.IO) { ConnApps.loadIcon(ctx, pkg) }
    }
    val shape = RoundedCornerShape(10.dp)
    Box(Modifier.size(36.dp).clip(shape).background(if (bmp == null) Beige else Color.Transparent), contentAlignment = Alignment.Center) {
        val b = bmp
        if (b != null) Image(b, null, Modifier.fillMaxSize())
        else Icon(
            when (app?.uid) { 0 -> Glyph.Terminal; 1000 -> Glyph.Cpu; else -> Glyph.Apps },
            null, Modifier.size(18.dp), tint = Muted,
        )
    }
}
