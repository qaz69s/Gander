package dev.gander.app

import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Color as AColor
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.snap
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.concurrent.thread

/**
 * 原生 Jetpack Compose 界面（取代 WebView + JS 桥）。
 * 启动流程与原来一致：取 root → 检查模块（安装 / 更新 / 待重启）→ 主界面。
 */
class MainActivity : ComponentActivity() {
    /** 从更新通知进来：跳到设置页 */
    var openSettings by mutableStateOf(false)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getStringExtra("open") == "settings") openSettings = true
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null && intent?.getStringExtra("open") == "settings") openSettings = true
        Prefs.init(applicationContext)
        ThemeState.load()
        Motion.observeSystem(this)
        applyBars(ThemeState.dark)
        setContent { GanderRoot(this) }
        UpdateCheck.schedule(applicationContext)
        if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            val boot = getSharedPreferences("boot", MODE_PRIVATE)
            if (!boot.getBoolean("askedNotify", false)) {
                boot.edit().putBoolean("askedNotify", true).apply()
                requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        Motion.readSystem(this)
    }

    override fun onDestroy() {
        Motion.stopObserving(this)
        super.onDestroy()
    }

    fun applyBars(dark: Boolean) {
        val style = if (dark) SystemBarStyle.dark(AColor.TRANSPARENT) else SystemBarStyle.light(AColor.TRANSPARENT, AColor.TRANSPARENT)
        enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
    }

    fun openUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "没有可以打开链接的应用", Toast.LENGTH_SHORT).show()
        }
    }
}

enum class Tab(val icon: ImageVector, val label: String) {
    Home(Glyph.Home, "概览"),
    Proxies(Glyph.Globe, "节点"),
    Conns(Glyph.Swap, "连接"),
    Settings(Glyph.Gear, "设置"),
}

/** 设置下的子页面 */
enum class Sub { Mode, Smart, More, Log, Editor, Subs }

/** 启动阶段 */
private sealed interface Boot {
    data class Splash(val msg: String) : Boot
    data object NoRoot : Boot
    data class Ask(val title: String, val msg: String, val pos: String, val neg: String, val onPos: String, val onNeg: String) : Boot
    data object Installing : Boot
    data object Ready : Boot
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun GanderRoot(act: MainActivity) {
    ThemeState.systemDark = isSystemInDarkTheme()
    val dark = ThemeState.dark
    LaunchedEffect(dark) { act.applyBars(dark) }

    // 上次检查通过（同一个内置模块版本）就直接进主界面，root / 模块检查在后台跑；
    // 只有检查结果不是“正常”时才切到对应的提示。避免每次冷启动都在转圈页等 su 启动好几秒。
    val bootPrefs = remember { act.getSharedPreferences("boot", android.content.Context.MODE_PRIVATE) }
    val bootOkKey = BuildConfig.MODULE_VERSION
    var boot by remember {
        mutableStateOf<Boot>(if (bootPrefs.getString("okFor", null) == bootOkKey) Boot.Ready else Boot.Splash("正在获取 root 权限…"))
    }
    val installLog = remember { mutableStateListOf<String>() }
    var installOk by remember { mutableStateOf<Boolean?>(null) }
    var checkSeq by remember { mutableStateOf(0) }
    val ctx = LocalContext.current

    LaunchedEffect(checkSeq) {
        val fast = boot is Boot.Ready
        if (!fast) boot = Boot.Splash("正在获取 root 权限…")
        // 快速进入时主界面已经在用常驻 shell，这里不再额外预热
        if (!fast) repeat(2) { thread { ShellPool.run(":", 15_000) } }
        val root = withContext(Dispatchers.IO) { RootShell.hasRoot(force = true) }
        if (!root) { bootPrefs.edit().remove("okFor").apply(); boot = Boot.NoRoot; return@LaunchedEffect }
        if (!fast) boot = Boot.Splash("正在检查模块…")
        val st = withContext(Dispatchers.IO) { ModuleManager.state() }
        val bundled = BuildConfig.MODULE_VERSION
        val next = when {
            !st.installed && st.pendingReboot -> Boot.Ask("需要重启", "模块已安装，重启手机后生效。", "立即重启", "稍后", "reboot", "exit")
            !st.installed && st.legacy -> Boot.Ask("换成 Gander 模块", "检测到旧模块 honk_tun。安装 Gander 模块（$bundled）会迁移配置并卸载旧模块，重启生效。", "安装", "退出", "install", "exit")
            !st.installed -> Boot.Ask("安装 Gander 模块", "App 内置 $bundled，安装后重启一次。", "安装", "退出", "install", "exit")
            st.removing -> Boot.Ask("模块将被卸载", "模块已在管理器里标记为卸载，重启后会移除。要重新安装吗？", "重新安装", "仍然打开", "install", "open")
            st.outdated -> Boot.Ask("有新版本模块", "已安装 ${st.activeVersion}，App 内置 $bundled。现在更新吗？（更新后重启生效）", "更新", "暂不", "install", "open")
            else -> {
                if (st.disabled) Toast.makeText(ctx, "模块已在管理器中被禁用", Toast.LENGTH_LONG).show()
                Boot.Ready
            }
        }
        if (next is Boot.Ready) bootPrefs.edit().putString("okFor", bootOkKey).apply()
        else bootPrefs.edit().remove("okFor").apply()
        if (!(fast && next is Boot.Ready)) boot = next
    }

    val scheme = if (dark) darkColorScheme(primary = Orange, background = Cream, surface = Card, onSurface = Ink)
    else lightColorScheme(primary = Orange, background = Cream, surface = Card, onSurface = Ink)

    MaterialTheme(colorScheme = scheme, motionScheme = GanderMotionScheme) {
        Box(Modifier.fillMaxSize().background(Cream)) {
            fun doAction(a: String) {
                when (a) {
                    "reboot" -> thread { ModuleManager.reboot() }
                    "exit" -> act.finish()
                    "open" -> boot = Boot.Ready
                    "install" -> {
                        boot = Boot.Installing
                        installLog.clear(); installOk = null
                        thread {
                            val ok = ModuleManager.install(act) { line -> act.runOnUiThread { installLog.add(line) } }
                            act.runOnUiThread { installOk = ok }
                        }
                    }
                }
            }
            when (val b = boot) {
                is Boot.Ready -> {
                    LaunchedEffect(Unit) { Root.warmup() }
                    GanderApp(act)
                }
                is Boot.Splash -> Splash(b.msg)
                is Boot.NoRoot -> {
                    Splash("")
                    BootDialog(
                        "需要 root 权限",
                        "请在 Magisk / KernelSU / APatch 中允许 Gander 的 root 权限后重试。",
                        "重试", { checkSeq++ }, "退出", { act.finish() },
                    )
                }
                is Boot.Ask -> {
                    Splash("")
                    BootDialog(b.title, b.msg, b.pos, { doAction(b.onPos) }, b.neg, { doAction(b.onNeg) })
                }
                is Boot.Installing -> InstallScreen(installLog, installOk, onReboot = { thread { ModuleManager.reboot() } }, onLater = { act.finish() }, onRetry = { doAction("install") })
            }
        }
    }
}

@Composable
private fun Splash(msg: String) {
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        CircularProgressIndicator(color = Orange)
        if (msg.isNotEmpty()) {
            Text(msg, Modifier.padding(top = 16.dp), color = Gray, fontSize = 14.sp)
        }
    }
}

@Composable
private fun BootDialog(title: String, msg: String, pos: String, onPos: () -> Unit, neg: String, onNeg: () -> Unit) {
    AlertDialog(
        onDismissRequest = {},
        title = { Text(title, fontSize = 18.sp, fontWeight = FontWeight.Bold, color = Ink) },
        text = { Text(msg, color = Ink, fontSize = 14.sp) },
        confirmButton = { TextButton(onPos) { Text(pos, color = Orange, fontWeight = FontWeight.Bold) } },
        dismissButton = { TextButton(onNeg) { Text(neg, color = Gray) } },
        containerColor = Card,
    )
}

/** 安装模块：进度 + 输出日志（Honk Box ModuleInstallHost 的样式） */
@Composable
private fun InstallScreen(log: List<String>, ok: Boolean?, onReboot: () -> Unit, onLater: () -> Unit, onRetry: () -> Unit) {
    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().padding(Dim.Page)) {
        Text(
            when (ok) { null -> "正在安装模块…"; true -> "安装完成，重启后生效"; false -> "安装失败" },
            color = if (ok == false) Red else Ink, fontSize = 20.sp, fontWeight = FontWeight.Black,
        )
        Text("内置模块 ${BuildConfig.MODULE_VERSION}", color = Gray, fontSize = 12.sp)
        SpacerH(12.dp)
        if (ok == null) { LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange, trackColor = Beige); SpacerH(12.dp) }
        val scroll = rememberScrollState()
        LaunchedEffect(log.size) { scroll.animateScrollTo(scroll.maxValue) }
        BentoCard(Modifier.fillMaxWidth().weight(1f), padding = 14.dp) {
            Box(Modifier.fillMaxSize().verticalScroll(scroll).horizontalScroll(rememberScrollState())) {
                Text(log.joinToString("\n").ifEmpty { "等待 Root 授权…" }, color = Ink, fontSize = 11.sp, fontFamily = FontFamily.Monospace, lineHeight = 14.sp)
            }
        }
        SpacerH(14.dp)
        when (ok) {
            null -> {}
            true -> Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                GhostButton("稍后", Modifier.weight(1f), onClick = onLater)
                PrimaryButton("立即重启", Modifier.weight(1f), onClick = onReboot)
            }
            false -> Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                GhostButton("退出", Modifier.weight(1f), onClick = onLater)
                PrimaryButton("重试", Modifier.weight(1f), onClick = onRetry)
            }
        }
    }
}

/** 当前页面：标签页或设置下的子页面。order 与 web 路由表顺序相同，决定切页方向 */
private data class Route(val tab: Tab, val sub: Sub?) {
    val order: Int get() = sub?.let { Tab.entries.size + it.ordinal } ?: tab.ordinal
}

@Composable
private fun GanderApp(act: MainActivity, vm: AppVm = viewModel()) {
    var tab by rememberSaveable { mutableStateOf(Tab.Home) }
    val stack = remember { mutableStateListOf<Sub>() }
    var focusApps by remember { mutableStateOf(false) }
    LaunchedEffect(act.openSettings) {
        if (act.openSettings) { stack.clear(); tab = Tab.Settings; act.openSettings = false }
    }

    // 原来是系统 Toast；改为 App 内的 toast（web 的 toastIn / toastOut 动效）
    LaunchedEffect(vm.toast) {
        vm.toast?.let {
            ToastBus.show(it)
            vm.toast = null
        }
    }
    fun open(s: Sub) { if (stack.lastOrNull() != s) stack.add(s) }
    fun back() { if (stack.isNotEmpty()) { stack.removeAt(stack.lastIndex); focusApps = false } }
    // 1. 子页面返回上一页；2. 其他标签页回概览；3. 概览页退出（系统默认）
    BackHandler(enabled = stack.isNotEmpty()) { back() }
    BackHandler(enabled = stack.isEmpty() && tab != Tab.Home) { tab = Tab.Home }

    val px12 = with(LocalDensity.current) { 12.dp.roundToPx() }
    val navPx = with(LocalDensity.current) { 24.dp.roundToPx() }
    Box(Modifier.fillMaxSize().background(Cream).statusBarsPadding()) {
        // 与 Honk Box 相同：子页面整页替换标签页，底栏只在标签页显示
        val route = Route(tab, stack.lastOrNull())
        // 页面层（内容 + 底栏）：策略组浮层打开时一起轻微退后，形成景深；浮层自身不在这一层里
        Box(Modifier.fillMaxSize().popoverRecede()) {
        // 切页（.view-enter pageIn）：淡入 + 12dp 横移，方向按路由顺序；旧页 160ms 淡出
        AnimatedContent(
            targetState = route,
            modifier = Modifier.fillMaxSize(),
            transitionSpec = {
                if (!Motion.on) ContentTransform(EnterTransition.None, ExitTransition.None, sizeTransform = null)
                else {
                    val dir = if (targetState.order >= initialState.order) 1 else -1
                    ContentTransform(
                        // 旧页先快速淡出，新页稍后再进，两页不重叠（避免上一页的卡片底色在新页上闪）
                        // 新页跟着底栏胶囊同方向滑入；旧页往反方向轻推并快速淡出，两页方向一致、不重叠
                        targetContentEnter = fadeIn(tween(Motion.BASE - 40, delayMillis = 70, easing = Motion.EaseOut)) +
                            slideInHorizontally(tween(Motion.BASE + 40, delayMillis = 70, easing = Motion.EaseOut)) { dir * px12 * 2 },
                        initialContentExit = fadeOut(tween(90, easing = Motion.EaseIn)) +
                            slideOutHorizontally(tween(110, easing = Motion.EaseIn)) { -dir * px12 / 2 },
                        targetContentZIndex = if (dir > 0) 1f else -1f,
                        sizeTransform = null,
                    )
                }
            },
            label = "page",
        ) { r ->
            when (r.sub) {
                Sub.Mode -> ModeScreen(vm, focusApps) { back() }
                Sub.Smart -> SmartScreen(vm) { back() }
                Sub.More -> MoreScreen(vm, openSub = { open(it) }, openUrl = { act.openUrl(it) }) { back() }
                Sub.Log -> LogsScreen(vm) { back() }
                Sub.Editor -> EditorScreen(vm) { back() }
                Sub.Subs -> SubsScreen(vm) { back() }
                null -> when (r.tab) {
                    Tab.Home -> HomeScreen(vm, openLog = { open(Sub.Log) }, openProxies = { tab = Tab.Proxies })
                    Tab.Proxies -> ProxiesScreen(vm)
                    Tab.Conns -> ConnsScreen(vm)
                    Tab.Settings -> SettingsScreen(vm, open = { open(it) }, openModeApps = { focusApps = true; open(Sub.Mode) })
                }
            }
        }
        // 底栏随子页面滑出 / 滑回
        AnimatedVisibility(
            visible = route.sub == null,
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = if (Motion.on) fadeIn(tween(Motion.BASE, easing = Motion.EaseOut)) + slideInVertically(tween(Motion.BASE, easing = Motion.EaseOut)) { navPx } else EnterTransition.None,
            exit = if (Motion.on) fadeOut(tween(Motion.FAST, easing = Motion.EaseIn)) + slideOutVertically(tween(Motion.FAST, easing = Motion.EaseIn)) { navPx } else ExitTransition.None,
        ) {
            BottomBar(tab, Modifier) { tab = it }
        }
        }
        // 策略组浮层盖在底栏之上（压暗整屏）
        GroupPopoverHost(vm)
        ToastHost(Modifier.align(Alignment.TopCenter).padding(top = 8.dp, start = Dim.Page, end = Dim.Page))
    }
}

/** 黑色浮动胶囊底栏；当前标签是强调色胶囊（Honk Box 同款）。
 *  只有一个高亮胶囊：左右两条边各自用弹簧追目标，前沿更快、后沿稍慢，移动中轻微拉长、到位后收拢（与策略组浮层的弹簧节奏一致）。
 *  图标的白 / 灰由胶囊实际覆盖了多少决定（绘制阶段计算），胶囊滑过时颜色跟着走；连续快速点按时弹簧保留速度、直接改道，不会出现两个胶囊同时淡入淡出。 */
@Composable
private fun BottomBar(current: Tab, modifier: Modifier, onSelect: (Tab) -> Unit) {
    val cellW = 64.dp; val cellH = 46.dp; val gap = 6.dp; val pad = 6.dp
    val glide = rememberGlideIndex(current.ordinal.toFloat())
    val left = glide.left; val right = glide.right
    Row(
        modifier.navigationBarsPadding().padding(bottom = 12.dp)
            .clip(RoundedCornerShape(30.dp)).background(Solid)
            .drawBehind {
                val step = (cellW + gap).toPx(); val p0 = pad.toPx()
                val l = p0 + left.value * step
                val r = p0 + right.value * step + cellW.toPx()
                val h = cellH.toPx()
                drawRoundRect(Orange, Offset(minOf(l, r - h), p0), Size(maxOf(r - l, h), h), CornerRadius(h / 2f))
            }
            .padding(pad),
        horizontalArrangement = Arrangement.spacedBy(gap),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Tab.entries.forEachIndexed { i, t ->
            val on = t == current
            val bump = remember { Animatable(1f) }
            val wasOn = remember { booleanArrayOf(on) }
            LaunchedEffect(on) {
                if (on && !wasOn[0] && Motion.full) {
                    bump.snapTo(1f)
                    bump.animateTo(1f, keyframes {
                        durationMillis = 420
                        1f at 0 using Motion.EaseOut
                        0.86f at 147 using Motion.EaseSpring
                    })
                }
                wasOn[0] = on
            }
            // 胶囊覆盖本格的比例（0..1），只在绘制阶段读
            fun cover(): Float = Glide.cover(left.value, right.value, i)
            val src = remember { MutableInteractionSource() }
            Box(
                Modifier.width(cellW).height(cellH).pressScale(src, 0.92f).clip(RoundedCornerShape(23.dp))
                    .clickable(interactionSource = src, indication = androidx.compose.foundation.LocalIndication.current) { if (!on) onSelect(t) },
                contentAlignment = Alignment.Center,
            ) {
                val ic = Modifier.size(22.dp)
                Icon(t.icon, null, ic.graphicsLayer { scaleX = bump.value; scaleY = bump.value; alpha = 1f - cover() }, tint = Color(0xFF9A958C))
                Icon(t.icon, t.label, ic.graphicsLayer { scaleX = bump.value; scaleY = bump.value; alpha = cover() }, tint = Color.White)
            }
        }
    }
}
