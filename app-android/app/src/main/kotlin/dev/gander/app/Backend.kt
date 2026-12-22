package dev.gander.app

import android.content.Context
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/*
 * Backend：
 *  - Root：su（常驻 root shell 池 ShellPool）只做启停（模块的 gander.sh）、settings.conf、配置文件与日志；
 *  - Api：直接用 HTTP 访问 gander-tund 的原生 API（/api/v1/...），把节点 / 策略组 / 连接 / 订阅
 *    转成界面原来使用的形状（Clash 风格的 proxies / providers / connections），界面层基本不用改；
 *  - Prefs：持久化缓存与界面偏好。
 * 配置的校验、热导入、重启重新导入在 Config.kt（ConfigPull，来自 Honk Box）。
 * 所有 I/O 都在 Dispatchers.IO 上，界面线程只读状态。
 */

/** 持久化：上一次的结果（冷启动秒开）和界面偏好 */
object Prefs {
    lateinit var sp: SharedPreferences
        private set
    lateinit var cacheDir: File
        private set
    lateinit var app: Context
        private set
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun init(ctx: Context) {
        if (::sp.isInitialized) return
        app = ctx.applicationContext
        sp = ctx.getSharedPreferences("gander.repo", Context.MODE_PRIVATE)
        cacheDir = ctx.cacheDir
        Root.restore()
    }

    fun get(k: String): String? = sp.getString("p.$k", null)
    fun set(k: String, v: String) = sp.edit().putString("p.$k", v).apply()
}

/** shell 片段里用 § 代替 $（避开 Kotlin 字符串模板） */
private fun shx(s: String) = s.replace('§', '$')

fun md5(text: String): String =
    MessageDigest.getInstance("MD5").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

/** su：模块脚本 gander.sh 与 /data/adb/gander 下的文件 */
object Root {
    val MOD get() = ModuleManager.MOD_DIR
    val SH get() = "$MOD/scripts/gander.sh"
    const val DATA = "/data/adb/gander"
    const val SETTINGS = "$DATA/settings.conf"
    const val LOG = "$DATA/run/gander.log"
    const val NO_AUTOSTART = "$DATA/no_autostart"
    private val prefs get() = Prefs.sp
    private val scope get() = Prefs.scope

    internal fun restore() {
        try {
            val o = JSONObject(prefs.getString("stale", "{}") ?: "{}")
            o.keys().forEach { k -> stale[k] = o.optString(k) }
        } catch (_: Exception) { }
        statusCache = prefs.getString("status", null)?.let { CoreStatus.from(parseObj(it)) }
        modeCache = prefs.getString("mode", null)?.let { ModePage.from(parseObj(it)) }
    }

    fun q(v: String) = RootShell.q(v)

    // 页面读取最多 4 条并发；写操作不排队
    private val readSlots = Semaphore(4)

    private suspend fun raw(cmd: String, timeout: Long): R = withContext(Dispatchers.IO) {
        val r = ShellPool.run(cmd, timeout)
        R(r.code, r.out, r.err)
    }

    data class R(val code: Int, val out: String, val err: String)

    private val cache = ConcurrentHashMap<String, Pair<Long, R>>()
    private val inflight = ConcurrentHashMap<String, Deferred<R>>()
    private val stale = ConcurrentHashMap<String, String>()
    @Volatile private var gen = 0

    private var staleJob: Job? = null
    private fun persistStale() {
        if (staleJob?.isActive == true) return
        staleJob = scope.launch {
            delay(800)
            val o = JSONObject()
            var n = 0
            for ((k, v) in stale) {
                if (v.length < 120_000 && n + v.length < 600_000 && !Regex("\\btail\\b|logcat|\\.log\\b").containsMatchIn(k)) {
                    o.put(k, v); n += v.length
                }
            }
            prefs.edit().putString("stale", o.toString()).apply()
        }
    }

    private suspend fun fetchRead(cmd: String, timeout: Long): R {
        inflight[cmd]?.let { return it.await() }
        val d = CompletableDeferred<R>()
        val prev = inflight.putIfAbsent(cmd, d)
        if (prev != null) return prev.await()
        val g = gen
        try {
            val r = readSlots.withPermit { raw(cmd, timeout) }
            if (g == gen) {
                stale[cmd] = r.out
                cache[cmd] = System.currentTimeMillis() to r
                persistStale()
            }
            d.complete(r)
            return r
        } catch (e: Throwable) {
            d.completeExceptionally(e)
            throw e
        } finally {
            inflight.remove(cmd, d)
        }
    }

    /** 带缓存的只读调用；fresh=true 跳过缓存和 stale（启动/停止后读状态用） */
    private suspend fun rexec(cmd: String, ttl: Long, timeout: Long = 20_000, fresh: Boolean = false): R {
        if (!fresh) {
            cache[cmd]?.let { (at, r) -> if (System.currentTimeMillis() - at < ttl) return r }
            stale[cmd]?.let { s ->
                scope.launch { try { fetchRead(cmd, timeout) } catch (_: Exception) { } }
                return R(0, s, "")
            }
        }
        return fetchRead(cmd, timeout)
    }

    /** 写：清缓存、作废进行中的读，不排队 */
    private suspend fun exec(cmd: String, timeout: Long = 20_000): R {
        invalidate()
        return raw(cmd, timeout)
    }

    fun invalidate() { cache.clear(); gen++ }

    /** 不缓存的读（日志、编辑器），不清状态缓存 */
    internal suspend fun rx(cmd: String, timeout: Long = 20_000): R = readSlots.withPermit { raw(cmd, timeout) }

    // ------------------------------------------------------------ core / status

    @Volatile var statusCache: CoreStatus? = null
        private set

    private val STATUS_CMD get() =
        "if [ -f $SH ]; then sh $SH status --json 2>/dev/null; else echo '{\"running\":false,\"state\":\"nomodule\",\"last_error\":\"没有找到 Gander 模块\"}'; fi; " +
            "echo ---S---; cat $SETTINGS 2>/dev/null; true"

    suspend fun status(fresh: Boolean = false): CoreStatus {
        val o = rexec(STATUS_CMD, 1500, 20_000, fresh)
        val j = parseObj(o.out.substringBefore("---S---")) ?: JSONObject()
        val st = Settings(o.out.substringAfter("---S---", ""))
        val running = j.optBoolean("running", false)
        j.put("state", if (running) "running" else j.optString("state", "stopped").ifEmpty { "stopped" })
        j.put("controller", st.apiAddress)
        j.put("secret", st["SECRET"])
        Api.engineVersion?.let { j.put("version", it) }
        val s = CoreStatus.from(j)
        statusCache = s
        prefs.edit().putString("status", j.toString()).apply()
        return s
    }

    suspend fun start() = exec("sh $SH start", 90_000)
    suspend fun stop() = exec("sh $SH stop", 60_000)
    suspend fun restart() = exec("sh $SH restart", 120_000)

    /** 打开 App 时预读状态和设置，顺带拉起 Wi-Fi 自动启停守护（未开启时脚本什么都不做） */
    fun warmup() {
        scope.launch { try { rx("[ -f $SMART ] && sh $SMART ensure; true", 15_000) } catch (_: Exception) { } }
        scope.launch { try { status() } catch (_: Exception) { } }
        scope.launch { try { readSettings() } catch (_: Exception) { } }
    }

    // ------------------------------------------------------------ Wi-Fi 自动启停（smart.sh）

    val SMART get() = "$MOD/scripts/smart.sh"

    /** 模块里有没有 smart.sh（旧模块没有） */
    suspend fun smartSupported(): Boolean = rexec("[ -f $SMART ] && echo 1 || echo 0", 10_000).out.trim() == "1"

    suspend fun smartStatus(fresh: Boolean = false): SmartStatus =
        SmartStatus.from(parseObj(rexec("sh $SMART status --json", 4000, 20_000, fresh).out))

    /** SMART 开关：写 settings.conf，然后拉起 / 结束守护（结束时解除它造成的暂停） */
    suspend fun smartEnable(on: Boolean) {
        writeSettings(mapOf("SMART" to if (on) "1" else "0"))
        val r = exec("sh $SMART " + if (on) "ensure" else "kill", 60_000)
        if (on && r.code != 0) throw Exception("守护未启动")
    }

    suspend fun ssidList(): List<String> = parseArr(rx("sh $SMART ssid list --json").out).strings()
    suspend fun ssidAdd(name: String?): JSONObject? =
        parseObj(exec("sh $SMART ssid add " + (if (!name.isNullOrEmpty()) q(name) + " " else "") + "--json").out)
    suspend fun ssidRemove(name: String): JSONObject? = parseObj(exec("sh $SMART ssid remove ${q(name)} --json").out)

    // ------------------------------------------------------------ settings.conf

    /** settings.conf 的键值，外加 ENABLE（开机自启：no_autostart 不存在为 1） */
    suspend fun readSettings(fresh: Boolean = false): Map<String, String> {
        val o = rexec("cat $SETTINGS 2>/dev/null; echo; [ -f $NO_AUTOSTART ] && echo ENABLE=0 || echo ENABLE=1", 3000, 20_000, fresh)
        return Settings(o.out).map
    }

    /** 改 settings.conf 里的键（保留注释和顺序）；ENABLE 改的是开机自启标记文件 */
    suspend fun writeSettings(kv: Map<String, String>) {
        val en = kv["ENABLE"]
        val rest = kv - "ENABLE"
        if (en != null) {
            val r = exec(if (en == "0") "touch $NO_AUTOSTART" else "rm -f $NO_AUTOSTART")
            if (r.code != 0) throw Exception(r.err.ifBlank { "errno ${r.code}" })
        }
        if (rest.isEmpty()) return
        val raw = rx("cat $SETTINGS").out
        if (raw.isBlank()) throw Exception("读不到 $SETTINGS")
        val text = Settings(raw).with(rest)
        val body = if (text.endsWith("\n")) text else text + "\n"
        val r = exec("cat > $SETTINGS.tmp <<'GANDER_EOF'\n${body}GANDER_EOF\nchmod 600 $SETTINGS.tmp && mv -f $SETTINGS.tmp $SETTINGS")
        if (r.code != 0) throw Exception(r.err.ifBlank { "写入失败（${r.code}）" })
    }

    // ------------------------------------------------------------ logs / diag

    /** honk.log 末尾（首读最多 48KB），之后按字节偏移增量读；level 不过滤（运行日志是脚本 + gander-tund 输出） */
    suspend fun logTail(since: Long, @Suppress("UNUSED_PARAMETER") level: String): LogChunk {
        try {
            val find = "f=$LOG; [ -f \"\$f\" ] || exit 3; s=\$(stat -c %s \"\$f\"); echo \"\$s\"; "
            val r0 = withContext(Dispatchers.IO) { RootShell.runRaw(find + "if [ $since -le 0 ] || [ $since -gt \$s ]; then tail -c 49152 \"\$f\"; else tail -c +${since + 1} \"\$f\" | head -c 262144; fi", 8_000) }
            if (r0.code == 0) {
                val txt = String(r0.out, Charsets.UTF_8)
                val nl = txt.indexOf('\n')
                val size = txt.substring(0, nl.coerceAtLeast(0)).trim().toLongOrNull()
                if (size != null) {
                    var body = txt.substring(nl + 1)
                    val fresh = since <= 0 || since > size
                    if (fresh && size > 49152) body = body.substringAfter('\n', "")
                    val consumed = if (fresh) size else since + body.toByteArray(Charsets.UTF_8).size
                    val lines = body.split('\n').filter { it.isNotBlank() }.map { DiagText.redact(it) }
                    return LogChunk(if (fresh) size else consumed.coerceAtMost(size), lines)
                }
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
        }
        return LogChunk(since, emptyList())
    }

    suspend fun logClear() = exec(": > $LOG")

    /** 诊断文本写到 /sdcard/Download，返回文件路径 */
    suspend fun diagExport(text: String): String? = withContext(Dispatchers.IO) {
        val local = File(Prefs.cacheDir, "diag.txt")
        local.writeText(text, Charsets.UTF_8)
        val ts = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date())
        val out = "/sdcard/Download/gander-diag-$ts.txt"
        val r = raw("mkdir -p /sdcard/Download && cp -f ${q(local.absolutePath)} $out && chmod 644 $out && echo OK", 20_000)
        local.delete()
        if (r.out.contains("OK")) out else null
    }

    // ------------------------------------------------------------ config editor

    /** 读配置：path 为空读用户的配置源（config.source.dae，没有时 config.dae）并返回 md5 用于冲突检测 */
    suspend fun configLoad(path: String? = null): Pair<String, String> = withContext(Dispatchers.IO) {
        if (path != null) {
            val r = RootShell.runRaw("cat ${q(path)}", 60_000)
            if (r.code != 0) throw Exception("读取失败（${r.code}）")
            return@withContext String(r.out, Charsets.UTF_8) to ""
        }
        val t = ConfigFile.readSource() ?: throw Exception("读不到 ${ConfigFile.SOURCE}")
        t to md5(t)
    }

    suspend fun configMd5(): String = withContext(Dispatchers.IO) { ConfigFile.readSource()?.let { md5(it) } ?: "" }

    /**
     * 保存：覆写成 config.dae → 校验（引擎运行时用 API）→ 备份并写入 → [push] 时热导入（不行就重启重新导入）。
     * 返回 {status: ok|invalid|conflict|error, message, error}
     */
    suspend fun configSave(content: String, expectMd5: String?, push: Boolean = true): JSONObject = withContext(Dispatchers.IO) {
        invalidate()
        if (!expectMd5.isNullOrEmpty()) {
            val cur = ConfigFile.readSource()
            if (cur != null && md5(cur) != expectMd5) return@withContext JSONObject().put("status", "conflict")
        }
        val r = ConfigPull.applyConfig(content, force = true, push = push)
        ConfigSubStore(Prefs.app).record(r)
        resultJson(r)
    }

    fun resultJson(r: ConfigPull.Result): JSONObject = when {
        r.ok -> JSONObject().put("status", "ok").put("message", r.message)
        r.issues.any { it.level == "error" } -> JSONObject().put("status", "invalid").put(
            "error",
            r.issues.filter { it.level != "info" }.joinToString("\n") { (it.line?.let { l -> "line $l: " } ?: "") + it.message } + "\n" + r.message,
        ).put("message", r.message)
        else -> JSONObject().put("status", "error").put("message", r.message)
    }

    suspend fun configBackups(): List<Backup> {
        val o = rx(shx("for f in $DATA/config.source.dae.bak $DATA/config.dae.bak; do [ -f \"§f\" ] && { stat -c '%n|%s|%Y' \"§f\"; break; }; done; true"))
        return o.out.lines().mapNotNull { ln ->
            val p = ln.split('|')
            if (p.size < 3) return@mapNotNull null
            val t = p[2].trim().toLongOrNull() ?: 0
            Backup(p[0].substringAfterLast('/'), p[1].trim().toLongOrNull() ?: 0,
                java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US).format(java.util.Date(t * 1000)))
        }
    }

    /** 还原备份（上一次保存前的配置源），重新生成 config.dae 并让引擎使用 */
    suspend fun configRestore(@Suppress("UNUSED_PARAMETER") id: String): JSONObject = withContext(Dispatchers.IO) {
        invalidate()
        val bak = ConfigFile.readBackup() ?: return@withContext JSONObject().put("status", "error").put("message", "没有备份")
        val r = ConfigPull.applyConfig(bak)
        ConfigSubStore(Prefs.app).record(r)
        resultJson(r)
    }

    // ------------------------------------------------------------ 代理方式（settings.conf）

    @Volatile var modeCache: ModePage? = null
        private set

    private fun keepMode(d: ModePage): ModePage {
        modeCache = d
        prefs.edit().putString("mode", d.toJson().toString()).apply()
        return d
    }

    suspend fun uiMode(fresh: Boolean = false): ModePage {
        val s = readSettings(fresh)
        val core = statusCache ?: try { status() } catch (_: Exception) { CoreStatus() }
        val apps = (s["APP_LIST"] ?: "").split(Regex("\\s+")).count { it.isNotBlank() }
        return keepMode(ModePage(settings = s, core = core, appsCount = apps))
    }

    /** 写 settings.conf；[apply] 不为空且 honk 在运行时重启（gander.sh 只在启动时读设置） */
    suspend fun uiSet(kv: Map<String, String>, apply: String?): ModePage {
        writeSettings(kv)
        var err: String? = null
        if (!apply.isNullOrEmpty() && (statusCache?.running == true)) {
            val r = restart()
            val st = status(true)
            if (!st.running) err = "重启后未运行：" + st.lastError.ifBlank { r.err.ifBlank { "请查看日志" } }
        }
        return uiMode(true).copy(applyError = err)
    }

    /** 连通性自检（只读）：模块、TUN、服务、路由、配置、API */
    suspend fun selfTest(): List<SelfTestItem> {
        val o = rx(
            shx(
                """
                if [ -f $SH ]; then echo "模块|§(sed -n 's/^version=//p' $MOD/module.prop)|ok"; else echo "模块|未安装|fail"; fi
                if [ -c /dev/net/tun ] || [ -c /dev/tun ]; then echo "TUN 设备|/dev/net/tun|ok"; else echo "TUN 设备|内核没有 TUN|fail"; fi
                if sh $SH status >/dev/null 2>&1; then echo "Gander 服务|运行中|ok"; else echo "Gander 服务|未运行|warn"; fi
                . $SETTINGS 2>/dev/null
                if ip link show "§TUN" >/dev/null 2>&1; then echo "TUN 网卡|§TUN 已创建|ok"; else echo "TUN 网卡|§TUN 不存在|warn"; fi
                n=§(ip rule 2>/dev/null | grep -c "lookup §TABLE")
                if [ "§n" -gt 0 ]; then echo "策略路由|§n 条规则 → 表 §TABLE|ok"; else echo "策略路由|没有规则|warn"; fi
                if ip route show table "§TABLE" 2>/dev/null | grep -q "^default"; then echo "路由表 §TABLE|默认路由 → §TUN|ok"; else echo "路由表 §TABLE|没有默认路由|warn"; fi
                w=§(sha256sum $DATA/config.dae 2>/dev/null | cut -d' ' -f1); h=§(tr -d ' \n' < $DATA/applied.sha 2>/dev/null)
                if [ -z "§w" ]; then echo "配置|没有 config.dae|fail"; elif [ "§w" = "§h" ]; then echo "配置|引擎在用当前 config.dae|ok"; else echo "配置|config.dae 有改动未生效|warn"; fi
                [ -f $DATA/reseed.err ] && echo "配置导入|§(head -c 160 $DATA/reseed.err | tr '\n|' '  ')|fail"
                true
                """.trimIndent(),
            ),
            20_000,
        )
        val list = o.out.lines().mapNotNull { ln ->
            val p = ln.split('|')
            if (p.size < 3) null else SelfTestItem(p[0], p[1], p[2].trim())
        }.toMutableList()
        val v = Api.version()
        list += if (v != null) SelfTestItem("原生 API", "honk $v", "ok") else SelfTestItem("原生 API", "连不上 gander-tund（地址 / SECRET）", if (statusCache?.running == true) "fail" else "warn")
        return list
    }

    /** 已安装应用（分应用代理名单），sel = 在 APP_LIST 里 */
    suspend fun appsList(): List<AppPkg> = withContext(Dispatchers.IO) {
        val sel = (readSettings(true)["APP_LIST"] ?: "").split(Regex("\\s+")).filter { it.isNotBlank() }.toSet()
        val pm = Prefs.app.packageManager
        val me = Prefs.app.packageName
        pm.getInstalledApplications(0).asSequence()
            .filter { it.packageName != me }
            .sortedWith(compareBy<ApplicationInfo>({ it.flags and ApplicationInfo.FLAG_SYSTEM != 0 }, { it.packageName }))
            .map { AppPkg(it.packageName, it.packageName in sel) }
            .toList()
    }

    suspend fun appsSave(pkgs: List<String>) = writeSettings(mapOf("APP_LIST" to pkgs.distinct().joinToString(" ")))

    /** 策略组图标的 root 下载：模块没有 icon.sh，界面直接下载 */
    @Suppress("UNUSED_PARAMETER", "RedundantSuspendModifier")
    suspend fun iconData(url: String): ByteArray? = null
}

/** gander-tund 原生 API：App 直接 HTTP 访问，不经 su。返回 Clash 风格的结构给界面用 */
object Api {
    const val TEST_URL = "https://www.gstatic.com/generate_204"
    private val prefs get() = Prefs.sp
    private val scope get() = Prefs.scope

    @Volatile var engineVersion: String? = null
        private set

    data class Ctl(val raw: String, val secret: String)

    @Volatile private var ctl: Ctl? = null

    fun resetCtl() { ctl = null }

    /** API 地址与 secret：取自 settings.conf（API= / SECRET=），记住上次的值，冷启动不等脚本 */
    suspend fun ctlInfo(fresh: Boolean = false): Ctl {
        ctl?.let { if (!fresh) return it }
        if (!fresh) {
            val sv = prefs.getString("ctl", null)?.let { parseObj(it) }
            if (sv != null && sv.optString("raw").isNotEmpty()) {
                val c = Ctl(sv.optString("raw"), sv.optString("secret"))
                ctl = c
                scope.launch { try { ctlInfo(true) } catch (_: Exception) { } }
                return c
            }
        }
        val s = Root.status(fresh)
        val c = Ctl(s.controller.ifEmpty { "127.0.0.1:9090" }, s.secret)
        ctl = c
        prefs.edit().putString("ctl", JSONObject().put("raw", c.raw).put("secret", c.secret).toString()).apply()
        return c
    }

    class HttpError(val http: Int, msg: String) : Exception(msg)

    private fun bodyJson(txt: String): Any = try {
        if (txt.isBlank()) JSONObject() else if (txt.trim().startsWith("[")) JSONArray(txt) else JSONObject(txt)
    } catch (_: Exception) { JSONObject().put("message", txt) }

    private val mcInflight = ConcurrentHashMap<String, Deferred<Any>>()

    /** 一次 API 请求（Dispatchers.IO）；相同的 GET 并发时合并成一次 */
    suspend fun mc(method: String, path: String, body: JSONObject? = null, timeoutMs: Int = 8000): Any {
        val key = if (method == "GET") path else null
        if (key != null) mcInflight[key]?.let { return it.await() }
        val d = CompletableDeferred<Any>()
        if (key != null) {
            val prev = mcInflight.putIfAbsent(key, d)
            if (prev != null) return prev.await()
        }
        try {
            val r = mcDo(method, path, body, timeoutMs)
            d.complete(r)
            return r
        } catch (e: Throwable) {
            d.completeExceptionally(e)
            throw e
        } finally {
            if (key != null) mcInflight.remove(key, d)
        }
    }

    private suspend fun mcDo(method: String, path: String, body: JSONObject?, timeoutMs: Int): Any = withContext(Dispatchers.IO) {
        val c = ctlInfo()
        val r = try {
            CtlProxy.request(c.raw, method, path, body?.toString(), c.secret, timeoutMs)
        } catch (e: CtlProxy.TransportException) {
            if (e.message != "请求超时") ctl = null
            throw Exception(e.message ?: "gander-tund API 不可达")
        }
        val j = bodyJson(r.body)
        if (!r.ok) {
            val o = j as? JSONObject
            val msg = o?.optJSONObject("error")?.str("message") ?: o?.str("message")
            throw HttpError(r.code, if (r.code == 401) "API 鉴权失败（settings.conf 的 SECRET）" else msg ?: "HTTP ${r.code}")
        }
        j
    }

    /** 等一个异步操作（{operation_id, href}）结束，返回操作对象；不是操作就原样返回 */
    private suspend fun finish(res: Any, maxSeconds: Int = 90): JSONObject {
        val j = res as? JSONObject ?: return JSONObject()
        if (!j.has("operation_id")) return j
        val href = j.optString("href").ifEmpty { "/api/v1/operations/" + j.optString("operation_id") }
        repeat(maxSeconds) {
            delay(1000)
            val op = mc("GET", href) as? JSONObject ?: JSONObject()
            when (op.optString("status")) {
                "succeeded", "failed" -> return op
            }
        }
        throw Exception("操作超时")
    }

    private fun opError(op: JSONObject, fallback: String): String? =
        if (op.optString("status") == "failed") op.optJSONObject("error")?.str("message") ?: fallback else null

    /** 实时页面的轮询间隔（直连 HTTP，开销很小） */
    fun pollMs(fast: Long) = fast

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    // ---- 缓存：节点 / 模式 / 订阅上一次的结果（内存 + 持久化），界面先画缓存再刷新 ----

    private val objCache = ConcurrentHashMap<String, JSONObject>()
    fun cached(k: String): JSONObject? {
        objCache[k]?.let { return it }
        val v = prefs.getString("c.$k", null)?.let { try { JSONObject(it) } catch (_: Exception) { null } } ?: return null
        objCache[k] = v
        return v
    }

    private val keepJobs = ConcurrentHashMap<String, Job>()
    private fun keep(k: String, j: JSONObject): JSONObject {
        objCache[k] = j
        keepJobs[k]?.cancel()
        keepJobs[k] = scope.launch {
            delay(400)
            try { prefs.edit().putString("c.$k", j.toString()).apply() } catch (_: Exception) { }
        }
        return j
    }

    // ------------------------------------------------------------ catalog → proxies

    /** 节点 id → 界面上的名字（重名时加序号）、策略组 id → 名字；proxies() 每次更新 */
    @Volatile private var nodeNames: Map<String, String> = emptyMap()
    @Volatile private var groupNames: Map<String, String> = emptyMap()

    private suspend fun paged(path: String, key: String): List<JSONObject> {
        val out = ArrayList<JSONObject>()
        var cursor: String? = null
        var guard = 0
        do {
            val sep = if (path.contains('?')) "&" else "?"
            val page = mc("GET", path + sep + "limit=1000" + (cursor?.let { "&cursor=" + enc(it) } ?: ""), null, 10_000) as? JSONObject ?: break
            out += page.optJSONArray(key).objects()
            cursor = page.str("next_cursor")
        } while (cursor != null && guard++ < 50)
        return out
    }

    private fun nodeType(n: JSONObject, name: String): String {
        val proto = n.str("protocol")
        val builtin = n.str("provider_id") == null && proto == null
        return when {
            builtin && (name.equals("block", true) || name.equals("reject", true)) -> "Reject"
            builtin -> "Direct"
            proto == null -> "Chain"
            else -> protocolName(proto, n.str("stream_transport"))
        }
    }

    /** 节点最近一次测速（health 行里 TCP 端到端优先）：Delay(ms, 时间)，失败 ms = 0 */
    private fun lastDelay(rows: JSONArray?): JSONObject? {
        if (rows == null || rows.length() == 0) return null
        var best: JSONObject? = null
        var bestScore = Long.MIN_VALUE
        var failed: String? = null
        for (i in 0 until rows.length()) {
            val h = rows.optJSONObject(i) ?: continue
            val ms = h.num("latency_ms")
            val t = h.str("observed_at") ?: ""
            if (h.optString("state") == "healthy" && ms != null) {
                val m = h.optString("measurement")
                val rank = (if (h.optString("transport") == "tcp") 2 else 0) + (if (m != "tcp_connect" && m != "dns_round_trip") 1 else 0)
                val score = rank * 10_000_000_000_000L + (epochMs(t) ?: 0)
                if (score > bestScore) { bestScore = score; best = JSONObject().put("delay", ms.toInt().coerceAtLeast(1)).put("time", t) }
            } else if (h.optString("state") == "unavailable") {
                if (failed == null || t > failed) failed = t
            }
        }
        return best ?: failed?.let { JSONObject().put("delay", 0).put("time", it) }
    }

    /**
     * 节点 + 策略组 → {"proxies": {名字: {name, type, now, all, icon, history, honkId, memberIds, selectable}}}，
     * 另加 GLOBAL（全局模式的目标：全部策略组和节点）。
     */
    suspend fun proxies(): JSONObject {
        val nodes = paged("/api/v1/nodes", "nodes")
        val list = (mc("GET", "/api/v1/groups") as? JSONArray).objects()
        val groups = list.mapNotNull { g ->
            val id = g.str("id") ?: return@mapNotNull null
            try { mc("GET", "/api/v1/groups/" + enc(id)) as? JSONObject } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; null }
        }
        val mode = try { mc("GET", "/api/v1/x-honk/runtime/mode", null, 4000) as? JSONObject } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; null }

        val used = HashSet<String>().apply { add("GLOBAL") }
        fun uniq(n0: String): String {
            val n = n0.ifEmpty { "?" }
            var k = n
            var i = 2
            while (!used.add(k)) { k = "$n ($i)"; i++ }
            return k
        }
        val gName = LinkedHashMap<String, String>()
        for (g in groups) gName[g.getString("id")] = uniq(g.optString("name"))
        val nName = LinkedHashMap<String, String>()
        for (n in nodes) n.str("id")?.let { nName[it] = uniq(n.optString("name")) }

        val px = JSONObject()
        val globalAll = JSONArray()
        for (g in groups) {
            val id = g.getString("id")
            val name = gName[id]!!
            globalAll.put(name)
            val members = g.optJSONArray("members").objects()
            val mids = JSONObject()
            val all = JSONArray()
            for (m in members) {
                val mid = m.optString("id")
                val mn = (if (m.optString("kind") == "group") gName[mid] else nName[mid]) ?: gName[mid] ?: nName[mid] ?: m.optString("name")
                all.put(mn)
                mids.put(mn, mid)
            }
            val runtime = g.optJSONObject("runtime")
            val sel = runtime?.optJSONObject("selection")?.let { it.optJSONObject("tcp") ?: it.optJSONObject("udp") }
            val selId = sel?.str("member_id")
            val policy = g.optJSONObject("policy")?.str("kind") ?: "selector"
            val type = when (policy) {
                "selector" -> "Selector"
                "urltest" -> "URLTest"
                "loadbalance" -> "LoadBalance"
                "fallback" -> "Fallback"
                "score" -> "Score"
                else -> policy.replaceFirstChar { it.uppercase() }
            }
            val caps = g.optJSONObject("capabilities")
            val o = JSONObject().put("name", name).put("type", type).put("all", all).put("honkId", id).put("memberIds", mids)
                .put("selectable", caps?.optBoolean("can_select") == true || caps?.optBoolean("can_override") == true)
            members.firstOrNull { it.optString("id") == selId }?.let { m -> o.put("now", all.optString(members.indexOf(m))) }
            g.str("icon")?.let { o.put("icon", it) }
            g.optJSONObject("config")?.str("check_url")?.let { o.put("testUrl", it) }
            px.put(name, o)
        }
        for (n in nodes) {
            val id = n.str("id") ?: continue
            val name = nName[id] ?: continue
            val type = nodeType(n, name)
            if (type != "Direct" && type != "Reject") globalAll.put(name)
            val o = JSONObject().put("name", name).put("type", type).put("honkId", id)
            lastDelay(n.optJSONArray("health"))?.let { o.put("history", JSONArray().put(it)) }
            px.put(name, o)
        }
        // 全局模式：目标是一个策略组或节点
        val target = mode?.optJSONObject("target")
        val tName = target?.let { t -> val tid = t.optString("id"); if (t.optString("kind") == "group") gName[tid] else nName[tid] }
        val gmids = JSONObject()
        gName.forEach { (id, n) -> gmids.put(n, id) }
        val glob = JSONObject().put("name", "GLOBAL").put("type", "Selector").put("all", globalAll).put("selectable", true).put("memberIds", gmids)
        if (tName != null) glob.put("now", tName)
        px.put("GLOBAL", glob)

        nodeNames = nName
        groupNames = gName
        return keep("proxies", JSONObject().put("proxies", px))
    }

    /** {"mode": rule|global|direct}；引擎没有模式接口时为 rule */
    suspend fun configs(): JSONObject {
        val m = try {
            (mc("GET", "/api/v1/x-honk/runtime/mode", null, 4000) as? JSONObject)?.str("mode")
        } catch (e: HttpError) {
            if (e.http == 404) "rule" else throw e
        }
        return keep("configs", JSONObject().put("mode", m ?: "rule"))
    }

    /** 订阅（honk providers）→ {"providers": {名字: {vehicleType HTTP|Inline, updatedAt, subscriptionInfo, proxies, honkId, url}}} */
    suspend fun providers(): JSONObject {
        val provs = paged("/api/v1/providers", "providers")
        val nodes = try { paged("/api/v1/nodes", "nodes") } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; emptyList() }
        val names = nodeNames
        val out = JSONObject()
        for (p in provs) {
            val id = p.optString("id")
            val name = p.optString("name").ifEmpty { id }
            val o = JSONObject().put("name", name).put("vehicleType", if (p.optString("kind") == "subscription") "HTTP" else "Inline").put("honkId", id)
            p.str("updated_at")?.let { o.put("updatedAt", it) }
            p.str("url_redacted")?.let { o.put("url", it) }
            p.optJSONObject("last_error")?.str("message")?.let { o.put("error", it) }
            val t = p.optJSONObject("traffic")
            val exp = p.str("expires_at")?.let(::epochMs)
            if (t != null || exp != null) {
                o.put(
                    "subscriptionInfo",
                    JSONObject().put("Upload", t.num("upload_bytes") ?: 0).put("Download", t.num("download_bytes") ?: 0)
                        .put("Total", t.num("total_bytes") ?: 0).put("Expire", (exp ?: 0) / 1000),
                )
            }
            val arr = JSONArray()
            for (n in nodes) {
                if (n.str("provider_id") != id) continue
                val nid = n.optString("id")
                val nn = names[nid] ?: n.optString("name")
                val x = JSONObject().put("name", nn).put("type", nodeType(n, nn)).put("honkId", nid)
                lastDelay(n.optJSONArray("health"))?.let { x.put("history", JSONArray().put(it)) }
                arr.put(x)
            }
            o.put("proxies", arr)
            out.put(name, o)
        }
        return keep("providers", JSONObject().put("providers", out))
    }

    private fun pxOf(name: String): JSONObject? = cached("proxies")?.optJSONObject("proxies")?.optJSONObject(name)

    /**
     * 选择节点：策略组用 member id；GLOBAL 改全局模式的目标。返回引擎里这个组此刻选中的成员名（null = 读不到）。
     *
     * honk 的 PUT /groups/{id}/selection 先发布新选择，再等经过这个组的旧连接全部关掉才回应
     * （组开了 interrupt_connections 时）；那一步没有上限，长连接 / 半死的连接能让它一直挂着。
     * 所以 PUT 在后台跑（长超时，不被界面取消），这里同时回读组的当前选择：读到新成员就算成功，
     * 不等旧连接关完；到 [SELECT_WAIT_MS] 还没确认就返回引擎此刻的选择，由界面显示真实结果。
     */
    suspend fun selectProxy(group: String, name: String): String? {
        val g = pxOf(group) ?: throw Exception("找不到策略组 $group")
        if (group == "GLOBAL") {
            val t = pxOf(name) ?: throw Exception("找不到 $name")
            val isGroup = t.has("all")
            val tid = t.str("honkId") ?: throw Exception("找不到 $name")
            mc(
                "PUT", "/api/v1/x-honk/runtime/mode",
                JSONObject().put("mode", "global").put("target", JSONObject().put("kind", if (isGroup) "group" else "node").put("id", tid)),
            )
            return name
        }
        val gid = g.str("honkId") ?: throw Exception("找不到策略组 $group")
        val mids = g.optJSONObject("memberIds") ?: throw Exception("$group 里没有 $name")
        val mid = mids.str(name) ?: throw Exception("$group 里没有 $name")
        fun nameOf(id: String?): String? = id?.let { x -> mids.keys().asSequence().firstOrNull { mids.optString(it) == x } }
        val put = scope.async {
            mc("PUT", "/api/v1/groups/" + enc(gid) + "/selection", JSONObject().put("member_id", mid).put("network", "both"), SELECT_PUT_MS)
        }
        val t0 = System.currentTimeMillis()
        var last: String? = null
        while (true) {
            withTimeoutOrNull(SELECT_POLL_MS) { put.join() }
            if (put.isCompleted) {
                val done = runCatching { put.await() }
                if (done.isSuccess) return name
                // 选择已发布、只是旧连接没确认关掉（或请求本身超时）：以引擎里的实际选择为准
                last = runCatching { groupSelection(gid) }.getOrNull()
                if (last == mid) return name
                val e = done.exceptionOrNull()
                if (e is HttpError && e.http in 400..499) throw e
                return nameOf(last) ?: throw (e ?: Exception("切换失败"))
            }
            last = runCatching { groupSelection(gid) }.getOrNull() ?: last
            if (last == mid) return name
            if (System.currentTimeMillis() - t0 >= SELECT_WAIT_MS) return nameOf(last)
        }
    }

    /** 选择 PUT 的读超时（后台继续等旧连接关闭）、界面最多等多久、回读间隔 */
    private const val SELECT_PUT_MS = 30_000
    private const val SELECT_WAIT_MS = 10_000L
    private const val SELECT_POLL_MS = 700L

    /** 一个策略组此刻选中的 member id（tcp 优先） */
    private suspend fun groupSelection(gid: String): String? {
        val o = mc("GET", "/api/v1/groups/" + enc(gid), null, 4000) as? JSONObject ?: return null
        val sel = o.optJSONObject("runtime")?.optJSONObject("selection")?.let { it.optJSONObject("tcp") ?: it.optJSONObject("udp") }
        return sel?.str("member_id")
    }

    /** 断开经过这个组的连接（换节点后已有连接还走旧线路）；后台并发、每个有超时，不拖住切换 */
    fun interruptGroupAsync(group: String) {
        scope.launch {
            try {
                val ids = withTimeoutOrNull(5000) { connections().conns.filter { group in it.chains }.map { it.id } } ?: return@launch
                ids.chunked(16).forEach { chunk ->
                    chunk.map { id -> async { withTimeoutOrNull(4000) { runCatching { closeConn(id) } } } }.awaitAll()
                }
            } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e }
        }
    }

    /** 测一个策略组的直接成员（HTTP 冷测，64 个一批）：成员名 → ms（0 = 失败） */
    suspend fun groupDelay(group: String, @Suppress("UNUSED_PARAMETER") url: String?): JSONObject {
        val g = pxOf(group) ?: return JSONObject()
        val gid = g.str("honkId") ?: return JSONObject()
        val mids = g.optJSONObject("memberIds") ?: return JSONObject()
        val idName = HashMap<String, String>()
        mids.keys().forEach { k -> idName[mids.optString(k)] = k }
        val res = probe(gid, idName.keys.toList())
        val out = JSONObject()
        res.forEach { (id, ms) -> idName[id]?.let { out.put(it, ms) } }
        return out
    }

    /** POST /probes（策略组目标，[members] 为成员 id），返回 member id → ms（0 = 失败） */
    private suspend fun probe(groupId: String, members: List<String>): Map<String, Int> {
        val out = HashMap<String, Int>()
        for (chunk in members.chunked(64)) {
            val body = JSONObject()
                .put("target", JSONObject().put("type", "group").put("group_id", groupId))
                .put("kind", "http")
                .put("transport", JSONArray().put("tcp"))
                .put("ip_version", "any")
                .put("warmth", "cold")
                .put("members", JSONArray().also { a -> chunk.forEach { a.put(it) } })
            val op = finish(mc("POST", "/api/v1/probes", body, 15_000), 120)
            opError(op, "测速失败")?.let { throw Exception(it) }
            val results = (op.optJSONObject("result") ?: op).optJSONArray("results").objects()
            for (r in results) {
                val ms = r.num("latency_ms")?.toInt()
                val v = if (r.optString("state") == "healthy" && ms != null) ms.coerceAtLeast(1) else 0
                val id = r.optString("member_id")
                val prev = out[id]
                if (prev == null || prev <= 0 || (v in 1 until prev)) out[id] = v
            }
        }
        return out
    }

    /** 单个节点测速：毫秒，失败抛异常 */
    suspend fun proxyDelay(name: String, @Suppress("UNUSED_PARAMETER") url: String?): Int {
        val id = pxOf(name)?.str("honkId") ?: throw Exception("找不到 $name")
        val body = JSONObject()
            .put("target", JSONObject().put("type", "node").put("node_id", id))
            .put("kind", "http").put("transport", JSONArray().put("tcp")).put("ip_version", "any").put("warmth", "cold")
        val op = finish(mc("POST", "/api/v1/probes", body, 15_000), 60)
        opError(op, "测速失败")?.let { throw Exception(it) }
        val r = (op.optJSONObject("result") ?: op).optJSONArray("results").objects().firstOrNull() ?: throw Exception("没有结果")
        val ms = r.num("latency_ms")?.toInt()
        if (r.optString("state") != "healthy" || ms == null) throw Exception(r.optJSONObject("error")?.str("message") ?: r.str("error") ?: "超时")
        return ms.coerceAtLeast(1)
    }

    /**
     * 测一批节点（按名字）：借它们所在的策略组成批测（每批 ≤64，避开 30 次/分钟的限制），
     * 不在任何组里的节点再单个测。返回 名字 → ms（0 = 失败）。
     */
    suspend fun probeNodes(names: Collection<String>): Map<String, Int> {
        val want = names.toMutableSet()
        val out = HashMap<String, Int>()
        val px = cached("proxies")?.optJSONObject("proxies") ?: return out
        for (gName in px.keys().asSequence().toList()) {
            if (want.isEmpty()) break
            if (gName == "GLOBAL") continue
            val g = px.optJSONObject(gName) ?: continue
            val gid = g.str("honkId") ?: continue
            val mids = g.optJSONObject("memberIds") ?: continue
            val idName = HashMap<String, String>()
            mids.keys().forEach { k -> if (k in want) idName[mids.optString(k)] = k }
            if (idName.isEmpty()) continue
            try {
                probe(gid, idName.keys.toList()).forEach { (id, ms) -> idName[id]?.let { n -> out[n] = ms; want.remove(n) } }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
            }
        }
        for (n in want.take(10)) {
            out[n] = try { proxyDelay(n, null) } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; 0 }
        }
        return out
    }

    // ------------------------------------------------------------ connections

    private fun splitHostPort(s: String?): Pair<String, String> {
        if (s.isNullOrEmpty()) return "" to ""
        val colon = s.lastIndexOf(':')
        if (colon <= 0) return s to ""
        return s.substring(0, colon).removePrefix("[").removeSuffix("]") to s.substring(colon + 1)
    }

    suspend fun connections(): ConnSnapshot {
        val j = mc("GET", "/api/v1/connections?limit=1000&detail=full", null, 4000) as? JSONObject ?: JSONObject()
        val rt = try { mc("GET", "/api/v1/runtime", null, 4000) as? JSONObject } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; null }
        // 内嵌引擎不跑流量采样，runtime 里的 bytes 为空：改读 gander-tund 提供的 TUN 计数
        val bytes = rt?.optJSONObject("traffic")?.optJSONObject("bytes")?.takeIf { it.num("download") != null }
            ?: try { mc("GET", "/api/v1/x-gander/traffic", null, 4000) as? JSONObject } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; null }
        val names = nodeNames
        val gnames = groupNames
        val px = cached("proxies")?.optJSONObject("proxies")
        fun label(n: String): String = when (px?.optJSONObject(n)?.optString("type")) {
            "Direct" -> "DIRECT"
            "Reject" -> "REJECT"
            else -> n
        }
        fun rows(key: String, net: String): List<Conn> = j.optJSONArray(key).objects().map { c ->
            val (dh, dp) = splitHostPort(c.str("dst"))
            val (sh, sp) = splitHostPort(c.str("src"))
            val chainIds = c.optJSONArray("chain").strings()
            val outbound = c.str("outbound") ?: ""
            val chain = if (chainIds.isNotEmpty()) {
                chainIds.map { id -> label(gnames[id] ?: names[id] ?: id) }.reversed()
            } else {
                listOf(
                    when (outbound.lowercase()) {
                        "direct" -> "DIRECT"
                        "block", "reject", "must_block" -> "REJECT"
                        else -> outbound.ifEmpty { "?" }
                    },
                )
            }
            Conn(
                id = c.optString("id"),
                upload = c.num("upload_bytes") ?: 0,
                download = c.num("download_bytes") ?: 0,
                start = c.str("started_at") ?: "",
                chains = chain,
                rule = c.str("rule_expression") ?: "",
                rulePayload = "",
                host = c.str("domain") ?: "",
                sniffHost = "",
                dstIp = dh,
                dstPort = dp,
                srcIp = sh,
                srcPort = sp,
                type = "TUN",
                network = net,
                process = c.str("pname") ?: "",
                processPath = "",
                uid = c.num("owner_uid")?.toString() ?: "",
            )
        }
        val list = (rows("tcp", "tcp") + rows("udp", "udp")).sortedByDescending { it.start }
        return ConnSnapshot(bytes.num("download") ?: 0, bytes.num("upload") ?: 0, 0, list)
    }

    suspend fun closeConn(id: String) = mc("DELETE", "/api/v1/connections/${enc(id)}")
    suspend fun closeAll() = mc("DELETE", "/api/v1/connections?all=true", null, 15_000)
    suspend fun setRunMode(m: String) = mc("PUT", "/api/v1/x-honk/runtime/mode", JSONObject().put("mode", m))

    /** 立即更新一个订阅（按界面上的名字找 provider id），失败抛异常 */
    suspend fun updateProvider(name: String) {
        val id = cached("providers")?.optJSONObject("providers")?.optJSONObject(name)?.str("honkId") ?: throw Exception("找不到订阅 $name")
        val op = finish(mc("POST", "/api/v1/providers/${enc(id)}/refresh", null, 15_000), 120)
        opError(op, "更新失败")?.let { throw Exception(it) }
    }

    /** 更新 geoip / geosite（honk 的 geodata 下载、校验、启用） */
    suspend fun updateGeodata(): String? {
        val op = finish(mc("POST", "/api/v1/geodata/update", null, 15_000), 180)
        return opError(op, "更新失败")
    }

    /** 引擎进程 RSS（字节） */
    suspend fun memory(): Long? = try {
        (mc("GET", "/api/v1/runtime/memory", null, 2500) as? JSONObject)?.optJSONObject("process").num("rss_bytes")
    } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; null }

    /** 引擎版本（GET /api/v1/version），也用来判断 API 是否可达 */
    suspend fun version(): String? = try {
        (mc("GET", "/api/v1/version", null, 2500) as? JSONObject)?.optJSONObject("engine")?.str("version")?.also { engineVersion = it }
    } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; null }

    private val seenLogIds = LinkedHashSet<String>()

    /** 引擎日志：读 /api/v1/logs（SSE）[ms] 毫秒，返回其中新出现的记录（"HH:mm:ss LEVEL target: message"） */
    suspend fun engineLogs(level: String = "info", ms: Long = 2500): List<String> = withContext(Dispatchers.IO) {
        val c = ctlInfo()
        val lines = CtlProxy.streamLines(c.raw, "/api/v1/logs?level=$level", c.secret, ms)
        val out = ArrayList<String>()
        var id: String? = null
        for (ln in lines) {
            when {
                ln.startsWith("id:") -> id = ln.substringAfter(':').trim()
                ln.startsWith("data:") -> {
                    val o = try { JSONObject(ln.substringAfter(':').trim()) } catch (_: Exception) { null }
                    val key = id ?: (o?.optString("ts") + o?.optString("message"))
                    id = null
                    if (o == null || !o.has("message")) continue
                    synchronized(seenLogIds) {
                        if (!seenLogIds.add(key)) return@synchronized
                        while (seenLogIds.size > 3000) seenLogIds.remove(seenLogIds.first())
                        val ts = o.optString("ts")
                        val hms = Regex("T(\\d\\d:\\d\\d:\\d\\d)").find(ts)?.groupValues?.get(1) ?: ts
                        val f = o.optJSONObject("fields")?.let { fs -> fs.keys().asSequence().joinToString(" ") { k -> "$k=" + fs.opt(k) } } ?: ""
                        out += DiagText.redact("$hms " + o.optString("level").uppercase() + " " + o.optString("target") + ": " + o.optString("message") + (if (f.isNotEmpty()) "  $f" else ""))
                    }
                }
            }
        }
        out
    }
}

// ---- 解析 JSON ----

/** 取输出里第一个 {...} 或 [...]（容忍前后多余文字） */
fun parseJson(out: String?): Any? {
    if (out.isNullOrBlank()) return null
    val s = out.trim()
    val a = s.indexOfFirst { it == '{' || it == '[' }
    val b = s.indexOfLast { it == '}' || it == ']' }
    if (a < 0 || b < a) return null
    val sub = s.substring(a, b + 1)
    return try {
        if (sub[0] == '{') JSONObject(sub) else JSONArray(sub)
    } catch (_: Exception) { null }
}

fun parseObj(out: String?): JSONObject? = parseJson(out) as? JSONObject
fun parseArr(out: String?): JSONArray? = parseJson(out) as? JSONArray

fun JSONObject.strMap(): Map<String, String> = buildMap { keys().forEach { k -> put(k, optString(k)) } }
fun JSONArray?.strings(): List<String> = if (this == null) emptyList() else (0 until length()).map { optString(it) }
fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

/** gander.sh status --json（+ settings.conf 的 API / SECRET、API 读到的引擎版本） */
data class CoreStatus(
    val running: Boolean = false,
    val state: String = "unknown",
    val mode: String = "",
    val uptime: Long = 0,
    val pid: Int = 0,
    val version: String = "",
    /** KB */
    val rss: Long = 0,
    val controller: String = "",
    val secret: String = "",
    val lastError: String = "",
    /** true / false / null（尚未校验） */
    val configValid: Boolean? = null,
    /** 本地取到这份状态的时间，用来在两次读取之间本地累加运行时长 */
    val at: Long = System.currentTimeMillis(),
) {
    companion object {
        fun from(o: JSONObject?): CoreStatus {
            if (o == null) return CoreStatus()
            return CoreStatus(
                running = o.optBoolean("running", false),
                state = o.optString("state", "unknown"),
                mode = o.optString("mode", ""),
                uptime = o.optLong("uptime", 0),
                pid = o.optInt("pid", 0),
                version = o.optString("version", ""),
                rss = o.optLong("rss", 0),
                controller = o.optString("controller", ""),
                secret = o.optString("secret", ""),
                lastError = o.optString("last_error", ""),
                configValid = if (o.has("config_valid") && !o.isNull("config_valid")) o.optBoolean("config_valid") else null,
            )
        }
    }
}

/** 代理方式页：settings.conf + 状态 + 名单里的应用数 */
data class ModePage(
    val settings: Map<String, String> = emptyMap(),
    val core: CoreStatus = CoreStatus(),
    val appsCount: Int = 0,
    val applyError: String? = null,
) {
    fun toJson(): JSONObject = JSONObject().put("settings", JSONObject(settings)).put("apps_count", appsCount)
        .put("core", JSONObject().put("running", core.running).put("pid", core.pid))

    companion object {
        fun from(o: JSONObject?): ModePage? {
            if (o == null || !o.has("settings")) return null
            return ModePage(
                settings = o.optJSONObject("settings")?.strMap() ?: emptyMap(),
                core = CoreStatus.from(o.optJSONObject("core")),
                appsCount = o.optInt("apps_count", 0),
            )
        }
    }
}

/** 一次延迟记录（delay=0 表示超时） */
data class Delay(val ms: Int, val time: String)

private fun lastOf(hist: JSONArray?): Delay? {
    if (hist == null || hist.length() == 0) return null
    val x = hist.optJSONObject(hist.length() - 1) ?: return null
    return Delay(x.optInt("delay", 0), x.optString("time", ""))
}

/** proxies 里的一项：节点或策略组 */
data class Px(
    val name: String,
    val type: String,
    val now: String?,
    val all: List<String>,
    val testUrl: String?,
    val hidden: Boolean,
    val icon: String?,
    val history: Delay?,
    val extra: Map<String, Delay?>,
    /** 可以手动选择（honk：can_select，或自动组的 can_override 临时指定） */
    val selectable: Boolean = false,
) {
    val isGroup get() = type in GROUP_TYPES

    companion object {
        val GROUP_TYPES = setOf("Selector", "URLTest", "Fallback", "LoadBalance", "Relay", "Score")
        fun from(name: String, o: JSONObject): Px {
            val ex = o.optJSONObject("extra")
            val extra = buildMap<String, Delay?> { ex?.keys()?.forEach { u -> put(u, lastOf(ex.optJSONObject(u)?.optJSONArray("history"))) } }
            return Px(
                name = o.optString("name", name).ifEmpty { name },
                type = o.optString("type", ""),
                now = o.str("now")?.takeIf { it.isNotEmpty() },
                all = o.optJSONArray("all").strings(),
                testUrl = o.str("testUrl")?.takeIf { it.isNotEmpty() },
                hidden = o.optBoolean("hidden", false),
                icon = o.str("icon")?.takeIf { it.isNotEmpty() },
                history = lastOf(o.optJSONArray("history")),
                extra = extra,
                selectable = o.optBoolean("selectable", o.optString("type") == "Selector"),
            )
        }

        fun mapFrom(j: JSONObject?): Map<String, Px> {
            val p = j?.optJSONObject("proxies") ?: return emptyMap()
            val m = LinkedHashMap<String, Px>()
            p.keys().forEach { k -> p.optJSONObject(k)?.let { m[k] = from(k, it) } }
            return m
        }
    }
}

data class SubInfo(val upload: Long, val download: Long, val total: Long, val expire: Long)

/** 订阅管理里的一项（一份完整配置的链接） */
data class Hosted(
    val id: String,
    val url: String,
    val name: String,
    /** 小时；0 = 只手动更新 */
    val interval: Int,
    /** 服务器 profile-update-interval 建议的小时数，0 = 没有 */
    val intervalHint: Int,
    val lastOk: Long,
    val lastTry: Long,
    val lastStatus: String,
    val lastMsg: String,
    val upload: Long,
    val download: Long,
    val total: Long,
    val expire: Long,
    /** 正在使用（它的内容就是当前配置） */
    val active: Boolean,
) {
    companion object {
        fun of(r: HostedRec, active: Boolean) = Hosted(
            r.id, r.url, r.name, r.interval, r.intervalHint, r.lastOk, r.lastTry, r.lastStatus, r.lastMsg,
            r.upload, r.download, r.total, r.expire, active,
        )
    }
}

/** 订阅（honk provider）：dae 配置 subscription { } 里的一项，或 inline（配置里直接写的节点） */
data class Provider(
    val name: String,
    val vehicleType: String,
    val updatedAt: String?,
    val sub: SubInfo?,
    val proxies: List<Px>,
    val id: String = "",
    val url: String? = null,
    val error: String? = null,
) {
    companion object {
        fun listFrom(j: JSONObject?): List<Provider> {
            val pv = j?.optJSONObject("providers") ?: return emptyList()
            return pv.keys().asSequence().mapNotNull { k ->
                val x = pv.optJSONObject(k) ?: return@mapNotNull null
                val si = x.optJSONObject("subscriptionInfo")
                Provider(
                    name = k,
                    vehicleType = x.optString("vehicleType", ""),
                    updatedAt = x.str("updatedAt"),
                    sub = si?.let { SubInfo(it.optLong("Upload"), it.optLong("Download"), it.optLong("Total"), it.optLong("Expire")) },
                    proxies = x.optJSONArray("proxies").objects().map { Px.from(it.optString("name"), it) },
                    id = x.optString("honkId"),
                    url = x.str("url"),
                    error = x.str("error"),
                )
            }.toList()
        }
    }
}

/** 一条连接（honk connections 转成的形状） */
data class Conn(
    val id: String,
    val upload: Long,
    val download: Long,
    val start: String,
    /** 出口在前：叶子节点 … 策略组 */
    val chains: List<String>,
    val rule: String,
    val rulePayload: String,
    val host: String,
    val sniffHost: String,
    val dstIp: String,
    val dstPort: String,
    val srcIp: String,
    val srcPort: String,
    val type: String,
    val network: String,
    val process: String,
    val processPath: String,
    val uid: String,
) {
    /** proxy / direct / reject（按链路第一个出口） */
    val kind: String
        get() {
            val out = chains.firstOrNull() ?: ""
            return when {
                out.startsWith("REJECT") -> "reject"
                out == "DIRECT" -> "direct"
                else -> "proxy"
            }
        }
    val hostText get() = host.ifEmpty { sniffHost }.ifEmpty { dstIp.ifEmpty { "?" } + if (dstPort.isNotEmpty()) ":$dstPort" else "" }
    val procText
        get() = when {
            process.isNotEmpty() -> process
            processPath.isNotEmpty() -> processPath.substringAfterLast('/')
            uid.isNotEmpty() -> "uid $uid"
            else -> ""
        }
    val ruleText get() = if (rule.isEmpty()) "" else rule + if (rulePayload.isNotEmpty()) ",$rulePayload" else ""
}

data class ConnSnapshot(val downTotal: Long, val upTotal: Long, val memory: Long, val conns: List<Conn>)

/** smart.sh status --json */
data class SmartStatus(
    val net: String? = null,
    val ssid: String? = null,
    val inList: Boolean = false,
    val would: String? = null,
    val reason: String? = null,
    val daemon: Boolean? = null,
    val paused: Boolean = false,
) {
    companion object {
        fun from(o: JSONObject?): SmartStatus = if (o == null) SmartStatus() else SmartStatus(
            net = o.str("net")?.takeIf { it.isNotEmpty() },
            ssid = o.str("ssid")?.takeIf { it.isNotEmpty() },
            inList = o.optBoolean("in_list", false),
            would = o.str("would"),
            reason = o.str("reason")?.takeIf { it.isNotEmpty() },
            daemon = if (o.has("daemon") && !o.isNull("daemon")) o.optBoolean("daemon") else null,
            paused = o.optBoolean("paused", false),
        )
    }
}

data class Backup(val id: String, val size: Long, val time: String)
data class SelfTestItem(val k: String, val v: String, val lv: String)
data class AppPkg(val pkg: String, var sel: Boolean)
data class LogChunk(val offset: Long, val lines: List<String>)
