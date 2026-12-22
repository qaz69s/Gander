package dev.gander.app

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/** 当前出口：节点名、徽标、路径、延迟 */
data class ExitInfo(val name: String, val badge: String, val badgeKey: String?, val path: String, val delay: Int?)

/**
 * 全局 ViewModel：各页面的状态都在这里（切换标签页不丢，速率历史跨页面保留）。
 * 移植自 Clarity 的 Vm；数据来自 gander-tund 的原生 API 和模块的 gander.sh（见 Backend.kt）。
 */
class AppVm(private val app: Application) : AndroidViewModel(app) {

    init {
        Prefs.init(app)
    }

    var toast by mutableStateOf<String?>(null)
    private fun say(s: String) { toast = s }
    private fun err(e: Throwable) = e.message ?: e.toString()

    // ======================= 状态 / 概览 =======================

    var status by mutableStateOf(Root.statusCache ?: CoreStatus(at = 0))
    var statusError by mutableStateOf<String?>(null)
    var powerBusy by mutableStateOf<String?>(null)
    var coreInstalled by mutableStateOf<Boolean?>(null)
    var coreDownloading by mutableStateOf(false)
    val running get() = status.running

    /** 60 个下载 / 上传速率样本，跨页面保留 */
    val dnS = mutableStateListOf<Double>().apply { repeat(60) { add(0.0) } }
    val upS = mutableStateListOf<Double>().apply { repeat(60) { add(0.0) } }
    var speedDn by mutableStateOf<Pair<String, String>?>(null)
    var speedUp by mutableStateOf<Pair<String, String>?>(null)
    var trafficTotal by mutableStateOf<String?>(null)
    var connCount by mutableStateOf<String?>(null)
    var memBytes by mutableStateOf<Long?>(null)
    private var last: Triple<Long, Long, Long>? = null   // at, down, up
    private var trBusy = false
    private var trFail = 0
    private var memAt = 0L
    private var stAt = 0L
    private var tickN = 0
    private var wasRunning = false

    var runMode by mutableStateOf<String?>(null)
    var exit by mutableStateOf<ExitInfo?>(null)
    var exitError by mutableStateOf<String?>(null)

    /** 出口 IP 质量：类型（住宅/机房…）、原生/广播、等级、组织 */
    var ipq by mutableStateOf<IpQuality?>(null)
    var ipqLoading by mutableStateOf(false)
    var ipqFailed by mutableStateOf(false)
    private var ipqNode: String? = null
    private var ipqAt = 0L
    private var ipqJob: kotlinx.coroutines.Job? = null

    /** 查询当前出口 IP 的质量。[force] 跳过缓存（点按重新查询） */
    fun loadIpQuality(force: Boolean = false, wait: Long = 0) {
        if (!running) return
        if (exit?.badge == "直") { ipq = null; ipqFailed = false; return }
        ipqJob?.cancel()
        ipqJob = viewModelScope.launch {
            if (wait > 0) delay(wait)
            ipqLoading = true
            try {
                val cfg = try { Api.configs() } catch (_: Exception) { Api.cached("configs") ?: JSONObject() }
                val ex = IpQualityLookup.exitIp(IpQualityLookup.proxyOf(cfg))
                ipqAt = System.currentTimeMillis()
                if (ex == null) { ipqFailed = ipq == null; return@launch }
                val q = IpQualityLookup.lookup(ex, force)
                if (q != null) { ipq = q; ipqFailed = false } else ipqFailed = ipq == null
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                ipqFailed = ipq == null
            } finally {
                ipqLoading = false
            }
        }
    }

    suspend fun refreshStatus(fresh: Boolean = false) {
        try {
            val s = Root.status(fresh)
            statusError = null
            if (powerBusy == null) applyStatus(s)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            statusError = "无法执行模块脚本：" + err(e)
        }
    }

    private fun applyStatus(s: CoreStatus) {
        status = s
        if (!s.running) {
            trafficTotal = null; connCount = null; memBytes = null; last = null
            exit = null
            ipqJob?.cancel(); ipq = null; ipqNode = null; ipqFailed = false; ipqLoading = false
        }
        if (s.running && !wasRunning) {
            showCachedExit()
            loadExit()
        }
        wasRunning = s.running
    }

    /** 概览页每秒一次：速率；状态每 10 秒一次（运行时长在两次之间本地累加） */
    suspend fun homeTick() {
        if (powerBusy == null && System.currentTimeMillis() - stAt > 10_000) {
            stAt = System.currentTimeMillis()
            viewModelScope.launch { refreshStatus() }
        }
        if (tickN % 20 == 19) loadExit()
        // 同一节点的出口 IP 也可能变（负载均衡、动态 IP）：10 分钟复查一次
        if (running && !ipqLoading && ipqAt > 0 && System.currentTimeMillis() - ipqAt > 10 * 60_000L) loadIpQuality()
        tickN++
        traffic()
    }

    fun homeRefresh() {
        stAt = System.currentTimeMillis()
        viewModelScope.launch { refreshStatus(true); loadExit() }
    }

    private suspend fun traffic() {
        if (!running || powerBusy != null || trBusy) return
        trBusy = true
        try {
            val c = Api.connections()
            trFail = 0
            if (!running) return
            val now = System.currentTimeMillis()
            val l = last
            if (l != null && now > l.first) {
                val dt = (now - l.first) / 1000.0
                val sd = maxOf(0L, c.downTotal - l.second) / dt
                val su = maxOf(0L, c.upTotal - l.third) / dt
                dnS.add(sd); dnS.removeAt(0); upS.add(su); upS.removeAt(0)
                speedDn = fmtSpeed(sd); speedUp = fmtSpeed(su)
            }
            last = Triple(now, c.downTotal, c.upTotal)
            trafficTotal = fmtBytes(c.downTotal + c.upTotal)
            connCount = c.conns.size.toString()
            if (memBytes == null && c.memory > 0) memBytes = c.memory
            if (exitError != null && exit == null) loadExit()
            exitError = null
            if (now - memAt > 5000) {
                memAt = now
                viewModelScope.launch { Api.memory()?.let { if (running) memBytes = it } }
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            if (++trFail >= 2 && running) exitError = "无法连接 gander-tund API：" + err(e)
        } finally {
            trBusy = false
        }
    }

    fun togglePower() {
        if (powerBusy != null) return
        val on = !running
        powerBusy = if (on) "正在启动" else "正在停止"
        viewModelScope.launch {
            try {
                val s = if (on) {
                    Root.start()
                    waitReady(20)
                } else {
                    Root.stop()
                    Root.status(true)
                }
                powerBusy = null
                Api.resetCtl()
                applyStatus(s)
                if (on) {
                    if (s.running) { say("已启动"); loadExit() } else say(s.lastError.ifBlank { "启动失败，见日志" })
                } else say(if (s.running) "停止失败，见日志" else "已停止")
            } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
                powerBusy = null
                say("操作失败：" + err(e))
                refreshStatus(true)
            }
        }
    }

    /** 设置里「重启 honk」 */
    fun restartCore() {
        if (powerBusy != null) return
        powerBusy = "正在重启"
        viewModelScope.launch {
            try {
                Root.restart()
                val s = waitReady(20)
                powerBusy = null
                Api.resetCtl()
                applyStatus(s)
                if (s.running) { say("已重启"); loadExit() } else say(s.lastError.ifBlank { "重启失败，见日志" })
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                powerBusy = null
                say("重启失败：" + err(e))
                refreshStatus(true)
            }
        }
    }

    private suspend fun waitReady(max: Int): CoreStatus {
        var n = 0
        while (true) {
            val s = try { Root.status(true) } catch (_: Exception) { null }
            if (s != null && (s.running || s.lastError.isNotBlank() || n >= max)) return s
            if (s == null && n >= max) return CoreStatus()
            n++
            delay(1000)
        }
    }

    fun setRunModeTo(m: String) {
        if (!running) return
        val prev = runMode
        runMode = m
        viewModelScope.launch {
            try { Api.setRunMode(m); loadExit() } catch (e: Exception) { runMode = prev; say("切换失败：" + err(e)) }
        }
    }

    /** gander-tund 随模块一起安装，没有单独的内核下载 */
    fun loadCoreInfo() = viewModelScope.launch { coreInstalled = true; if (running) Api.version() }

    fun downloadCore() { say("gander-tund 随模块安装：在 设置 → 通用设置 里更新模块") }

    private var exitLoading = false
    fun loadExit() {
        if (!running || exitLoading) return
        exitLoading = true
        viewModelScope.launch {
            try {
                // 必须包在 coroutineScope 里：async 子任务失败（控制器连不上）时异常交给这里的 catch，
                // 否则会直接取消 viewModelScope.launch 并让 App 闪退
                val (cfg, px, pv) = kotlinx.coroutines.coroutineScope {
                    listOf(
                        async { Api.configs() },
                        async { Api.proxies() },
                        async { try { Api.providers() } catch (_: Exception) { JSONObject() } },
                    ).awaitAll()
                }
                applyExit(cfg, px, pv)
                exitError = null
                if (Api.engineVersion == null) Api.version()
            } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
                if (exit == null) exitError = err(e).ifBlank { "gander-tund API 不可用" }
            } finally {
                exitLoading = false
            }
        }
    }

    private fun showCachedExit() {
        val cc = Api.cached("configs"); val cp = Api.cached("proxies")
        if (cc != null && cp != null && exit == null) try { applyExit(cc, cp, Api.cached("providers") ?: JSONObject()) } catch (_: Exception) { }
    }

    private fun mergedProxies(px: JSONObject, pv: JSONObject): LinkedHashMap<String, Px> {
        val p = LinkedHashMap(Px.mapFrom(px))
        Provider.listFrom(pv).forEach { prov -> prov.proxies.forEach { x -> if (x.name.isNotEmpty() && x.name !in p) p[x.name] = x } }
        return p
    }

    private fun applyExit(cfg: JSONObject, px: JSONObject, pv: JSONObject) {
        val p = mergedProxies(px, pv)
        val mode = cfg.optString("mode", "rule").lowercase().ifEmpty { "rule" }
        runMode = mode
        var start: String? = when (mode) {
            "direct" -> "DIRECT"
            "global" -> "GLOBAL"
            else -> null
        }
        if (start == null) {
            val all = p["GLOBAL"]?.all?.takeIf { it.isNotEmpty() } ?: p.keys.toList()
            start = listOf("Proxy", "PROXY", "Proxies", "节点选择", "🚀 节点选择", "代理").firstOrNull { p[it]?.isGroup == true }
                ?: all.firstOrNull { p[it]?.type == "Selector" }
                ?: all.firstOrNull { p[it]?.isGroup == true }
        }
        val path = mutableListOf<String>()
        var cur = start
        var guard = 0
        while (cur != null && p[cur]?.isGroup == true && guard++ < 12) { path.add(cur); cur = p[cur]?.now }
        val node = p[cur]
        val name = node?.name ?: cur ?: "DIRECT"
        val type = node?.type ?: "Direct"
        var dl: Delay? = null
        fun take(d: Delay?) { if (d != null && (dl == null || d.time > dl!!.time)) dl = d }
        take(node?.history); node?.extra?.values?.forEach { take(it) }
        val delay = if (type == "Direct") -1 else dl?.ms
        val badge = regionOf(name, type)
        exit = ExitInfo(name, badge, if (badge == "直") "直" else countryOf(name), (if (path.isNotEmpty()) path.joinToString(" › ") + " · " else "") + ptype(type), delay)
        if (name != ipqNode) {
            val first = ipqNode == null
            ipqNode = name
            if (first && ipq == null) IpQualityLookup.last()?.let { ipq = it }
            if (!first) { ipq = null; ipqFailed = false }
            // 刚切换节点时旧连接还在断开，稍等再查
            loadIpQuality(wait = if (first) 0 else 1200)
        }
    }

    // ======================= 节点 =======================

    var P by mutableStateOf<Map<String, Px>>(emptyMap())
    var groups by mutableStateOf<List<String>>(emptyList())
    var pxMode by mutableStateOf("rule")
    var pxError by mutableStateOf<String?>(null)
    var pxStopped by mutableStateOf(false)
    var pxLoaded by mutableStateOf(false)
    /** 本次会话测得的延迟：name -> ms（0 = 超时） */
    val D = mutableStateMapOf<String, Int>()
    var openGroup by mutableStateOf(Prefs.get("px.open"))
    var testing by mutableStateOf(false)
    var pendingNode by mutableStateOf("")
    var pxSort by mutableStateOf(Prefs.get("px.sort") ?: "default")
    var hideTimeout by mutableStateOf(Prefs.get("px.hideTo") == "1")
    var silentMin by mutableStateOf(Prefs.get("px.silent")?.toIntOrNull() ?: 10)
    var lastTest by mutableStateOf(Prefs.get("px.lastTest")?.toLongOrNull() ?: 0L)
    /** 每个组冻结的节点顺序：延迟变化不会让屏幕上的列表重排 */
    private val frozen = HashMap<String, List<String>>()
    private val frozenSrc = HashMap<String, Set<String>>()   // 冻结时组的成员集合

    fun showCachedProxies() {
        if (pxLoaded) return
        val cp = Api.cached("proxies") ?: return
        if (cp.optJSONObject("proxies")?.length() ?: 0 == 0) return
        try { applyProxies(cp, Api.cached("configs") ?: JSONObject(), Api.cached("providers") ?: JSONObject()) } catch (_: Exception) { }
    }

    private fun applyProxies(px: JSONObject, cfg: JSONObject, pv: JSONObject) {
        val p = mergedProxies(px, pv)
        P = p
        pxMode = cfg.optString("mode", "rule").lowercase().ifEmpty { "rule" }
        val order = p["GLOBAL"]?.all?.takeIf { it.isNotEmpty() } ?: p.keys.toList()
        val g = order.filter { p[it]?.isGroup == true && p[it]?.hidden != true }.toMutableList()
        if (pxMode == "global" && p.containsKey("GLOBAL")) g.add(0, "GLOBAL")
        groups = g
        val o = openGroup
        if (o == null || (o.isNotEmpty() && (o !in p || o !in g))) {
            openGroup = g.firstOrNull { p[it]?.type == "Selector" } ?: g.firstOrNull() ?: ""
        }
        pxLoaded = true
        pxError = null
        pxStopped = false
    }

    private var pxLoading = false
    suspend fun loadProxies() {
        if (pxLoading) return
        pxLoading = true
        try {
            val (px, cfg, pv) = kotlinx.coroutines.coroutineScope {
                listOf(
                    async { Api.proxies() },
                    async { try { Api.configs() } catch (_: Exception) { JSONObject() } },
                    async { try { Api.providers() } catch (_: Exception) { JSONObject() } },
                ).awaitAll()
            }
            applyProxies(px, cfg, pv)
            restoreSelections()
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            val s = try { Root.status() } catch (_: Exception) { null }
            if (s != null && !s.running) { pxStopped = true; if (!pxLoaded) pxError = "Gander 未运行" }
            else if (pxLoaded) say("节点刷新失败：" + err(e))
            else pxError = "无法读取节点：" + err(e)
        } finally {
            pxLoading = false
        }
    }

    /** 最新测速：本次会话的结果，否则内核 history（默认 URL），否则 extra[testUrl] */
    private fun srvDelay(p: Px, url: String?): Int? {
        var best: Delay? = null
        fun take(d: Delay?) { if (d != null && (best == null || d.time > best!!.time)) best = d }
        if (url != null) p.extra[url]?.let { take(it) }
        take(p.history)
        if (best == null) p.extra.values.forEach { take(it) }
        return best?.ms
    }

    fun delayOf(name: String, depth: Int = 0, url: String? = null): Int? {
        val p = P[name] ?: return D[name]
        if (p.isGroup && depth < 8) return p.now?.let { delayOf(it, depth + 1, p.testUrl ?: url) }
        if (p.type == "Direct") return -1
        D[name]?.let { return it }
        return srvDelay(p, url)
    }

    fun members(g: String, q: String): List<String> {
        val grp = P[g] ?: return emptyList()
        // 只有成员集合没变时才复用冻结的顺序；改名 / 重新拉取订阅后成员变了就重算
        frozen[g]?.let { fz -> if (q.isEmpty() && frozenSrc[g] == grp.all.toSet()) return fz }
        var list = grp.all
        if (q.isNotEmpty()) list = list.filter { it.lowercase().contains(q) }
        if (hideTimeout) list = list.filter { val x = delayOf(it, 0, grp.testUrl); x == null || x != 0 }
        list = when (pxSort) {
            "delay" -> list.sortedBy { n ->
                val x = delayOf(n, 0, grp.testUrl)
                when { x == null -> 1_000_000; x <= 0 && x != -1 -> 10_000_000; else -> x }
            }
            "name" -> { val col = java.text.Collator.getInstance(java.util.Locale.CHINESE); list.sortedWith { a, b -> col.compare(a, b) } }
            else -> list
        }
        if (q.isEmpty()) { frozen[g] = list; frozenSrc[g] = grp.all.toSet() }
        return list
    }

    fun setSort(v: String) { pxSort = v; Prefs.set("px.sort", v); frozen.clear() }
    fun setHideTo(v: Boolean) { hideTimeout = v; Prefs.set("px.hideTo", if (v) "1" else "0"); frozen.clear() }
    fun setSilent(v: Int) { silentMin = v; Prefs.set("px.silent", v.toString()) }

    val nodeCount: Int
        get() = P.values.count { !it.isGroup && it.type != "Direct" && !Regex("^(Reject|Pass|Compatible)").containsMatchIn(it.type) }

    // ---- 选择的节点：重启手机 / 内核后恢复 ----
    // 内核的 store-selected 只在正常退出时落盘，关机时常被直接杀掉，所以 App 自己也记一份。
    private fun savedSel(): JSONObject = try { JSONObject(Prefs.get("px.sel") ?: "{}") } catch (_: Exception) { JSONObject() }
    private fun saveSel(g: String, n: String) { Prefs.set("px.sel", savedSel().put(g, n).toString()) }
    private var restoredPid = -1
    private suspend fun restoreSelections() {
        val pid = status.pid
        if (pid <= 0 || pid == restoredPid) return
        restoredPid = pid
        val sel = savedSel()
        var changed = false
        for (g in sel.keys()) {
            val grp = P[g] ?: continue
            val n = sel.optString(g)
            if (g == "GLOBAL" || grp.type != "Selector" || n.isEmpty() || n == grp.now || n !in grp.all) continue
            try { Api.selectProxy(g, n); changed = true } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e }
        }
        if (changed) {
            try { applyProxies(Api.proxies(), Api.cached("configs") ?: JSONObject(), Api.cached("providers") ?: JSONObject()) } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e }
            if (running) loadExit()
        }
    }

    /** 每次点选递增：连点时只有最后一次的结果落到界面上 */
    private var pickSeq = 0

    /** 选节点：界面立刻切过去；切换在后台进行（有上限），超时则显示引擎里的实际选择；等待中可以继续点别的节点 */
    fun pickNode(g: String, n: String) {
        val grp = P[g] ?: return
        if (n == grp.now) return
        if (!grp.selectable) { say("${grp.type} 由引擎自动选择，不能手动指定节点"); return }
        val prev = if (pendingNode.isEmpty()) grp.now else prevNow ?: grp.now
        prevNow = prev
        val my = ++pickSeq
        P = P + (g to grp.copy(now = n))
        pendingNode = n
        viewModelScope.launch {
            try {
                val now = Api.selectProxy(g, n)
                if (my != pickSeq) return@launch
                pendingNode = ""; prevNow = null
                if (now == n) {
                    saveSel(g, n)
                    Api.interruptGroupAsync(g)
                } else {
                    P[g]?.let { P = P + (g to it.copy(now = now ?: prev)) }
                    say(if (now != null) "未切换，当前：$now" else "切换超时")
                }
                loadProxies()
                if (running) loadExit()
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                if (my != pickSeq) return@launch
                pendingNode = ""; prevNow = null
                P[g]?.let { P = P + (g to it.copy(now = prev)) }
                say("切换失败：" + err(e))
            }
        }
    }
    private var prevNow: String? = null

    fun silentDue(): Boolean = silentMin > 0 && System.currentTimeMillis() - lastTest > silentMin * 60_000L

    /** 测速：每个不同的成员集合一次请求，两路并发 */
    fun testAll(quiet: Boolean) {
        if (testing || groups.isEmpty()) return
        testing = true
        val seen = HashSet<String>()
        val jobs = ArrayDeque<String>()
        groups.forEach { g ->
            val p = P[g] ?: return@forEach
            if (g == "GLOBAL") return@forEach
            val key = (p.testUrl ?: "") + "|" + p.all.sorted().joinToString("\u0001")
            if (seen.add(key)) jobs.add(g)
        }
        viewModelScope.launch {
            var fail = 0; var done = 0
            val lock = Mutex()
            suspend fun worker() {
                while (true) {
                    val g = lock.withLock { jobs.removeFirstOrNull() } ?: return
                    try {
                        val res = Api.groupDelay(g, P[g]?.testUrl)
                        P[g]?.all?.forEach { n ->
                            val p = P[n]
                            if (p != null && (p.isGroup || p.type == "Direct" || p.type.startsWith("Reject"))) return@forEach
                            D[n] = if (res.has(n)) res.optInt(n, 0) else 0
                        }
                    } catch (_: Exception) { lock.withLock { fail++ } }
                    lock.withLock { done++ }
                }
            }
            listOf(launch { worker() }, launch { worker() }).forEach { it.join() }
            testing = false
            lastTest = System.currentTimeMillis()
            Prefs.set("px.lastTest", lastTest.toString())
            val ok = D.values.count { it > 0 }
            if (!quiet) say(if (fail > 0 && fail == done) "测速失败，检查 gander-tund API" else "测速完成：$ok 个节点可用")
        }
    }

    // ======================= 连接 =======================

    var conns by mutableStateOf<List<Conn>>(emptyList())
    var connSpeeds by mutableStateOf<Map<String, Double>>(emptyMap())
    var connsPaused by mutableStateOf(false)
    var connsStopped by mutableStateOf(false)
    var connsMsg by mutableStateOf<String?>(null)
    var connsLoaded by mutableStateOf(false)
    private var prevConn: Map<String, Pair<Long, Long>> = emptyMap()
    var connAppsVer by mutableStateOf(0)
    /** 连接的应用名：优先查到的应用名称，其次内核给的进程名 */
    fun appOf(c: Conn): String { connAppsVer; return ConnApps.of(c) ?: c.procText }
    /** 连接的应用（含包名，用于图标）；未解析出 uid 时为 null */
    fun appInfoOf(c: Conn): ConnApps.App? { connAppsVer; return ConnApps.appOf(c) }
    private var connBusy = false

    suspend fun pollConns(force: Boolean = false) {
        if ((connsPaused && !force) || connBusy) return
        connBusy = true
        try {
            val r = Api.connections()
            val now = System.currentTimeMillis()
            val cur = HashMap<String, Pair<Long, Long>>()
            val sp = HashMap<String, Double>()
            r.conns.forEach { c ->
                val p = prevConn[c.id]
                // 实时速率：上行 + 下行
                val total = c.download + c.upload
                sp[c.id] = if (p != null && now > p.second) maxOf(0.0, (total - p.first) / ((now - p.second) / 1000.0)) else 0.0
                cur[c.id] = total to now
            }
            prevConn = cur
            connSpeeds = sp
            conns = r.conns
            // 源端口 → uid → 应用名（内核给的进程名在安卓上多是 app_process64）
            val ctx = getApplication<Application>()
            if (withContext(Dispatchers.IO) { try { ConnApps.resolve(ctx, r.conns) } catch (_: Exception) { false } }) connAppsVer++
            connsStopped = false
            connsMsg = null
            connsLoaded = true
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            val s = try { Root.status() } catch (_: Exception) { null }
            if (s != null && !s.running) { connsStopped = true; conns = emptyList() }
            else connsMsg = "无法读取连接：" + err(e)
            connsLoaded = true
        } finally {
            connBusy = false
        }
    }

    fun closeConn(id: String) = viewModelScope.launch {
        try { Api.closeConn(id); say("已断开"); pollConns(true) } catch (e: Exception) { say("操作失败：" + err(e)) }
    }

    fun closeAllConns() = viewModelScope.launch {
        try { Api.closeAll(); say("已断开全部连接"); pollConns(true) } catch (e: Exception) { say("操作失败：" + err(e)) }
    }

    // ======================= 代理方式（settings.conf） =======================

    var modePage by mutableStateOf(Root.modeCache)
    var modeBusy by mutableStateOf("")
    var modeLoadError by mutableStateOf<String?>(null)
    private val modeLock = Mutex()
    private var modeSeq = 0

    fun loadMode() = viewModelScope.launch {
        try {
            val d = Root.uiMode()
            if (modeBusy.isEmpty()) modePage = d
            settingsMap = d.settings
            settingsLoaded = true
            modeLoadError = null
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            if (modePage == null) modeLoadError = "加载失败：" + err(e)
        }
    }

    val modeRunning get() = running

    /** 一次操作：先乐观更新页面，再写 settings.conf（需要时重启 honk）；串行执行，快速连点不会乱序 */
    fun modeAct(label: String, optimistic: Map<String, String>, okMsg: () -> String?, call: suspend () -> ModePage?) {
        val my = ++modeSeq
        modePage?.let { m -> modePage = m.copy(settings = m.settings + optimistic) }
        modeBusy = label
        viewModelScope.launch {
            modeLock.withLock {
                try {
                    val d = call()
                    if (my != modeSeq) return@withLock
                    modeBusy = ""
                    if (d != null) modePage = d
                    when {
                        d != null && d.applyError != null -> say(d.applyError)
                        else -> okMsg()?.let { say(it) }
                    }
                    if (d != null) settingsMap = settingsMap + d.settings
                    refreshStatus(true)
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    if (my == modeSeq) modeBusy = ""
                    say("操作失败：" + err(e))
                }
            }
        }
    }

    /** how: "" 仅保存 / 其他：honk 在运行时重启（gander.sh 只在启动时读 settings.conf） */
    fun modeSave(kv: Map<String, String>, how0: String) {
        val r = modeRunning
        val how = if (!r) "" else how0
        modeAct(
            if (how.isNotEmpty()) "正在重启…" else "保存中…",
            kv,
            { if (how.isNotEmpty()) "已保存并重启" else if (modeRunning) "已保存" else "已保存，启动后生效" },
        ) { Root.uiSet(kv, how.ifEmpty { null }) }
    }

    /** API 地址：保存（运行中则重启），App 之后改连新地址 */
    fun saveApi(v: String) {
        val kv = mapOf("API" to v)
        val how = if (modeRunning) "restart" else null
        modeAct(if (how != null) "正在重启…" else "保存中…", kv, { if (how != null) "已保存并重启" else "已保存" }) {
            val d = Root.uiSet(kv, how)
            Api.resetCtl()
            try { Api.ctlInfo(true) } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e }
            d
        }
    }

    var selfTest by mutableStateOf<List<SelfTestItem>?>(null)
    var selfTestMsg by mutableStateOf<String?>(null)
    fun runSelfTest() {
        selfTest = null; selfTestMsg = "正在检查…"
        viewModelScope.launch {
            try {
                val l = Root.selfTest()
                selfTest = l
                selfTestMsg = if (l.isEmpty()) "未获得结果" else null
            } catch (e: Exception) { selfTestMsg = "检查失败：" + err(e) }
        }
    }

    /** 覆写：为了在手机上运行，config.dae 相对你的配置改了什么 */
    var diffText by mutableStateOf<String?>(null)
    fun loadDiff() {
        diffText = "正在生成…"
        viewModelScope.launch {
            diffText = try {
                val src = withContext(Dispatchers.IO) { ConfigFile.readSource() } ?: throw Exception("读不到配置")
                val o = ConfigOverride.apply(src)
                val lines = o.changes.map { "+ $it" } + o.warnings.map { "! $it" }
                if (lines.isEmpty()) "无需调整，config.dae 与你的配置一致。" else lines.joinToString("\n")
            } catch (e: Exception) { "读取失败：" + err(e) }
        }
    }

    var apps by mutableStateOf<List<AppPkg>?>(null)
    var appsMsg by mutableStateOf<String?>(null)
    var appsSaving by mutableStateOf(false)
    fun loadApps() {
        apps = null; appsMsg = "正在读取已安装应用…"
        viewModelScope.launch {
            try { apps = Root.appsList(); appsMsg = null } catch (e: Exception) { appsMsg = "读取失败：" + err(e) }
        }
    }

    fun saveApps(sel: List<String>, done: () -> Unit) {
        appsSaving = true
        viewModelScope.launch {
            try {
                Root.appsSave(sel)
                appsSaving = false
                done()
                modePage?.let { modePage = it.copy(appsCount = sel.size, settings = it.settings + ("APP_LIST" to sel.joinToString(" "))) }
                if (modeRunning) modeSave(emptyMap(), "restart") else say("名单已保存（${sel.size} 个应用）")
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                appsSaving = false
                say("保存失败：" + err(e))
            }
        }
    }

    // ======================= settings.conf =======================

    var settingsMap by mutableStateOf<Map<String, String>>(emptyMap())
    var settingsLoaded by mutableStateOf(false)

    suspend fun setSetting(kv: Map<String, String>): Boolean = try {
        Root.writeSettings(kv)
        settingsMap = settingsMap + kv
        modePage?.let { modePage = it.copy(settings = it.settings + kv) }
        true
    } catch (e: Exception) {
        if (e is kotlinx.coroutines.CancellationException) throw e
        say("设置未保存：" + err(e)); false
    }

    fun setSettingAsync(kv: Map<String, String>, ok: String? = null) = viewModelScope.launch { if (setSetting(kv) && ok != null) say(ok) }

    // ======================= Wi-Fi 自动启停 =======================

    var ssids by mutableStateOf<List<String>>(emptyList())
    var smart by mutableStateOf(SmartStatus())
    var smartDetecting by mutableStateOf(false)
    var smartError by mutableStateOf<String?>(null)
    /** null = 未知；false = 模块太旧，没有 smart.sh */
    var smartSupported by mutableStateOf<Boolean?>(null)
    var smartBusy by mutableStateOf(false)

    fun loadSmart() = viewModelScope.launch {
        try {
            val ok = Root.smartSupported()
            smartSupported = ok
            val sa = async { Root.readSettings() }
            val la = async { if (ok) Root.ssidList() else emptyList() }
            settingsMap = sa.await(); ssids = la.await(); settingsLoaded = true; smartError = null
            if (!ok) return@launch
            smartDetecting = true
            launch { try { val x = Root.smartStatus(); if (x.net != null) smart = x } catch (_: Exception) { } }
            try { smart = Root.smartStatus(true) } catch (_: Exception) { }
            smartDetecting = false
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            smartDetecting = false
            if (!settingsLoaded) smartError = "加载失败：" + err(e)
        }
    }

    fun setSmart(on: Boolean) {
        if (smartBusy) return
        smartBusy = true
        viewModelScope.launch {
            try {
                Root.smartEnable(on)
                val kv = mapOf("SMART" to if (on) "1" else "0")
                settingsMap = settingsMap + kv
                modePage?.let { modePage = it.copy(settings = it.settings + kv) }
                say(if (on) "已开启" else "已关闭")
                smart = Root.smartStatus(true)
                refreshStatus(true)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                say("设置未保存：" + err(e))
            }
            smartBusy = false
        }
    }

    private fun refreshSmart() = viewModelScope.launch {
        try {
            smart = Root.smartStatus(true)
            ssids = Root.ssidList()
        } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e }
    }

    fun ssidAdd(v: String) {
        if (v.isEmpty()) { say("请输入 SSID"); return }
        if (v in ssids) { say("已在名单中"); return }
        viewModelScope.launch {
            val r = try { Root.ssidAdd(v) } catch (_: Exception) { null }
            if (r?.optString("status") == "ok") { say("已添加 $v"); refreshSmart() } else say("添加失败")
        }
    }

    fun ssidAddCurrent() {
        if (smart.net != "wifi") { say("未连接 Wi-Fi"); return }
        if (smart.ssid != null && smart.ssid in ssids) { say("已在名单中"); return }
        viewModelScope.launch {
            val r = try { Root.ssidAdd(null) } catch (_: Exception) { null }
            if (r?.optString("status") == "ok") { say("已添加 " + (r.str("added") ?: "当前网络")); refreshSmart() }
            else say(r?.str("message") ?: "读不到 Wi-Fi 名称")
        }
    }

    var removingSsid by mutableStateOf<String?>(null)
    fun ssidRemove(n: String) {
        removingSsid = n
        viewModelScope.launch {
            try { Root.ssidRemove(n); say("已移除 $n"); refreshSmart().join() } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                say("移除失败")
            }
            removingSsid = null
        }
    }

    // ======================= 订阅与设置 =======================

    var providers by mutableStateOf<List<Provider>?>(null)
    var subsMsg by mutableStateOf<String?>(null)
    var subsExit by mutableStateOf<String?>(null)
    var updatingProvider by mutableStateOf<String?>(null)
    /** 订阅名 -> 链接（用于编辑） */
    var providerUrls by mutableStateOf<Map<String, String>>(emptyMap())

    /** 改订阅链接：改写配置里 subscription { } 的那一项（自动备份）→ 校验并让引擎使用 → 刷新 */
    fun editProviderUrl(name: String, url: String, done: () -> Unit) {
        updatingProvider = name
        viewModelScope.launch {
            try {
                val (t, md) = Root.configLoad()
                val nt = DaeEdit.replaceSubUrl(t, name, providerUrls[name], url)
                if (nt == null) { say("没在配置里找到 $name 的链接"); return@launch }
                val r = Root.configSave(nt, md)
                if (r.optString("status") != "ok") { say(r.str("message") ?: r.str("error")?.takeLast(200) ?: "保存失败"); return@launch }
                say("链接已更新")
                done()
                refreshStatus(true)
                waitCore()
                loadSubs()
                loadProxies()
            } catch (e: Exception) { say("保存失败：" + err(e)) } finally { updatingProvider = null }
        }
    }

    fun loadSubs() = viewModelScope.launch {
        try {
            val s = Root.status()
            if (!s.running) { subsMsg = "Gander 未运行"; providers = null; return@launch }
            Api.cached("providers")?.let { if (providers == null) providers = Provider.listFrom(it) }
            val pv = Api.providers()
            val px = try { Api.proxies() } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; JSONObject() }
            val p = Px.mapFrom(px)
            val all = p["GLOBAL"]?.all ?: emptyList()
            var cur = all.firstOrNull { p[it]?.type == "Selector" }
            var n = 0
            while (cur != null && p[cur]?.isGroup == true && n++ < 12) cur = p[cur]?.now
            subsExit = cur
            val list = Provider.listFrom(pv)
            providers = list
            subsMsg = null
            providerUrls = list.mapNotNull { pr -> pr.url?.let { pr.name to it } }.toMap()
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            subsMsg = "无法读取订阅：" + err(e)
        }
    }

    fun updateProvider(name: String, done: () -> Unit) {
        updatingProvider = name
        viewModelScope.launch {
            try { Api.updateProvider(name); say("订阅已更新"); done(); loadSubs(); loadProxies() } catch (e: Exception) { say("更新失败：" + err(e)) }
            updatingProvider = null
        }
    }

    /** 节点订阅测速：借所在策略组成批测，结果写进 D（节点页同步显示） */
    var provTesting by mutableStateOf<String?>(null)
    fun testProvider(name: String) {
        if (provTesting != null) return
        val nodes = providers?.firstOrNull { it.name == name }?.proxies?.map { it.name }.orEmpty()
        if (nodes.isEmpty()) return
        provTesting = name
        viewModelScope.launch {
            try {
                if (Api.cached("proxies") == null) Api.proxies()
                val r = Api.probeNodes(nodes)
                r.forEach { (n, ms) -> D[n] = ms }
                say("测速完成：${nodes.count { (D[it] ?: 0) > 0 }} / ${nodes.size} 个可用")
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                say("测速失败：" + err(e))
            } finally { provTesting = null }
        }
    }

    /** 更新全部节点订阅；quiet = 只在失败时提示 */
    var updatingAll by mutableStateOf(false)
    fun updateAllProviders(quiet: Boolean) {
        if (updatingAll) return
        updatingAll = true
        viewModelScope.launch {
            try {
                val names = try { Provider.listFrom(Api.providers()).filter { it.vehicleType == "HTTP" }.map { it.name } }
                    catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; emptyList() }
                var fail = 0
                for (n in names) {
                    updatingProvider = n
                    try { Api.updateProvider(n) } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; fail++ }
                }
                updatingProvider = null
                if (names.isNotEmpty()) { loadSubs(); loadProxies() }
                if (!quiet || fail > 0) say(when {
                    names.isEmpty() -> "没有可更新的节点订阅"
                    fail == 0 -> "已更新 ${names.size} 个节点订阅"
                    else -> "$fail 个节点订阅更新失败"
                })
            } finally { updatingAll = false; updatingProvider = null }
        }
    }

    /** honk 重启后等 API 能响应（最多约 15 秒） */
    private suspend fun waitCore() {
        repeat(15) {
            try { Api.providers(); return } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e }
            delay(1000)
        }
    }

    fun loadSettingsPage() {
        loadMode()
        loadSubs()
        loadHosted()
    }

    // ---- 订阅管理：每个订阅是一份完整 dae 配置的链接，可存多个，一个在用（ConfigSubStore） ----
    private val cfgStore = ConfigSubStore(app)
    var hostedSubs by mutableStateOf<List<Hosted>?>(null)
    /** 保留给界面：honk 版的订阅管理在 App 里，不依赖模块脚本，始终可用 */
    var hostedMissing by mutableStateOf(false)
    /** 进行中的操作："<id>:update" / "<id>:use" / "<id>:save" / "<id>:remove" / "new" */
    var hostedBusy by mutableStateOf<String?>(null)

    fun loadHosted() = viewModelScope.launch {
        try {
            val l = withContext(Dispatchers.IO) { cfgStore.adoptFromModule(); val aid = cfgStore.activeId; cfgStore.hosted.map { Hosted.of(it, it.id == aid) } }
            hostedSubs = l
        } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e }
    }

    /** 在用订阅变了：重排后台定时拉取、写 config_sub.conf */
    private suspend fun syncSchedule() = withContext(Dispatchers.IO) {
        ConfigPull.schedule(getApplication<Application>(), if (cfgStore.url.isBlank()) 0 else cfgStore.interval)
        try { cfgStore.mirror() } catch (_: Exception) { }
    }

    /** 拉取一个订阅；[apply] 时写成当前配置并让引擎使用 */
    private suspend fun pullSub(id: String, apply: Boolean, quiet: Boolean = false): ConfigPull.Result {
        val r = withContext(Dispatchers.IO) { ConfigPull.pullOne(cfgStore, id, apply) }
        if (!quiet || !r.ok) say(r.message.lineSequence().first())
        if (apply) {
            syncSchedule()
            refreshStatus(true)
            if (r.ok) { waitCore(); loadSubs(); loadProxies(); if (running) loadExit() }
        }
        return r
    }

    private fun subOp(tag: String, block: suspend () -> Unit) {
        if (hostedBusy != null) return
        hostedBusy = tag
        viewModelScope.launch {
            try { block() } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; say("失败：" + err(e)) } finally { hostedBusy = null; loadHosted() }
        }
    }

    /** 添加后立即拉取一次；还没有在用的订阅时直接使用它 */
    fun addSub(url: String, name: String, hours: Int, done: () -> Unit) = subOp("new") {
        val rec = HostedRec(ConfigSubStore.newId(), url, name, hours)
        val first = withContext(Dispatchers.IO) { val f = cfgStore.active() == null; cfgStore.put(rec); f }
        done()
        hostedBusy = "${rec.id}:update"
        pullSub(rec.id, apply = first)
    }

    fun saveSub(id: String, url: String, name: String, hours: Int, urlChanged: Boolean, done: () -> Unit) = subOp("$id:save") {
        val rec = withContext(Dispatchers.IO) { cfgStore.get(id) } ?: throw Exception("订阅不存在")
        withContext(Dispatchers.IO) { cfgStore.put(rec.copy(url = url, name = name, interval = hours)) }
        if (id == cfgStore.activeId) syncSchedule()
        done()
        if (urlChanged) { hostedBusy = "$id:update"; pullSub(id, apply = id == cfgStore.activeId) } else say("已保存")
    }

    fun updateSub(id: String) = subOp("$id:update") { pullSub(id, apply = id == cfgStore.activeId) }
    fun useSub(id: String, done: () -> Unit) = subOp("$id:use") { if (pullSub(id, apply = true).ok) done() }
    fun removeSub(id: String, done: () -> Unit) = subOp("$id:remove") {
        val wasActive = id == cfgStore.activeId
        withContext(Dispatchers.IO) { cfgStore.remove(id) }
        if (wasActive) syncSchedule()
        say("已删除")
        done()
    }

    /** 打开 App 时：在用订阅的定时拉取落后超过一小时（WorkManager 可能被系统推迟）就补一次；config.dae 有未生效的改动就同步给引擎 */
    private fun catchUp() = viewModelScope.launch {
        val h = cfgStore.interval
        if (h > 0 && cfgStore.url.isNotBlank()) {
            syncSchedule()
            if (System.currentTimeMillis() - cfgStore.lastTime > (h + 1) * 3_600_000L) {
                cfgStore.active()?.let { a -> hostedBusy = "${a.id}:update"; try { pullSub(a.id, apply = true, quiet = true) } finally { hostedBusy = null } }
                return@launch
            }
        }
        val st = withContext(Dispatchers.IO) { try { Su.status() } catch (_: Exception) { null } }
        if (st != null && st.state == RootState.Running && st.configPending) {
            val r = withContext(Dispatchers.IO) { ConfigPull.pushToEngine() }
            withContext(Dispatchers.IO) { cfgStore.record(ConfigPull.Result(r.ok, (if (r.ok) "配置已同步：" else "配置同步失败：") + r.message, r.issues)) }
            if (!r.ok) say("配置同步失败：" + r.message.lineSequence().first())
        }
    }

    // ======================= 通用设置 =======================

    var updating by mutableStateOf<String?>(null)
    /** 更新 GeoData（honk 的 POST /api/v1/geodata/update：下载、校验、启用） */
    fun runUpdate(kind: String) {
        if (updating != null) return
        if (!running) { say("Gander 未运行"); return }
        updating = kind
        viewModelScope.launch {
            try {
                val e = Api.updateGeodata()
                say(if (e == null) "GeoData 已更新" else "GeoData 更新失败：$e")
            } catch (e: Exception) { say("GeoData 更新失败：" + err(e)) }
            updating = null
        }
    }

    // ---- App / 模块 在线更新（GitHub Release gander-b*） ----
    var release by mutableStateOf<Updater.Release?>(null)
    var moduleActive by mutableStateOf<ModuleManager.State?>(null)
    /** "app" / "module" 正在下载安装 */
    var selfUpdating by mutableStateOf<String?>(null)
    var moduleNeedsReboot by mutableStateOf(false)
    private var releaseAt = 0L
    /** 检查状态：null 空闲 / "checking" / "latest" 已是最新 / "fail" 检查失败 */
    var updateCheck by mutableStateOf<String?>(null)

    val appUpdate get() = release?.takeIf { it.apkUrl != null && it.appCode > BuildConfig.VERSION_CODE }
    val moduleUpdate get() = release?.takeIf { r ->
        val m = moduleActive
        r.moduleUrl != null && m != null && r.moduleCode > maxOf(m.activeCode, m.pendingCode)
    }

    fun checkUpdates(force: Boolean = false) = viewModelScope.launch {
        val now = System.currentTimeMillis()
        try { moduleActive = withContext(Dispatchers.IO) { ModuleManager.state() } } catch (_: Exception) { }
        moduleNeedsReboot = moduleActive?.pendingReboot == true
        // 每次进设置都查（30 秒内不重复），点「App 版本」强制查
        if (!force && now - releaseAt < 30_000L && release != null) return@launch
        if (updateCheck == "checking") return@launch
        updateCheck = "checking"
        updateCheck = try {
            release = withContext(Dispatchers.IO) { Updater.latest() }
            releaseAt = now
            if (appUpdate == null) { if (force) say("已是最新版本"); "latest" } else null
        } catch (e: Exception) {
            if (force) say("检查更新失败：" + err(e))
            "fail"
        }
    }

    fun updateApp() {
        val r = appUpdate ?: return
        if (selfUpdating != null) return
        selfUpdating = "app"
        viewModelScope.launch {
            try {
                val res = withContext(Dispatchers.IO) {
                    val f = Updater.download(getApplication(), r.apkUrl!!, "gander-update.apk")
                    Updater.installApk(f).also { f.delete() }
                }
                // 安装成功时进程通常已被系统结束；能走到这里多半是失败
                if (!res.ok) say("App 更新失败：" + (res.err.ifBlank { res.out }).takeLast(200))
            } catch (e: Exception) { say("App 下载失败：" + err(e)) }
            selfUpdating = null
        }
    }

    fun updateModule() {
        val r = moduleUpdate ?: return
        if (selfUpdating != null) return
        selfUpdating = "module"
        viewModelScope.launch {
            try {
                val log = StringBuilder()
                val ok = withContext(Dispatchers.IO) {
                    val f = Updater.download(getApplication(), r.moduleUrl!!, "gander-module.zip")
                    ModuleManager.install(getApplication(), f) { log.appendLine(it) }.also { f.delete() }
                }
                if (ok) { say("模块已更新，重启手机后生效"); moduleNeedsReboot = true }
                else say("模块更新失败：" + log.toString().trim().lines().lastOrNull().orEmpty())
            } catch (e: Exception) { say("模块下载失败：" + err(e)) }
            try { moduleActive = withContext(Dispatchers.IO) { ModuleManager.state() } } catch (_: Exception) { }
            selfUpdating = null
        }
    }

    fun rebootPhone() { viewModelScope.launch(Dispatchers.IO) { ModuleManager.reboot() } }

    fun loadMore() = viewModelScope.launch {
        try { settingsMap = Root.readSettings(true); settingsLoaded = true } catch (_: Exception) { }
        refreshStatus()
    }

    // ======================= 日志 =======================

    val logLines = mutableStateListOf<String>()
    private var logOffset = 0L
    var logLevel by mutableStateOf("all")
    private var logBusy = false
    var logLoaded by mutableStateOf(false)

    fun setLevel(l: String) { logLevel = l; logOffset = 0; logLines.clear(); logLoaded = false }

    suspend fun pullLog() {
        if (logBusy) return
        logBusy = true
        val want = logLevel
        try {
            val r = Root.logTail(logOffset, want)
            if (want != logLevel) return
            if (r.offset < logOffset) logLines.clear()
            logOffset = r.offset
            logLines.addAll(r.lines)
            logLoaded = true
            if (logLines.size > 400) { val keep = logLines.takeLast(400); logLines.clear(); logLines.addAll(keep) }
        } catch (_: Exception) {
            logLoaded = true
        } finally { logBusy = false }
    }

    /** 引擎日志：读 gander-tund 的 /api/v1/logs（SSE），每次收集 2.5 秒，保留最近 400 行；API 不通时读引擎日志文件 */
    var engineLog by mutableStateOf("")
    private val engineLines = ArrayDeque<String>()
    private var engineBusy = false
    suspend fun loadEngineLog() {
        if (engineBusy) return
        engineBusy = true
        try {
            var l: List<String> = emptyList()
            if (running) {
                try { l = Api.engineLogs("info", 2500) } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e }
            }
            engineLines.addAll(l)
            while (engineLines.size > 400) engineLines.removeFirst()
            engineLog = if (engineLines.isNotEmpty()) engineLines.joinToString("\n")
            else withContext(Dispatchers.IO) { DiagText.redact(Su.engineLog(200)) }.ifBlank { if (running) "（这段时间引擎没有输出日志）" else "Gander 未运行" }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            if (engineLines.isEmpty()) engineLog = "无法读取引擎日志：" + err(e)
        } finally { engineBusy = false }
    }

    /** 诊断页：版本 · 状态 · ip rule / route / addr · 到节点服务器的路径（fwmark）· 引擎日志（已隐去密钥） */
    var diagText by mutableStateOf("")
    var diagBusy by mutableStateOf(false)
    fun runDiag() {
        if (diagBusy) return
        diagBusy = true
        diagText = "诊断中…"
        viewModelScope.launch(Dispatchers.IO) {
            val a = getApplication<Application>()
            val ver = runCatching {
                val info = a.packageManager.getPackageInfo(a.packageName, 0)
                "Gander ${info.versionName} (${info.longVersionCode})"
            }.getOrDefault("?")
            val st = try { Su.status() } catch (_: Exception) { null }
            val settings = st?.settings ?: Settings("")
            val api = HonkApi().apply { base = settings.apiAddress; secret = settings["SECRET"] }
            val text = try {
                Diagnose.collect(api, settings, ver) { t -> diagText = "$t\n诊断中…" }
            } catch (e: Exception) {
                diagText.removeSuffix("诊断中…") + "\n诊断中断：" + (e.message ?: e.javaClass.simpleName)
            }
            diagText = text
            diagBusy = false
        }
    }

    fun clearLog() = viewModelScope.launch {
        try { Root.logClear(); logLines.clear(); logOffset = 0; say("日志已清空") } catch (e: Exception) { say("清空失败：" + err(e)) }
    }

    fun exportDiag() {
        if (diagText.isBlank() || diagBusy) { say("先等诊断完成"); return }
        say("正在导出诊断信息…")
        viewModelScope.launch {
            try {
                val f = Root.diagExport(diagText)
                say(if (f != null) "诊断信息已导出至 $f（已隐去密钥与订阅链接）" else "导出失败")
            } catch (_: Exception) { say("导出超时") }
        }
    }

    // ======================= 编辑器 =======================

    var cfgText by mutableStateOf<String?>(null)
    var cfgMd5 by mutableStateOf("")
    var cfgLoadError by mutableStateOf<String?>(null)
    var cfgSaving by mutableStateOf(false)
    var cfgError by mutableStateOf<String?>(null)
    /** 保存后 honk 没起来：询问是否回滚 */
    var askRollback by mutableStateOf(false)

    fun loadConfig() {
        cfgText = null; cfgLoadError = null; cfgError = null
        viewModelScope.launch {
            try {
                val (t, m) = Root.configLoad()
                cfgText = t; cfgMd5 = m
            } catch (e: Exception) { cfgLoadError = "读取失败：" + err(e) }
        }
    }

    /** [apply]：校验后让引擎使用（热导入，必要时重启重新导入）；否则只保存，下次启动生效 */
    fun saveConfig(content: String, apply: Boolean, onSaved: () -> Unit) {
        if (cfgSaving) return
        cfgSaving = true; cfgError = null
        if (apply) say("正在校验并应用…")
        viewModelScope.launch {
            try {
                val r = Root.configSave(content, cfgMd5, push = apply)
                when (r.optString("status")) {
                    "ok" -> {
                        try { cfgMd5 = Root.configMd5() } catch (_: Exception) { }
                        onSaved()
                        say(r.optString("message").ifBlank { "配置已保存" })
                        if (apply) { refreshStatus(true); groupsReset() }
                    }
                    "invalid" -> cfgError = "配置校验失败：\n" + r.optString("error")
                    "conflict" -> cfgError = "配置文件在编辑期间已被其他程序修改，为避免覆盖未执行保存。请重新打开编辑页。"
                    else -> {
                        cfgError = "保存失败：" + (r.str("message") ?: r.str("error") ?: "")
                        if (apply && (r.str("message") ?: "").contains("没能启动")) askRollback = true
                    }
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                cfgError = "保存出错：" + err(e)
            } finally { cfgSaving = false }
        }
    }

    /** 只校验不保存：覆写后的文件交给引擎（运行时，行号对应回你的配置），没运行时做基本检查 */
    var validating by mutableStateOf(false)
    fun validateConfig(text: String) {
        if (validating) return
        validating = true
        cfgError = null
        viewModelScope.launch {
            try {
                val v = withContext(Dispatchers.IO) {
                    val o = ConfigOverride.apply(text)
                    val st = Su.status()
                    if (st.state == RootState.Running) {
                        val api = HonkApi().apply { base = st.settings.apiAddress; secret = st.settings["SECRET"] }
                        ConfigPull.mapIssues(api.validateConfig(o.text), o)
                    } else {
                        val e = basicConfigCheck(text)
                        ValidationResult(e == null, listOfNotNull(e?.let { ConfigIssue("error", null, it) }, ConfigIssue("info", null, "未运行，只做了基本检查")))
                    }
                }
                val shown = v.issues.filter { it.level != "info" }
                if (v.valid) say(if (shown.isEmpty()) "校验通过" + (v.issues.firstOrNull { it.level == "info" }?.let { "（" + it.message + "）" } ?: "") else "校验通过，有 ${shown.size} 条提示")
                if (!v.valid || shown.isNotEmpty()) {
                    cfgError = (if (v.valid) "校验通过，提示：\n" else "配置校验失败：\n") +
                        shown.joinToString("\n") { (it.line?.let { l -> "line $l: " } ?: "") + it.message }
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                cfgError = "校验失败：" + err(e)
            } finally { validating = false }
        }
    }

    /** 配置换了：节点页重新读 */
    private fun groupsReset() {
        frozen.clear()
        viewModelScope.launch { delay(800); loadProxies(); if (running) loadExit() }
    }

    fun rollbackLatest() = viewModelScope.launch {
        askRollback = false
        val r = try { Root.configRestore("") } catch (_: Exception) { null }
        if (r?.optString("status") != "ok") { say("回滚失败：" + (r?.str("message") ?: r?.str("error") ?: "")); return@launch }
        loadConfig()
        refreshStatus(true)
        say("已回滚到保存前的配置")
    }

    var backups by mutableStateOf<List<Backup>?>(null)
    fun loadBackups() { backups = null; viewModelScope.launch { backups = try { Root.configBackups() } catch (_: Exception) { emptyList() } } }

    fun restoreBackup(id: String, done: () -> Unit) = viewModelScope.launch {
        val r = try { Root.configRestore(id) } catch (_: Exception) { null }
        if (r?.optString("status") == "ok") { say("已还原 $id"); done(); loadConfig(); refreshStatus(true) }
        else say("还原失败：" + (r?.str("error") ?: r?.str("message") ?: ""))
    }

    init {
        catchUp()
    }
}
