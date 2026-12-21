package dev.honktun.gander

import androidx.compose.animation.core.Animatable
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// ======================= 配置：订阅卡片、编辑器（Honk Box ConfigScreens 对应）=======================

internal fun gb(n: Long): String {
    if (n >= 1073741824L) {
        val g = n / 1073741824.0
        val s = if (g >= 100) String.format(Locale.US, "%.0f", g) else String.format(Locale.US, if (g >= 10) "%.1f" else "%.2f", g).trimEnd('0').trimEnd('.')
        return "$s GB"
    }
    return fmtBytes(n)
}

/** 订阅卡：名称 · 使用中 / 待机、流量进度、到期 · 更新时间 */
@Composable
internal fun SubCard(p: Provider, exitNode: String?, onClick: () -> Unit) {
    val info = p.sub
    val inUse = exitNode != null && p.proxies.any { it.name == exitNode }
    val right = buildList {
        if (info != null && info.expire > 0) add(SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(info.expire * 1000)) + " 到期")
        else if (info != null) add("长期")
        agoUpdated(p.updatedAt).takeIf { it.isNotEmpty() }?.let { add(it) }
    }.joinToString(" · ")
    BentoCard(Modifier.fillMaxWidth(), onClick = onClick) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(p.name, Modifier.weight(1f), color = Ink, fontSize = Type.CardTitle, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (inUse) Tag("使用中", GreenSoft, Green) else Tag("待机")
        }
        SpacerH(10.dp)
        if (info != null && info.total > 0) {
            val used = info.upload + info.download
            val pct = (used.toFloat() / info.total).coerceIn(0f, 1f)
            // 用量条从 0 长到当前比例（同速率柱 700ms ease-out），只在绘制阶段读进度
            val prog = remember { Animatable(if (Motion.on) 0f else pct) }
            LaunchedEffect(pct) { prog.animateTo(pct, Motion.tween(700, Motion.EaseOut)) }
            val fill = if (pct > 0.9f) Red else Orange
            Box(
                Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(Beige).drawBehind {
                    val w = size.width * prog.value
                    if (w > 0f) drawRoundRect(fill, size = Size(w, size.height), cornerRadius = CornerRadius(size.height / 2, size.height / 2))
                },
            )
            SpacerH(8.dp)
            Row {
                Text("已用 ${gb(used)} / ${gb(info.total)}", Modifier.weight(1f), color = Gray, fontSize = Type.Small, maxLines = 1)
                Text(right, color = Gray, fontSize = Type.Small, maxLines = 1)
            }
        } else {
            Row {
                Text("${p.proxies.size} 个节点" + if (p.vehicleType == "HTTP") "" else " · 本地", Modifier.weight(1f), color = Gray, fontSize = Type.Small, maxLines = 1)
                Text(right, color = Gray, fontSize = Type.Small, maxLines = 1)
            }
        }
    }
}

// ======================= 编辑配置（你的 dae 配置源；保存时覆写成 config.dae） =======================

private const val MAX_EDIT = 500 * 1024

@Composable
fun EditorScreen(vm: AppVm, onBack: () -> Unit) {
    LaunchedEffect(Unit) { vm.loadConfig() }
    var value by remember { mutableStateOf(TextFieldValue("")) }
    var original by remember { mutableStateOf<String?>(null) }
    var sheet by remember { mutableStateOf<String?>(null) }   // import | sub | backups | leave
    val loaded = vm.cfgText
    LaunchedEffect(loaded) {
        if (loaded != null) { value = TextFieldValue(loaded); original = loaded }
    }
    val readOnly = loaded == null || value.text.length > MAX_EDIT
    val dirty = original != null && value.text != original
    BackHandler(enabled = dirty) { sheet = "leave" }

    // 错误里提到行号就跳过去并选中该行
    fun jumpTo(msg: String) {
        val m = Regex("line\\s+(\\d+)|:(\\d+):", RegexOption.IGNORE_CASE).find(msg) ?: return
        val ln = (m.groupValues[1].ifEmpty { m.groupValues[2] }).toIntOrNull() ?: return
        val lines = value.text.split('\n')
        var idx = 0
        for (i in 0 until minOf(ln - 1, lines.size)) idx += lines[i].length + 1
        val len = lines.getOrNull(ln - 1)?.length ?: 0
        value = value.copy(selection = TextRange(idx.coerceAtMost(value.text.length), (idx + len).coerceAtMost(value.text.length)))
    }
    LaunchedEffect(vm.cfgError) { vm.cfgError?.let { jumpTo(it) } }
    // 保存失败时错误条抖动（.shake），保存成功时按钮上描出对勾（.check draw）
    var shakeN by remember { mutableIntStateOf(0) }
    var savedN by remember { mutableIntStateOf(0) }
    LaunchedEffect(vm.cfgSaving) { if (!vm.cfgSaving && vm.cfgError != null) shakeN++ }

    Column(Modifier.fillMaxSize().navigationBarsPadding().imePadding().padding(horizontal = Dim.Page)) {
        SubHeader("编辑配置", { if (dirty) sheet = "leave" else onBack() })
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Pill("校验", enabled = !readOnly && !vm.cfgSaving, busy = vm.validating) { vm.validateConfig(value.text) }
            Pill("添加节点订阅", enabled = !readOnly) { sheet = "sub" }
            Pill("备份/回滚") { vm.loadBackups(); sheet = "backups" }
        }
        androidx.compose.foundation.layout.Spacer(Modifier.padding(top = 8.dp))
        when {
            vm.cfgError != null -> Text(vm.cfgError!!, Modifier.shake(shakeN).fillMaxWidth().heightIn(max = 120.dp).clip(RoundedCornerShape(12.dp)).background(RedSoft).verticalScroll(rememberScrollState()).padding(10.dp), color = Red, fontSize = 12.sp)
            loaded != null && value.text.length > MAX_EDIT -> Note("文件超过 500KB，只读。", "warn")
            dirty -> Text("● 未保存", Modifier.enterRise(0, Motion.FAST, 4.dp), color = Orange, fontSize = 12.sp)
        }
        androidx.compose.foundation.layout.Spacer(Modifier.padding(top = 6.dp))
        BentoCard(Modifier.fillMaxWidth().weight(1f), padding = 12.dp) {
            val err = vm.cfgLoadError
            if (loaded == null) {
                Text(err ?: "加载中…", Modifier.clickable(enabled = err != null) { vm.loadConfig() }, color = if (err != null) Red else Gray, fontSize = 13.sp)
                if (err != null) Text("点击此处重试", color = Gray, fontSize = 12.sp)
            } else {
                val style = TextStyle(color = Ink, fontSize = 12.sp, lineHeight = 17.sp, fontFamily = FontFamily.Monospace)
                Row(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    val count = value.text.count { it == '\n' } + 1
                    Text((1..count).joinToString("\n"), Modifier.padding(end = 8.dp), style = style.copy(color = Gray, textAlign = TextAlign.End))
                    Box(Modifier.weight(1f).horizontalScroll(rememberScrollState())) {
                        BasicTextField(
                            value, { if (!readOnly) value = it }, readOnly = readOnly, textStyle = style,
                            cursorBrush = SolidColor(Orange), modifier = Modifier.widthIn(min = 300.dp),
                        )
                    }
                }
            }
        }
        androidx.compose.foundation.layout.Spacer(Modifier.padding(top = 10.dp))
        Row(Modifier.padding(bottom = Dim.Page), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            val canSave = loaded != null && !readOnly
            Box(Modifier.weight(1f)) {
                PrimaryButton(if (vm.cfgSaving) "正在应用" else "保存并应用", enabled = canSave, busy = vm.cfgSaving) {
                    vm.saveConfig(value.text, true) { original = value.text; savedN++ }
                }
                SuccessCheck(savedN, Color.White, Modifier.align(Alignment.CenterEnd).padding(end = 14.dp))
            }
            GhostButton("仅保存", Modifier.weight(1f), enabled = canSave && !vm.cfgSaving) {
                vm.saveConfig(value.text, false) { original = value.text; savedN++ }
            }
        }
    }

    when (sheet) {
        "leave" -> ConfirmSheet("放弃修改？", "配置的改动还没保存。", "放弃", danger = true, onDismiss = { sheet = null }) { onBack() }
        "sub" -> SubInsertSheet(onDismiss = { sheet = null }) { nm, url ->
            val r = DaeEdit.insertSub(value.text, nm, url)
            if (r == null) vm.toast = "已存在同名订阅：$nm"
            else {
                value = TextFieldValue(r)
                sheet = null
                vm.toast = "已插入 $nm，记得在策略组里用 filter: subtag($nm)"
            }
        }
        "backups" -> Sheet("备份 / 回滚", onDismiss = { sheet = null }) {
            val list = vm.backups
            when {
                list == null -> EmptyCard("正在读取…")
                list.isEmpty() -> EmptyCard("暂无备份")
                else -> SettingsCard {
                    list.forEachIndexed { i, b ->
                        if (i > 0) InsetDivider()
                        Row(Modifier.fillMaxWidth().padding(horizontal = Dim.RowPadH, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(b.id, color = Ink, fontSize = 13.sp, fontFamily = FontFamily.Monospace, maxLines = 1)
                                Text(b.time + "  ·  " + String.format(java.util.Locale.US, "%.1f KB", b.size / 1024.0), color = Gray, fontSize = Type.Small)
                            }
                            Pill("还原") { vm.restoreBackup(b.id) { sheet = null } }
                        }
                    }
                }
            }
        }
    }
    if (vm.askRollback) {
        ConfirmSheet(
            "回滚到保存前的配置？",
            "新配置没能让 honk 启动，可回到保存前的版本。",
            "回滚并重启", danger = true, onDismiss = { vm.askRollback = false },
        ) { vm.rollbackLatest() }
    }
}

@Composable
private fun SubInsertSheet(onDismiss: () -> Unit, onInsert: (String, String) -> Unit) {
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var err by remember { mutableStateOf<String?>(null) }
    Sheet("添加节点订阅", "插入 subscription { } 块，保存后生效；更新间隔等在 global 里设置。", onDismiss = onDismiss) {
        InputField(name, "名称（tag）") { name = it }
        androidx.compose.foundation.layout.Spacer(Modifier.padding(top = 8.dp))
        InputField(url, "订阅链接", keyboard = KeyboardType.Uri) { url = it; err = null }
        err?.let { Text(it, Modifier.padding(top = 8.dp), color = Red, fontSize = 12.sp) }
        androidx.compose.foundation.layout.Spacer(Modifier.padding(top = 12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            PrimaryButton("插入", Modifier.weight(1f)) {
                val nm = name.trim().ifEmpty { "my_sub" }.replace(Regex("[^A-Za-z0-9_.\\-]"), "_")
                val u = url.trim()
                if (!Regex("^https?://", RegexOption.IGNORE_CASE).containsMatchIn(u)) err = "请填写有效的订阅链接（http/https）"
                else onInsert(nm, u)
            }
            GhostButton("取消", Modifier.weight(1f)) { onDismiss() }
        }
    }
}
