package dev.gander.app

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/*
 * honk 侧的底层（来自 Honk Box）：
 *  - Su：模块控制脚本 gander.sh 与 settings.conf，一次一个 su 进程（配置应用 / 诊断等阻塞流程用，界面读取走 Backend.kt 的 Root）；
 *  - HonkApi：gander-tund 的原生 API（/api/v1/...）阻塞客户端，配置校验 / 热导入 / 诊断用。
 */

/** Root side: the module's control script and its settings file, all through `su`. Blocking: call on Dispatchers.IO. */
object Su {
    const val MOD = "/data/adb/modules/gander"

    /** Where Magisk / KernelSU / APatch stage a module installed from the app until the next reboot. */
    const val MOD_UPDATE = "/data/adb/modules_update/gander"
    const val SH = "$MOD/scripts/gander.sh"
    const val DIR = "/data/adb/gander"
    const val SETTINGS = "$DIR/settings.conf"
    const val LOG = "$DIR/run/gander.log"

    /** honk engine's own log (global.log_file under data_dir); [engineLog] falls back to the newest *.log there. */
    const val ENGINE_LOG = "$DIR/data/logs/honk.log"

    /** service.sh skips the boot start while this file exists. */
    const val NO_AUTOSTART = "$DIR/no_autostart"

    /** sha256 of the config.dae the engine runs (written by the app after a hot apply, by gander-tund after a re-import). */
    const val APPLIED = "$DIR/applied.sha"

    /** Why gander-tund could not import a changed config.dae (it rolled back to the stored config). */
    const val RESEED_ERR = "$DIR/reseed.err"

    class Out(val code: Int, val text: String)

    /** Runs [script] in a root shell fed through su's stdin; code -1 when su is missing, -2 on timeout. [onLine] streams output. */
    fun sh(script: String, timeoutSec: Long = 30, onLine: ((String) -> Unit)? = null): Out = try {
        val p = ProcessBuilder("su").redirectErrorStream(true).start()
        val buf = StringBuffer()
        val reader = Thread {
            try {
                p.inputStream.bufferedReader().forEachLine { line ->
                    buf.append(line).append('\n')
                    onLine?.invoke(line)
                }
            } catch (e: Exception) {
            }
        }
        reader.start()
        p.outputStream.bufferedWriter().use {
            it.write(script)
            it.write("\nexit\n")
        }
        val done = p.waitFor(timeoutSec, TimeUnit.SECONDS)
        if (!done) p.destroy()
        reader.join(1500)
        Out(if (done) p.exitValue() else -2, buf.toString().trim())
    } catch (e: Exception) {
        Out(-1, e.message ?: "su failed")
    }

    fun hasRoot(): Boolean = sh("id -u", 15).let { it.code == 0 && it.text.lines().lastOrNull()?.trim() == "0" }

    /** One root call for everything the status line needs. */
    fun status(): Status {
        val out = sh(
            """
            if [ ! -f $SH ]; then
              echo NOMOD
            else
              sh $SH status >/dev/null 2>&1 && echo RUN || echo STOP
            fi
            [ -f $NO_AUTOSTART ] && echo NOAUTO
            echo ---SETTINGS---
            cat $SETTINGS 2>/dev/null
            echo ---PROP---
            cat $MOD/module.prop 2>/dev/null
            echo ---UPD---
            cat $MOD_UPDATE/module.prop 2>/dev/null
            echo ---SHA---
            sha256sum $DIR/config.dae 2>/dev/null | cut -d' ' -f1
            echo ---APPLIED---
            cat $APPLIED 2>/dev/null
            true
            """.trimIndent(),
        )
        if (out.code != 0 || out.text.contains("Permission denied") && !out.text.contains("---SETTINGS---")) {
            return Status(RootState.NoRoot)
        }
        val head = out.text.substringBefore("---SETTINGS---")
        val settings = out.text.substringAfter("---SETTINGS---", "").substringBefore("---PROP---").trim()
        val prop = out.text.substringAfter("---PROP---", "").substringBefore("---UPD---")
        val upd = out.text.substringAfter("---UPD---", "").substringBefore("---SHA---")
        val sha = out.text.substringAfter("---SHA---", "").substringBefore("---APPLIED---").trim().ifEmpty { null }
        val applied = out.text.substringAfter("---APPLIED---", "").trim().ifEmpty { null }
        val state = when {
            "NOMOD" in head -> RootState.NoModule
            "RUN" in head -> RootState.Running
            else -> RootState.Stopped
        }
        val version = if (state == RootState.NoModule) null else propValue(prop, "version")
        val code = if (state == RootState.NoModule) null else propValue(prop, "versionCode")?.toIntOrNull()
        return Status(
            state,
            Settings(settings),
            autostart = "NOAUTO" !in head,
            moduleVersion = version,
            moduleCode = code,
            pendingVersion = propValue(upd, "version"),
            pendingCode = propValue(upd, "versionCode")?.toIntOrNull(),
            configSha = sha,
            appliedSha = applied,
        )
    }

    /** Records config.dae as what the engine runs (after the API took it). */
    fun markApplied(): Out = sh("sha256sum $DIR/config.dae | cut -d' ' -f1 > $APPLIED.tmp && chmod 600 $APPLIED.tmp && mv -f $APPLIED.tmp $APPLIED && rm -f $RESEED_ERR")

    /** gander-tund's last re-import error, or null. */
    fun reseedError(): String? = sh("[ -f $RESEED_ERR ] && cat $RESEED_ERR", 15).let { if (it.code == 0) it.text.trim().ifEmpty { null } else null }

    fun control(cmd: String): Out = sh("sh $SH $cmd", 60)

    fun writeSettings(text: String): Out {
        val body = if (text.endsWith("\n")) text else text + "\n"
        return sh("cat > $SETTINGS.tmp <<'GANDER_EOF'\n${body}GANDER_EOF\nchmod 600 $SETTINGS.tmp && mv -f $SETTINGS.tmp $SETTINGS")
    }

    fun setAutostart(on: Boolean): Out = sh(if (on) "rm -f $NO_AUTOSTART" else "touch $NO_AUTOSTART")

    fun log(lines: Int = 300): String = sh("tail -n $lines $LOG 2>&1").text

    /** Last [lines] of the engine log; first line names the file read. */
    fun engineLog(lines: Int = 300): String = sh(
        """
        f=$ENGINE_LOG
        [ -f "${'$'}f" ] || f=${'$'}(ls -t $DIR/data/logs/*.log $DIR/data/*.log $DIR/data/log/*.log 2>/dev/null | head -n 1)
        if [ -n "${'$'}f" ] && [ -f "${'$'}f" ]; then echo "== ${'$'}f"; tail -n $lines "${'$'}f"; else echo "（没有找到引擎日志：$ENGINE_LOG 不存在）"; fi
        """.trimIndent(),
    ).text
}

enum class RootState { Unknown, NoRoot, NoModule, Running, Stopped }

class Status(
    val state: RootState,
    val settings: Settings = Settings(""),
    val autostart: Boolean = true,
    val moduleVersion: String? = null,
    val moduleCode: Int? = null,
    /** A module staged in modules_update (installed, waiting for a reboot). */
    val pendingVersion: String? = null,
    val pendingCode: Int? = null,
    /** sha256 of /data/adb/gander/config.dae, and of the config the engine last took (applied.sha). */
    val configSha: String? = null,
    val appliedSha: String? = null,
) {
    /** config.dae holds changes the engine has not taken yet. */
    val configPending get() = ConfigApply.pending(configSha, appliedSha)
}

/** `key=value` from a module.prop text. */
fun propValue(prop: String, key: String): String? =
    prop.lines().firstOrNull { it.trim().startsWith("$key=") }?.substringAfter('=')?.trim()?.ifEmpty { null }

/** settings.conf: shell `KEY=VALUE` lines. [with] rewrites only the changed keys and keeps comments and order. */
class Settings(val raw: String) {
    val map: Map<String, String> = raw.lines().mapNotNull { line ->
        val t = line.trim()
        if (t.startsWith("#") || !t.contains('=')) return@mapNotNull null
        val key = t.substringBefore('=').trim()
        if (!key.matches(Regex("[A-Z0-9_]+"))) return@mapNotNull null
        key to t.substringAfter('=').trim().removeSurrounding("\"").removeSurrounding("'")
    }.toMap()

    operator fun get(key: String): String = map[key] ?: ""

    val loaded get() = map.isNotEmpty()
    val appMode get() = this["APP_MODE"].ifEmpty { "off" }
    val appList get() = this["APP_LIST"].split(Regex("\\s+")).filter { it.isNotBlank() }

    /** API address the app connects to: a wildcard listen address is reached on loopback. */
    val apiAddress: String
        get() {
            val a = this["API"].ifEmpty { "127.0.0.1:9090" }
            if (a == "off") return "127.0.0.1:9090"
            return a.replace("0.0.0.0", "127.0.0.1").replace("[::]", "127.0.0.1")
        }

    fun with(changes: Map<String, String>): String {
        val pending = changes.toMutableMap()
        val lines = raw.lines().map { line ->
            val key = line.trim().substringBefore('=').trim()
            val v = pending.remove(key)
            if (v != null && !line.trim().startsWith("#") && line.contains('=')) "$key=\"$v\"" else line
        }.toMutableList()
        pending.forEach { (k, v) -> lines += "$k=\"$v\"" }
        return lines.joinToString("\n")
    }
}

class HttpError(val code: Int, val body: String) : Exception("HTTP $code ${body.take(200)}")

/** honk's native API (`/api/v1/...`) served by gander-tund. Blocking: call on Dispatchers.IO. */
class HonkApi {
    @Volatile var base = "127.0.0.1:9090"

    @Volatile var secret = ""

    fun call(method: String, path: String, body: String? = null, readTimeout: Int = 5000, headers: Map<String, String> = emptyMap()): String {
        val c = URL("http://$base$path").openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = 1500
            c.readTimeout = readTimeout
            c.setRequestProperty("Accept", "application/json")
            headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
            if (secret.isNotEmpty()) c.setRequestProperty("Authorization", "Bearer $secret")
            if (body != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(body.toByteArray()) }
            }
            val code = c.responseCode
            val stream = if (code >= 400) c.errorStream else c.inputStream
            val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
            if (code !in 200..299) throw HttpError(code, text)
            return text
        } finally {
            c.disconnect()
        }
    }

    fun obj(path: String): JSONObject = JSONObject(call("GET", path))

    /** Polls an accepted operation (`{operation_id, href}`) until it ends; returns the operation or the body itself. */
    fun finish(body: String, maxSeconds: Int = 90): JSONObject {
        val json = if (body.isBlank()) JSONObject() else JSONObject(body)
        if (!json.has("operation_id")) return json
        val href = json.getString("href")
        repeat(maxSeconds) {
            Thread.sleep(1000)
            val op = obj(href)
            when (op.optString("status")) {
                "succeeded", "failed" -> return op
            }
        }
        throw IllegalStateException("操作超时")
    }

    // ---- runtime ----

    fun version(): String? = obj("/api/v1/version").optJSONObject("engine")?.str("version")

    // ---- catalog ----

    fun nodes(): Map<String, NodeInfo> {
        val out = LinkedHashMap<String, NodeInfo>()
        var cursor: String? = null
        do {
            val path = "/api/v1/nodes" + (cursor?.let { "?cursor=" + URLEncoder.encode(it, "UTF-8") } ?: "")
            val page = obj(path)
            val arr = page.optJSONArray("nodes") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val n = arr.getJSONObject(i)
                out[n.getString("id")] = NodeInfo(
                    id = n.getString("id"),
                    name = n.getString("name"),
                    protocol = protocolName(n.str("protocol"), n.str("stream_transport")),
                    builtin = n.str("provider_id") == null && n.str("protocol") == null,
                    latency = bestLatency(n.optJSONArray("health")),
                )
            }
            cursor = page.str("next_cursor")
        } while (cursor != null)
        return out
    }

    fun groups(): List<GroupInfo> {
        val list = JSONArray(call("GET", "/api/v1/groups"))
        return (0 until list.length()).map { i -> group(list.getJSONObject(i).getString("id")) }
    }

    private fun group(id: String): GroupInfo {
        val g = obj("/api/v1/groups/$id")
        val runtime = g.optJSONObject("runtime")
        val sel = runtime?.optJSONObject("selection")?.let { it.optJSONObject("tcp") ?: it.optJSONObject("udp") }
        val health = runtime?.optJSONArray("health") ?: JSONArray()
        val members = g.optJSONArray("members") ?: JSONArray()
        val caps = g.optJSONObject("capabilities")
        return GroupInfo(
            id = g.getString("id"),
            name = g.getString("name"),
            policy = g.optJSONObject("policy")?.str("kind") ?: "selector",
            canSelect = caps?.optBoolean("can_select") == true || caps?.optBoolean("can_override") == true,
            selected = sel?.str("member_id"),
            leaf = sel?.str("resolved_leaf_node_id"),
            members = (0 until members.length()).map { i ->
                val m = members.getJSONObject(i)
                val mid = m.getString("id")
                val rows = JSONArray()
                for (j in 0 until health.length()) {
                    val h = health.getJSONObject(j)
                    if (h.optString("member_id") == mid) rows.put(h)
                }
                Member(mid, m.getString("name"), m.optString("kind") == "group", bestLatency(rows))
            },
        )
    }

    /** A single-hop node's share link (holds credentials: parse the endpoint, never show it). */
    fun shareLink(nodeId: String): String = obj("/api/v1/x-honk/nodes/" + URLEncoder.encode(nodeId, "UTF-8") + "/share-link").getString("link")

}

// ---- honk catalog models (诊断用) ----

data class NodeInfo(val id: String, val name: String, val protocol: String, val builtin: Boolean, val latency: Int?)

/** [latency]: ms, -1 for failed, null for never measured. */
data class Member(val id: String, val name: String, val isGroup: Boolean, val latency: Int?)

data class GroupInfo(
    val id: String,
    val name: String,
    val policy: String,
    val canSelect: Boolean,
    val selected: String?,
    val leaf: String?,
    val members: List<Member>,
)

// ---- JSON helpers: honk sends 64-bit counters as decimal strings, sometimes numbers ----

fun JSONObject?.str(key: String): String? = if (this == null || !has(key) || isNull(key)) null else optString(key)

fun JSONObject?.num(key: String): Long? {
    if (this == null || !has(key) || isNull(key)) return null
    return when (val v = opt(key)) {
        is Number -> v.toLong()
        is String -> v.toBigDecimalOrNull()?.toLong()
        else -> null
    }
}

fun epochMs(text: String): Long? = runCatching { java.time.OffsetDateTime.parse(text).toInstant().toEpochMilli() }.getOrNull()
    ?: runCatching { java.time.Instant.parse(text).toEpochMilli() }.getOrNull()

/** The latest usable latency among honk health rows: TCP end-to-end first; -1 when only failures are known. */
fun bestLatency(rows: JSONArray?): Int? {
    if (rows == null || rows.length() == 0) return null
    var best: Pair<Int, Long>? = null
    var failed = false
    for (i in 0 until rows.length()) {
        val h = rows.getJSONObject(i)
        val ms = h.num("latency_ms")
        val measurement = h.optString("measurement")
        if (h.optString("state") == "healthy" && ms != null) {
            val rank = (if (h.optString("transport") == "tcp") 2 else 0) + (if (measurement != "tcp_connect" && measurement != "dns_round_trip") 1 else 0)
            val t = h.str("observed_at")?.let(::epochMs) ?: 0
            val score = rank.toLong() * 10_000_000_000_000L + t
            if (best == null || score > best.second) best = ms.toInt() to score
        } else if (h.optString("state") == "unavailable") {
            failed = true
        }
    }
    return best?.first ?: if (failed) -1 else null
}

fun protocolName(p: String?, transport: String?): String {
    val base = when (p?.lowercase()) {
        null -> return "内置"
        "anytls" -> "AnyTLS"
        "hysteria2", "hy2" -> "Hysteria2"
        "trojan" -> "Trojan"
        "vless" -> "VLESS"
        "vmess" -> "VMess"
        "shadowsocks", "ss" -> "Shadowsocks"
        "shadowsocksr", "ssr" -> "ShadowsocksR"
        "tuic" -> "TUIC"
        "wireguard", "wg" -> "WireGuard"
        "socks5", "socks" -> "SOCKS5"
        "http", "https" -> p.uppercase()
        "juicity" -> "Juicity"
        "naive", "naiveproxy" -> "Naive"
        else -> p.replaceFirstChar { it.uppercase() }
    }
    val t = transport?.takeIf { it.isNotBlank() && it != "tcp" }
    return if (t == null) base else "$base ${t.replaceFirstChar { it.uppercase() }}"
}
