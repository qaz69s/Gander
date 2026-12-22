package dev.gander.app

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.ui.graphics.graphicsLayer
import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.foundation.layout.height
import androidx.compose.material3.CircularProgressIndicator

// ======================= 订阅与设置 =======================

@Composable
fun SettingsScreen(vm: AppVm, open: (Sub) -> Unit, openModeApps: () -> Unit) {
    LaunchedEffect(Unit) { vm.loadSettingsPage() }
    val mp = vm.modePage
    val s = mp?.settings ?: vm.settingsMap
    val appsCount = mp?.appsCount ?: 0

    RiseColumn(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = Dim.Page).padding(bottom = navClearance())) {
        Header(null, "订阅与设置")

        // ---- 订阅管理（二级页）+ 编辑配置（节点订阅 subscription { } 在编辑器里管） ----
        SettingsCard {
            val cur = vm.hostedSubs?.firstOrNull { it.active }
            NavRow("订阅管理", null, when {
                cur != null -> cur.name.ifBlank { "使用中" }
                vm.hostedSubs?.isEmpty() == true -> "未添加"
                else -> null
            }) { open(Sub.Subs) }
            InsetDivider()
            NavRow("编辑配置", null, if (vm.status.lastError.contains("导入")) "未生效" else null, valueColor = Red) { open(Sub.Editor) }
        }

        // ---- 代理方式 ----
        SectionTitle("代理方式")
        SettingsCard {
            NavRow("代理模式", null, "TUN") { open(Sub.Mode) }
            InsetDivider()
            val appm = when (s["APP_MODE"] ?: "off") {
                "blacklist" -> "排除 $appsCount 个应用"
                "whitelist" -> "仅 $appsCount 个应用"
                else -> "全部应用"
            }
            NavRow("分应用代理", null, appm, onClick = openModeApps)
        }
        Collapse(vm.modeBusy.isNotEmpty()) { Text(vm.modeBusy, Modifier.padding(top = 6.dp).pulseAlpha(true, 0.5f, 1000), color = Amber, fontSize = Type.Small) }

        // ---- 模块 ----
        SectionTitle("模块")
        SettingsCard {
            SwitchRow("开机自启", null, s["ENABLE"] != "0", mp != null && vm.modeBusy.isEmpty()) { vm.modeSave(mapOf("ENABLE" to if (it) "1" else "0"), "") }
            InsetDivider()
            NavRow("Wi‑Fi 智能启停", null, if (s["SMART"] == "1") "已启用" else "未启用") { open(Sub.Smart) }
            InsetDivider()
            NavRow("日志与诊断") { open(Sub.Log) }
            InsetDivider()
            NavRow("通用设置") { open(Sub.More) }
        }
        vm.modeLoadError?.let { SpacerH(8.dp); Note(it, "warn") }
        SpacerH(8.dp)
    }

}

private val HOSTED_HOURS = listOf(0, 6, 12, 24, 72)
private val HOSTED_LABELS = listOf("手动", "6 小时", "12 小时", "每天", "3 天")

private fun agoEpoch(sec: Long): String {
    if (sec <= 0) return ""
    val s = (System.currentTimeMillis() / 1000 - sec).coerceAtLeast(0)
    return when {
        s < 90 -> "刚刚"
        s < 3600 -> "${Math.round(s / 60.0)} 分钟前"
        s < 86400 -> "${Math.round(s / 3600.0)} 小时前"
        s < 172800 -> "昨天"
        else -> "${Math.round(s / 86400.0)} 天前"
    }
}

private fun hoursLabel(h: Int): String = when {
    h <= 0 -> "手动更新"
    h % 24 == 0 -> if (h == 24) "每天更新" else "每 ${h / 24} 天更新"
    else -> "每 $h 小时更新"
}

// ======================= 订阅管理（二级页） =======================

@Composable
fun SubsScreen(vm: AppVm, onBack: () -> Unit) {
    LaunchedEffect(Unit) { vm.loadHosted(); vm.loadSubs() }
    var sheet by remember { mutableStateOf<String?>(null) }   // "new" | 订阅 id
    val list = vm.hostedSubs
    RiseColumn(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = Dim.Page).padding(bottom = 32.dp)) {
        SubHeader("订阅管理", onBack) {
            if (!vm.hostedMissing) RoundButton(Glyph.Plus, Card, Ink, desc = "添加订阅", busy = vm.hostedBusy == "new") { sheet = "new" }
        }
        when {
            vm.hostedMissing -> Note("需要更新模块并重启", "warn")
            list == null -> EmptyCard("正在读取…")
            list.isEmpty() -> EmptyCard("暂无订阅")
            else -> Column(verticalArrangement = Arrangement.spacedBy(Dim.Gap)) {
                list.forEach { h -> HostedItem(h, vm.hostedBusy?.startsWith(h.id + ":") == true) { sheet = h.id } }
            }
        }
        // 节点订阅（proxy-providers）：点按展开成浮层，可测速、更新、改链接
        ProvSection(vm)
    }
    sheet?.let { k ->
        val h = if (k == "new") null else list?.firstOrNull { it.id == k }
        if (k == "new" || h != null) SubEditSheet(vm, h) { sheet = null }
    }
}

/** 一个订阅：名称 + 使用中、链接域名、流量与到期、上次更新 */
@Composable
private fun HostedItem(h: Hosted, busy: Boolean, onOpen: () -> Unit) {
    BentoCard(Modifier.fillMaxWidth(), onClick = onOpen) {
        val host = remember(h.url) { try { java.net.URI(h.url).host ?: h.url } catch (_: Exception) { h.url } }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(h.name.ifBlank { host }, Modifier.weight(1f), color = Ink, fontSize = Type.CardTitle, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            when {
                busy -> CircularProgressIndicator(Modifier.size(14.dp), color = Orange, strokeWidth = 2.dp)
                h.active -> Tag("使用中", GreenSoft, Green)
                else -> Tag("待机")
            }
        }
        Text(host, color = Gray, fontSize = Type.Small, maxLines = 1, overflow = TextOverflow.Ellipsis)
        SpacerH(10.dp)
        val expire = if (h.expire > 0) java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date(h.expire * 1000)) + " 到期" else ""
        if (h.total > 0) {
            val used = h.upload + h.download
            val pct = (used.toFloat() / h.total).coerceIn(0f, 1f)
            Box(Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(Beige)) {
                Box(Modifier.fillMaxWidth(pct).height(6.dp).clip(RoundedCornerShape(3.dp)).background(if (pct > 0.9f) Red else Orange))
            }
            SpacerH(8.dp)
            Row {
                Text("已用 ${gb(used)} / ${gb(h.total)}", Modifier.weight(1f), color = Gray, fontSize = Type.Small, maxLines = 1)
                if (expire.isNotEmpty()) Text(expire, color = Gray, fontSize = Type.Small, maxLines = 1)
            }
            SpacerH(4.dp)
        }
        val failed = h.lastStatus == "error" || h.lastStatus == "invalid"
        val line = when {
            failed -> h.lastMsg.ifBlank { "上次更新失败" }
            h.lastOk > 0 -> agoEpoch(h.lastOk) + "更新 · " + hoursLabel(h.interval) + if (h.total <= 0 && expire.isNotEmpty()) " · $expire" else ""
            else -> "还没有更新过 · " + hoursLabel(h.interval)
        }
        Text(line, color = if (failed) Red else Gray, fontSize = Type.Small, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

/** 添加 / 管理一个订阅：名称、链接、自动更新；立即更新、使用、删除 */
@Composable
private fun SubEditSheet(vm: AppVm, h: Hosted?, onDismiss: () -> Unit) {
    var url by remember { mutableStateOf(h?.url ?: "") }
    var name by remember { mutableStateOf(h?.name ?: "") }
    var hours by remember { mutableStateOf(h?.interval ?: 24) }
    var err by remember { mutableStateOf<String?>(null) }
    var askRemove by remember { mutableStateOf(false) }
    val busy = vm.hostedBusy
    val mine = h != null && busy?.startsWith(h.id + ":") == true
    val u = url.trim()
    val urlChanged = h != null && u != h.url
    val changed = h != null && (urlChanged || name.trim() != h.name || hours != h.interval)
    Sheet(if (h == null) "添加订阅" else h.name.ifBlank { "订阅" }, null, onDismiss = { if (!mine && busy != "new") onDismiss() }) {
        InputField(name, "名称", mono = false) { name = it }
        SpacerH(8.dp)
        InputField(url, "订阅链接", keyboard = KeyboardType.Uri) { url = it; err = null }
        SpacerH(14.dp)
        Text("自动更新", Modifier.padding(start = 4.dp, bottom = 8.dp), color = Gray, fontSize = Type.Small, fontWeight = FontWeight.SemiBold)
        val sel = HOSTED_HOURS.indexOf(hours).takeIf { it >= 0 } ?: HOSTED_HOURS.indices.minByOrNull { kotlin.math.abs(HOSTED_HOURS[it] - hours) } ?: 3
        Segmented(HOSTED_LABELS, sel) { hours = HOSTED_HOURS[it] }
        err?.let { Text(it, Modifier.padding(top = 8.dp), color = Red, fontSize = 12.sp) }
        SpacerH(16.dp)
        fun valid(): Boolean = Regex("^https?://", RegexOption.IGNORE_CASE).containsMatchIn(u).also { if (!it) err = "请输入 http(s) 链接" }
        when {
            h == null -> PrimaryButton("添加", enabled = busy == null && u.isNotEmpty(), busy = busy == "new") {
                if (valid()) vm.addSub(u, name.trim(), hours, onDismiss)
            }
            changed -> PrimaryButton("保存", enabled = busy == null && u.isNotEmpty(), busy = busy == "${h.id}:save") {
                if (valid()) vm.saveSub(h.id, u, name.trim(), hours, urlChanged, onDismiss)
            }
            else -> PrimaryButton("立即更新", enabled = busy == null, busy = busy == "${h.id}:update") { vm.updateSub(h.id) }
        }
        if (h != null) {
            SpacerH(10.dp)
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (!h.active) GhostButton("使用此订阅", Modifier.weight(1f), enabled = busy == null, busy = busy == "${h.id}:use") { vm.useSub(h.id, onDismiss) }
                GhostButton("删除", Modifier.weight(1f), enabled = busy == null, busy = busy == "${h.id}:remove") { askRemove = true }
            }
        }
    }
    if (askRemove && h != null) ConfirmSheet("删除订阅？", if (h.active) "当前配置保持不变。" else "不再从这个链接更新。", "删除", danger = true, onDismiss = { askRemove = false }) {
        askRemove = false
        vm.removeSub(h.id, onDismiss)
    }
}

/** 订阅详情：可改链接（写回 config.yaml 并重启）、立即更新 */
@Composable
internal fun SubSheet(vm: AppVm, p: Provider, onDismiss: () -> Unit) {
    val remote = p.vehicleType == "HTTP"
    val cur = vm.providerUrls[p.name]
    var url by remember(cur) { mutableStateOf(cur ?: "") }
    var err by remember { mutableStateOf<String?>(null) }
    val busy = vm.updatingProvider == p.name
    Sheet(p.name, "${p.proxies.size} 个节点" + agoUpdated(p.updatedAt).let { if (it.isNotEmpty()) " · $it" else "" }, onDismiss = { if (!busy) onDismiss() }) {
        if (remote && cur != null) {
            InputField(url, "订阅链接", keyboard = KeyboardType.Uri) { url = it; err = null }
            err?.let { Text(it, Modifier.padding(top = 6.dp), color = Red, fontSize = 12.sp) }
            SpacerH(12.dp)
        }
        val changed = remote && cur != null && url.trim() != cur
        PrimaryButton(
            when { busy -> "正在更新"; changed -> "保存并更新"; else -> "立即更新" },
            enabled = remote && !busy, busy = busy,
        ) {
            if (changed) {
                val u = url.trim()
                if (!Regex("^https?://", RegexOption.IGNORE_CASE).containsMatchIn(u)) err = "请输入 http(s) 链接"
                else vm.editProviderUrl(p.name, u, onDismiss)
            } else vm.updateProvider(p.name, onDismiss)
        }
    }
}


// ======================= 代理模式（honk TUN：settings.conf） =======================

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun ModeScreen(vm: AppVm, focusApps: Boolean, onBack: () -> Unit) {
    LaunchedEffect(Unit) { vm.loadMode() }
    var sheet by remember { mutableStateOf<String?>(null) }   // mtu | dns | table | mark | pref | secret | apps | selftest | diff | appmode
    val appsReq = remember { BringIntoViewRequester() }
    val mp = vm.modePage
    val S = mp?.settings ?: emptyMap()
    val running = vm.modeRunning

    LaunchedEffect(focusApps, mp != null) { if (focusApps && mp != null) { delay(120); appsReq.bringIntoView() } }

    RiseColumn(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = Dim.Page).padding(bottom = 32.dp)) {
        SubHeader("代理模式", onBack) {
            when {
                vm.modeBusy.isNotEmpty() -> StatusPill(vm.modeBusy, "busy")
                mp == null -> StatusPill("读取中")
                !running -> StatusPill("未运行")
                else -> StatusPill("运行中", "ok")
            }
        }
        if (mp == null) {
            if (vm.modeLoadError != null) Note(vm.modeLoadError!!, "err") else EmptyCard("正在读取…")
        } else {
        Segmented(listOf("TUN"), 0) { }
        SpacerH(10.dp)
        Note("root TUN 接管 TCP / UDP，不用 VpnService。改动会重启。")

        // ---- 运行配置 ----
        SectionTitle("运行配置")
        SettingsCard {
            NavRow("查看覆写内容", "为手机运行做的改动", null) { vm.loadDiff(); sheet = "diff" }
            InsetDivider()
            NavRow("回退 DNS", "解析节点域名", S["DNS"]?.ifEmpty { null } ?: "未设置", mono = true) { sheet = "dns" }
        }

        // ---- 网卡 ----
        SectionTitle("网卡")
        SettingsCard {
            NavRow("TUN 网卡", null, S["TUN"] ?: "gander0", mono = true)
            InsetDivider()
            NavRow("MTU", null, S["MTU"] ?: "9000", mono = true) { sheet = "mtu" }
            InsetDivider()
            NavRow("API 地址", null, S["API"] ?: "127.0.0.1:9090", mono = true) { sheet = "api" }
            InsetDivider()
            NavRow("API SECRET", null, if ((S["SECRET"] ?: "").isEmpty()) "未设置" else "已设置") { sheet = "secret" }
        }
        SpacerH(Dim.Gap)
        SettingsCard { NavRow("连通性自检", null) { vm.runSelfTest(); sheet = "selftest" } }

        // ---- 流量范围 ----
        SectionTitle("流量范围")
        SettingsCard {
            SwitchRow("代理 IPv6", null, S["IPV6"] == "1") { vm.modeSave(mapOf("IPV6" to if (it) "1" else "0"), "restart") }
            InsetDivider()
            SwitchRow("代理共享网络", "热点 / USB 共享也走代理", S["TETHER"] == "1") { vm.modeSave(mapOf("TETHER" to if (it) "1" else "0"), "restart") }
            InsetDivider()
            SwitchRow("局域网直连", "私有地址不进 TUN", S["LAN_PROXY"] != "1") { vm.modeSave(mapOf("LAN_PROXY" to if (it) "0" else "1"), "restart") }
        }

        // ---- 分应用代理 ----
        Box(Modifier.bringIntoViewRequester(appsReq)) { SectionTitle("分应用代理") }
        SettingsCard {
            val appm = S["APP_MODE"] ?: "off"
            NavRow("代理范围", null, APPM.firstOrNull { it.first == appm }?.second ?: "全部应用") { sheet = "appmode" }
            if (appm != "off") {
                InsetDivider()
                NavRow("应用名单", null, "${mp.appsCount} 个应用") { vm.loadApps(); sheet = "apps" }
            }
        }

        // ---- 高级 ----
        SectionTitle("高级")
        SettingsCard {
            NavRow("路由标记 fwmark", "自身出站连接的标记，不进 TUN", S["MARK"] ?: "0x40020000", mono = true) { sheet = "mark" }
            InsetDivider()
            NavRow("策略路由表", null, S["TABLE"] ?: "2024", mono = true) { sheet = "table" }
            InsetDivider()
            NavRow("规则优先级", "ip rule 起始 pref", S["PREF"] ?: "8900", mono = true) { sheet = "pref" }
        }
        }
    }

    val sh = sheet
    when {
        sh == null -> {}
        sh == "appmode" -> PickSheet(
            "代理范围",
            listOf(Triple("off", "全部应用", "全部应用走代理"), Triple("blacklist", "黑名单", "名单内直连，其余走代理"), Triple("whitelist", "白名单", "仅名单内走代理")),
            S["APP_MODE"] ?: "off", onDismiss = { sheet = null },
        ) { vm.modeSave(mapOf("APP_MODE" to it), "restart") }
        sh == "mtu" -> NumberSheet("MTU", S["MTU"]?.toIntOrNull() ?: 9000, 1280, 65535, desc = "TUN 网卡 MTU", onDismiss = { sheet = null }) {
            vm.modeSave(mapOf("MTU" to it.toString()), "restart")
        }
        sh == "table" -> NumberSheet("策略路由表", S["TABLE"]?.toIntOrNull() ?: 2024, 100, 65000, desc = "勿与系统路由表冲突", onDismiss = { sheet = null }) {
            vm.modeSave(mapOf("TABLE" to it.toString()), "restart")
        }
        sh == "pref" -> NumberSheet("规则优先级", S["PREF"]?.toIntOrNull() ?: 8900, 1000, 30000, desc = "占用 pref ~ pref+20，需排在系统规则前", onDismiss = { sheet = null }) {
            vm.modeSave(mapOf("PREF" to it.toString()), "restart")
        }
        sh == "mark" -> TextSheet(
            "路由标记 fwmark", initial = S["MARK"] ?: "0x40020000", desc = "低 16 位须为 0",
            validate = { v ->
                val n = markNum(v)
                when {
                    n == null -> "格式不正确"
                    !Regex("^(0x[0-9a-fA-F]{1,8}|[0-9]{1,10})$").matches(v) -> "格式不正确"
                    (n and 0xFFFFL) != 0L -> "低 16 位要为 0"
                    n == 0L -> "不能为 0"
                    else -> null
                }
            },
            onDismiss = { sheet = null },
        ) { sheet = null; vm.modeSave(mapOf("MARK" to it), "restart") }
        sh == "dns" -> TextSheet(
            "回退 DNS", initial = S["DNS"] ?: "", placeholder = "223.5.5.5:53,119.29.29.29:53", desc = "ip:port，逗号分隔；配置的 bootstrap_resolver 优先",
            validate = { v -> if (v.isEmpty() || v.split(',').all { Regex("^(\\d{1,3}(\\.\\d{1,3}){3}|\\[[0-9a-fA-F:]+])(:\\d{1,5})?$").matches(it.trim()) }) null else "格式不正确" },
            onDismiss = { sheet = null },
        ) { sheet = null; vm.modeSave(mapOf("DNS" to it), "restart") }
        sh == "api" -> TextSheet(
            "API 地址", initial = S["API"] ?: "127.0.0.1:9090", placeholder = "127.0.0.1:9090", desc = "端口被占用（如 Clarity）时换一个",
            validate = { v ->
                val m = Regex("^(127\\.0\\.0\\.1|0\\.0\\.0\\.0):(\\d{1,5})$").find(v)
                val port = m?.groupValues?.get(2)?.toIntOrNull()
                if (port == null || port !in 1024..65535) "格式：127.0.0.1:端口（1024–65535）" else null
            },
            onDismiss = { sheet = null },
        ) { sheet = null; vm.saveApi(it) }
        sh == "secret" -> TextSheet(
            "API SECRET", initial = S["SECRET"] ?: "", placeholder = "留空 = 不鉴权", desc = "API 密钥，仅监听 127.0.0.1",
            validate = { v -> if (v.contains('"') || v.contains('\'') || v.contains(' ')) "不能包含引号或空格" else null },
            onDismiss = { sheet = null },
        ) { sheet = null; vm.modeSave(mapOf("SECRET" to it), "restart") }
        sh == "selftest" -> Sheet("连通性自检", "只读，不改动配置。", onDismiss = { sheet = null }) {
            val l = vm.selfTest
            if (l.isNullOrEmpty()) EmptyCard(vm.selfTestMsg ?: "正在检查…")
            else SettingsCard {
                val lv = mapOf("ok" to "正常", "warn" to "注意", "fail" to "异常")
                l.forEachIndexed { i, it ->
                    if (i > 0) InsetDivider()
                    NavRow(it.k, it.v, lv[it.lv], valueColor = when (it.lv) { "ok" -> Green; "warn" -> Amber; "fail" -> Red; else -> null })
                }
            }
        }
        sh == "diff" -> Sheet("覆写内容", "「+」已改动，「!」可能不生效", onDismiss = { sheet = null }) {
            BentoCard(Modifier.fillMaxWidth(), padding = 12.dp) {
                Text(vm.diffText ?: "正在生成…", color = Ink, fontSize = 11.sp, fontFamily = FontFamily.Monospace, lineHeight = 15.sp)
            }
        }
        sh == "apps" -> AppsSheet(vm, S["APP_MODE"] == "whitelist") { sheet = null }
    }
}

private fun markNum(v: String): Long? = try { if (v.startsWith("0x", true)) v.substring(2).toLong(16) else v.toLong() } catch (_: Exception) { null }

private val APPM = listOf("off" to "全部应用", "blacklist" to "黑名单", "whitelist" to "白名单")

/** 应用名单（按包名勾选） */
@Composable
private fun AppsSheet(vm: AppVm, whitelist: Boolean, onDismiss: () -> Unit) {
    var q by remember { mutableStateOf("") }
    val picked = remember { mutableStateListOf<String>() }
    var inited by remember { mutableStateOf(false) }
    val apps = vm.apps
    LaunchedEffect(apps) { if (apps != null && !inited) { picked.clear(); picked.addAll(apps.filter { it.sel }.map { it.pkg }); inited = true } }
    Sheet("应用名单", if (whitelist) "仅勾选的应用走代理。" else "勾选的应用直连。", onDismiss = onDismiss) {
        SearchField(q, "搜索包名", mono = true) { q = it }
        SpacerH(8.dp)
        if (apps == null) EmptyCard(vm.appsMsg ?: "正在读取已安装应用…")
        else {
            val ql = q.trim().lowercase()
            val shown = apps.filter { ql.isEmpty() || it.pkg.lowercase().contains(ql) }
                .sortedWith(compareByDescending<AppPkg> { it.pkg in picked }.thenBy { it.pkg }).take(300)
            Text("已选 ${picked.size} 个", color = Gray, fontSize = 12.sp)
            SpacerH(6.dp)
            if (shown.isEmpty()) EmptyCard("没有匹配的应用")
            else SettingsCard {
                shown.forEachIndexed { i, a ->
                    if (i > 0) InsetDivider()
                    val on = a.pkg in picked
                    Row(
                        Modifier.fillMaxWidth().clickable { if (on) picked.remove(a.pkg) else picked.add(a.pkg) }.padding(horizontal = Dim.RowPadH, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(a.pkg, Modifier.weight(1f), color = Ink, fontSize = 13.sp, fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        CheckDot(on) { if (on) picked.remove(a.pkg) else picked.add(a.pkg) }
                    }
                }
            }
        }
        SpacerH(12.dp)
        PrimaryButton("保存名单", enabled = apps != null, busy = vm.appsSaving) { vm.saveApps(picked.toList(), onDismiss) }
    }
}

// ======================= Wi-Fi 智能启停（smart.sh，移植自 Clarity） =======================

@Composable
fun SmartScreen(vm: AppVm, onBack: () -> Unit) {
    LaunchedEffect(Unit) { vm.loadSmart() }
    var sheet by remember { mutableStateOf<String?>(null) }   // cell | nonet | debounce
    var input by remember { mutableStateOf("") }
    val S = vm.settingsMap
    val on = S["SMART"] == "1"

    RiseColumn(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = Dim.Page).padding(bottom = 32.dp)) {
        SubHeader("智能启停", onBack) {
            OrangeSwitch(on, vm.settingsLoaded && vm.smartSupported == true && !vm.smartBusy) { v -> vm.setSmart(v) }
        }
        if (!vm.settingsLoaded) {
            if (vm.smartError != null) Note(vm.smartError!!, "err") else EmptyCard("正在读取…")
        } else if (vm.smartSupported == false) {
            Note("模块太旧，请先更新模块", "warn")
        } else {

        // ---- 当前网络 ----
        val s = vm.smart
        val net = mapOf("wifi" to "Wi-Fi", "cellular" to "移动数据", "none" to "无网络", "unknown" to "无法识别网络")
        var title: String
        var desc: String? = null
        var icon = Glyph.Wifi
        var tag: Pair<String, Boolean>? = null
        if (vm.smartDetecting && s.net == null) { title = "正在识别网络…" }
        else if (s.net == "wifi") {
            title = s.ssid ?: "已连接 Wi-Fi"
            if (s.ssid == null) desc = "读不到 SSID，可手动添加" else tag = (if (s.inList) "名单内" else "名单外") to s.inList
        } else { title = net[s.net] ?: "网络未知"; icon = if (s.net == "cellular") Glyph.Cell else Glyph.WifiOff }
        if (desc == null) {
            val dec = mapOf("start" to "启动代理", "stop" to "暂停代理", "keep" to "保持现状")
            desc = if (!on) "未启用" else "判定：" + (dec[s.would] ?: "保持现状") + (s.reason?.let { " · 上次$it" } ?: "")
            if (on && s.daemon == false) desc = "守护未运行，请重开开关"
        }
        BentoCard(Modifier.fillMaxWidth()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(44.dp).clip(RoundedCornerShape(14.dp)).background(OrangeSoft), contentAlignment = Alignment.Center) {
                    Icon(icon, null, Modifier.size(22.dp), tint = Orange)
                }
                SpacerW(12.dp)
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(title, Modifier.weight(1f, fill = false), color = Ink, fontSize = Type.CardTitle, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        tag?.let { SpacerW(6.dp); if (it.second) Tag(it.first, GreenSoft, Green) else Tag(it.first, OrangeSoft, Orange) }
                    }
                    Text(desc ?: "", color = Gray, fontSize = Type.Small, maxLines = 2)
                }
            }
        }

        // ---- 命中动作 ----
        val mode = if (S["SMART_MODE"] == "start_on_match") "start_on_match" else "stop_on_match"
        SectionTitle("连上名单内 Wi-Fi 时")
        val modes = listOf("stop_on_match", "start_on_match")
        Segmented(listOf("暂停代理", "启动代理"), modes.indexOf(mode)) { i ->
            val v = modes[i]
            vm.setSettingAsync(mapOf("SMART_MODE" to v), if (v == "stop_on_match") "名单内暂停" else "仅名单内启动")
        }
        SpacerH(8.dp)
        Note(if (mode == "stop_on_match") "名单外的 Wi-Fi 启动代理" else "名单外的 Wi-Fi 暂停代理")

        // ---- Wi-Fi 名单 ----
        SectionTitle("Wi-Fi 名单", "＋ 当前网络") { vm.ssidAddCurrent() }
        Box(Modifier.fillMaxWidth().animateContentSize(Motion.tween(Motion.BASE))) { SettingsCard {
            vm.ssids.forEachIndexed { i, n ->
                if (i > 0) InsetDivider()
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 50.dp).pulseAlpha(vm.removingSsid == n, 0.25f, 900, rest = 0.4f).enterRise(0, Motion.BASE, 6.dp).padding(start = Dim.RowPadH, end = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                        Text(n, Modifier.weight(1f, fill = false), color = Ink, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (n == s.ssid) { SpacerW(6.dp); Tag("当前", OrangeSoft, Orange) }
                    }
                    Box(Modifier.size(36.dp).pressable(CircleShape, Color.Transparent, 0.9f, enabled = vm.removingSsid == null) { vm.ssidRemove(n) }, contentAlignment = Alignment.Center) {
                        Icon(Glyph.Close, "移除 $n", Modifier.size(15.dp), tint = Gray)
                    }
                }
            }
            if (vm.ssids.isNotEmpty()) InsetDivider()
            Row(Modifier.fillMaxWidth().heightIn(min = 50.dp).padding(start = Dim.RowPadH, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) {
                    if (input.isEmpty()) Text("SSID，支持 前缀* / *后缀", color = Gray, fontSize = 14.sp, maxLines = 1)
                    BasicTextField(input, { input = it }, singleLine = true, textStyle = TextStyle(color = Ink, fontSize = 14.sp), cursorBrush = SolidColor(Orange), modifier = Modifier.fillMaxWidth())
                }
                Text(
                    "添加",
                    Modifier.pressable(RoundedCornerShape(10.dp), Orange, 0.95f) { val v = input.trim(); vm.ssidAdd(v); if (v.isNotEmpty() && v !in vm.ssids) input = "" }.padding(horizontal = 12.dp, vertical = 6.dp),
                    color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold,
                )
            }
        } }

        // ---- 其他网络 ----
        SectionTitle("其他网络")
        SettingsCard {
            NavRow("移动数据", null, actLabel(S["SMART_ON_CELLULAR"] ?: "start")) { sheet = "cell" }
            InsetDivider()
            NavRow("无网络", null, actLabel(S["SMART_ON_NO_NET"] ?: "keep")) { sheet = "nonet" }
            InsetDivider()
            NavRow("切换防抖", null, (S["SMART_DEBOUNCE"] ?: "3") + " 秒") { sheet = "debounce" }
        }
        SpacerH(Dim.Gap)
        Note("手动启停保持到下次切换网络。SSID 可被仿冒，勿作安全策略。")
        }
    }

    when (sheet) {
        "cell" -> PickSheet("移动数据时", ACT, S["SMART_ON_CELLULAR"] ?: "start", onDismiss = { sheet = null }) { vm.setSettingAsync(mapOf("SMART_ON_CELLULAR" to it)) }
        "nonet" -> PickSheet("无网络时", ACT, S["SMART_ON_NO_NET"] ?: "keep", onDismiss = { sheet = null }) { vm.setSettingAsync(mapOf("SMART_ON_NO_NET" to it)) }
        "debounce" -> NumberSheet("切换防抖", S["SMART_DEBOUNCE"]?.toIntOrNull() ?: 3, 1, 60, "秒", onDismiss = { sheet = null }) { vm.setSettingAsync(mapOf("SMART_DEBOUNCE" to it.toString())) }
    }
}

private val ACT = listOf(Triple("start", "启动代理", null), Triple("stop", "暂停代理", null), Triple("keep", "保持现状", null))
private fun actLabel(v: String) = ACT.firstOrNull { it.first == v }?.second ?: "保持现状"

// ======================= 通用设置 =======================

@Composable
fun MoreScreen(vm: AppVm, openSub: (Sub) -> Unit, openUrl: (String) -> Unit, onBack: () -> Unit) {
    LaunchedEffect(Unit) { vm.loadMore(); vm.checkUpdates() }
    var sheet by remember { mutableStateOf<String?>(null) }   // motion | delay | max
    val S = vm.settingsMap
    val st = vm.status

    RiseColumn(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = Dim.Page).padding(bottom = 32.dp)) {
        SubHeader("通用设置", onBack)

        // ---- 外观 ----
        SectionTitle("外观")
        val themes = listOf("system", "light", "dark")
        Segmented(listOf("跟随系统", "浅色", "深色"), themes.indexOf(ThemeState.mode).coerceAtLeast(0)) { ThemeState.setTheme(themes[it]) }
        SpacerH(12.dp)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            ThemeState.ACCENTS.forEach { (k, c, label) ->
                val on = ThemeState.accent == k
                Box(
                    Modifier.size(36.dp).pressable(CircleShape, c, 0.9f) { ThemeState.setAccentColor(k) }
                        .then(if (on) Modifier.border(3.dp, Ink, CircleShape) else Modifier),
                    contentAlignment = Alignment.Center,
                ) {
                    val sc = animateFloatAsState(if (on) 1f else 0f, Motion.tween(260, Motion.EaseSpring), label = "accent")
                    Icon(Glyph.Check, label, Modifier.size(16.dp).graphicsLayer { scaleX = sc.value; scaleY = sc.value; alpha = sc.value.coerceIn(0f, 1f) }, tint = Color.White)
                }
            }
        }
        SpacerH(10.dp)
        SettingsCard {
            SwitchRow("动画效果", null, ThemeState.motion != "off", true) { ThemeState.setMotionTier(if (it) "full" else "off") }
        }

        // ---- 启动与守护 ----
        SectionTitle("启动与守护")
        SettingsCard {
            SwitchRow("开机自动启动", null, S["ENABLE"] != "0", vm.settingsLoaded) { vm.setSettingAsync(mapOf("ENABLE" to if (it) "1" else "0")) }
            InsetDivider()
            NavRow("启动延迟", null, (S["BOOT_DELAY"]?.ifEmpty { null } ?: "5") + " 秒", enabled = vm.settingsLoaded) { sheet = "delay" }
            InsetDivider()
            NavRow("重启 Gander", "会断网几秒", null, enabled = vm.powerBusy == null && vm.running) { sheet = "restart" }
        }
        SpacerH(Dim.Gap)
        Note("引擎退出后自动重启并清理路由。")

        // ---- 引擎与数据 ----
        SectionTitle("引擎与数据")
        SettingsCard {
            NavRow("引擎", null, st.version.ifEmpty { "gander-tund" }, mono = true)
            InsetDivider()
            NavRow("更新 GeoData", null, if (vm.updating == "geodata") "正在更新…" else null, enabled = vm.updating == null, busy = vm.updating == "geodata") { vm.runUpdate("geodata") }
        }

        // ---- 关于 ----
        SectionTitle("关于")
        SettingsCard {
            NavRow("数据目录", null, Root.DATA, mono = true)
            InsetDivider()
            // 有新版本时右侧显示「新版本 bN」，点一下下载并安装
            val au = vm.appUpdate
            NavRow(
                "App 版本", null,
                when {
                    vm.selfUpdating == "app" -> "正在更新…"
                    au != null -> "新版本 " + au.tag.removePrefix("gander-")
                    vm.updateCheck == "checking" -> "检查中…"
                    vm.updateCheck == "fail" -> BuildConfig.VERSION_NAME + " · 检查失败"
                    else -> BuildConfig.VERSION_NAME
                },
                mono = au == null && vm.selfUpdating != "app",
                valueColor = if (au != null) Orange else null,
                busy = vm.selfUpdating == "app",
                chevron = au != null,
                onClick = when {
                    vm.selfUpdating != null -> null
                    au != null -> ({ vm.updateApp() })
                    else -> ({ vm.checkUpdates(force = true) })
                },
            )
            InsetDivider()
            val mu = vm.moduleUpdate
            val mod = vm.moduleActive
            NavRow(
                "Gander 模块", null,
                when {
                    vm.selfUpdating == "module" -> "正在更新…"
                    mu != null -> "新版本 " + mu.moduleVersion.substringAfterLast('-')
                    vm.moduleNeedsReboot -> "重启后生效"
                    else -> mod?.activeVersion?.ifEmpty { null } ?: BuildConfig.MODULE_VERSION
                },
                mono = mu == null && !vm.moduleNeedsReboot && vm.selfUpdating != "module",
                valueColor = if (mu != null || vm.moduleNeedsReboot) Orange else null,
                busy = vm.selfUpdating == "module",
                chevron = mu != null || vm.moduleNeedsReboot,
                onClick = when {
                    vm.selfUpdating != null -> null
                    mu != null -> ({ vm.updateModule() })
                    vm.moduleNeedsReboot -> ({ sheet = "reboot" })
                    else -> null
                },
            )
        }
        SpacerH(Dim.Gap)
        Note("更新来自 GitHub 的 gander-b* 发布")
    }

    when (sheet) {
        "delay" -> NumberSheet("启动延迟", S["BOOT_DELAY"]?.toIntOrNull() ?: 5, 0, 120, "秒", onDismiss = { sheet = null }) { vm.setSettingAsync(mapOf("BOOT_DELAY" to it.toString())) }
        "restart" -> ConfirmSheet("重启 Gander？", "断网几秒，配置不变", okText = "重启", onDismiss = { sheet = null }) { sheet = null; vm.restartCore() }
        "reboot" -> ConfirmSheet("重启手机", "模块已更新，重启后生效。", okText = "立即重启", onDismiss = { sheet = null }) { sheet = null; vm.rebootPhone() }
    }
}


// ======================= 日志（运行日志 / 引擎日志 / 诊断） =======================

@Composable
fun LogsScreen(vm: AppVm, onBack: () -> Unit) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var askClear by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { vm.setLevel("all") }
    Polling(3000) {
        when (tab) {
            0 -> vm.pullLog()
            1 -> vm.loadEngineLog()
        }
    }
    LaunchedEffect(tab) { if (tab == 2 && vm.diagText.isEmpty()) vm.runDiag() }
    val text = when (tab) {
        0 -> vm.logLines.joinToString("\n")
        1 -> vm.engineLog
        else -> vm.diagText
    }
    val scroll = rememberScrollState()
    val scope = rememberCoroutineScope()
    val ctx = LocalContext.current
    // 日志跟随末尾；诊断从顶部读
    LaunchedEffect(tab, text) { if (tab != 2) scroll.scrollTo(scroll.maxValue) }
    LaunchedEffect(tab) { if (tab == 2) scroll.scrollTo(0) }
    Column(Modifier.fillMaxSize().navigationBarsPadding().padding(horizontal = Dim.Page)) {
        SubHeader("日志", onBack) {
            RoundButton(Glyph.Copy, Card, Ink, desc = "复制") {
                if (text.isNotBlank()) {
                    ctx.getSystemService(ClipboardManager::class.java)
                        ?.setPrimaryClip(ClipData.newPlainText(listOf("运行日志", "引擎日志", "诊断")[tab], text))
                    vm.toast = "已复制"
                }
            }
            RoundButton(Glyph.Refresh, Card, Ink, busy = tab == 2 && vm.diagBusy, desc = "刷新") {
                when (tab) {
                    0 -> scope.launch { vm.pullLog() }
                    1 -> scope.launch { vm.loadEngineLog() }
                    else -> vm.runDiag()
                }
            }
        }
        Segmented(listOf("运行日志", "引擎日志", "诊断"), tab) { tab = it }
        SpacerH(6.dp)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                when (tab) {
                    0 -> "启停记录与引擎输出（run/gander.log）"
                    1 -> "引擎实时日志（已脱敏）"
                    else -> "版本、状态、路由、节点路径"
                },
                Modifier.weight(1f), color = Gray, fontSize = Type.Small, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            when (tab) {
                0 -> Pill("清空") { askClear = true }
                2 -> Pill("导出诊断") { vm.exportDiag() }
            }
        }
        SpacerH(8.dp)
        BentoCard(Modifier.fillMaxWidth().weight(1f).padding(bottom = Dim.Page), padding = 12.dp) {
            Box(Modifier.fillMaxSize().verticalScroll(scroll).horizontalScroll(rememberScrollState())) {
                Text(text.ifEmpty { if (tab == 0 && vm.logLoaded) "（暂无日志）" else "读取中…" }, color = Ink, fontSize = 11.sp, fontFamily = FontFamily.Monospace, lineHeight = 14.sp)
            }
        }
    }
    if (askClear) {
        ConfirmSheet("清空日志？", "清空当前日志，导出的诊断不受影响", "清空", danger = true, onDismiss = { askClear = false }) { vm.clearLog() }
    }
}
