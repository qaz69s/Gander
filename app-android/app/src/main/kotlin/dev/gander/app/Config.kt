package dev.gander.app

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * Config files on disk, read and written through `su` as base64 so every byte survives the shell. Blocking.
 * [SOURCE] is the user's file exactly as pulled / imported / edited; [PATH] (config.dae, what gander-tund runs)
 * is generated from it by [ConfigOverride].
 */
object ConfigFile {
    const val PATH = "${Su.DIR}/config.dae"
    const val BAK = "$PATH.bak"
    const val SOURCE = "${Su.DIR}/config.source.dae"
    const val SOURCE_BAK = "$SOURCE.bak"
    const val SUB_CONF = "${Su.DIR}/config_sub.conf"

    /** Whole file, or null when missing or unreadable. */
    fun read(path: String = PATH): String? {
        val out = Su.sh("if [ -f '$path' ]; then echo HONK_OK; base64 '$path'; else echo HONK_MISSING; fi", 30)
        if (out.code != 0 || !out.text.startsWith("HONK_OK")) return null
        val b64 = out.text.removePrefix("HONK_OK")
        return runCatching { String(Base64.getMimeDecoder().decode(b64), Charsets.UTF_8) }.getOrNull()
    }

    /** The user's file; before the first save under 0.3 (migration) that is the current config.dae. */
    fun readSource(): String? = read(SOURCE) ?: read(PATH)

    /** The previous source: config.source.dae.bak, else (older installs) config.dae.bak. */
    fun readBackup(): String? = read(SOURCE_BAK) ?: read(BAK)

    fun hasBackup(): Boolean = Su.sh("[ -f '$SOURCE_BAK' ] || [ -f '$BAK' ] && echo YES", 15).text.contains("YES")

    /** Atomically replaces [path] with [text]; with [backup], the old file is copied to `.bak` first. */
    fun write(text: String, path: String = PATH, backup: Boolean = true): Su.Out {
        val b64 = Base64.getMimeEncoder(76, "\n".toByteArray()).encodeToString(text.toByteArray(Charsets.UTF_8))
        val bak = if (backup) "[ -f '$path' ] && cp -p '$path' '$path.bak'\n" else ""
        return Su.sh(
            "mkdir -p '${Su.DIR}'\n" + bak +
                "base64 -d > '$path.tmp' <<'HONK_B64'\n$b64\nHONK_B64\n" +
                "[ -s '$path.tmp' ] || [ ${text.length} -eq 0 ] || { echo '写入失败'; exit 3; }\n" +
                "chmod 600 '$path.tmp' && mv -f '$path.tmp' '$path'",
            60,
        )
    }
}

// ---- subscription { } block ----

data class SubEntry(val name: String, val url: String)

/** Where the `subscription { }` block sits in a config, and what it holds. */
class SubBlock(val start: Int, val end: Int, val entries: List<SubEntry>) {
    val placeholderOnly get() = entries.isNotEmpty() && entries.all { "example.com" in it.url }
}

object DaeSubs {
    private val entryRe = Regex("""^\s*(?:([A-Za-z0-9_.\-]+)\s*:\s*)?(['"])(.*?)\2""")

    /** Finds the top-level `subscription { ... }` block: [start, end) covers the keyword line through the closing brace. */
    fun find(text: String): SubBlock? {
        var i = 0
        var depth = 0
        val n = text.length
        var lineStart = 0
        while (i < n) {
            val c = text[i]
            when {
                c == '#' -> { while (i < n && text[i] != '\n') i++; continue }
                c == '\'' || c == '"' -> { i++; while (i < n && text[i] != c && text[i] != '\n') i++ }
                c == '\n' -> lineStart = i + 1
                c == '{' -> depth++
                c == '}' -> depth = (depth - 1).coerceAtLeast(0)
                depth == 0 && text.startsWith("subscription", i) && (i == 0 || !text[i - 1].isLetterOrDigit() && text[i - 1] != '_') -> {
                    var j = i + "subscription".length
                    while (j < n && (text[j] == ' ' || text[j] == '\t')) j++
                    if (j < n && text[j] == '{') {
                        val close = closing(text, j) ?: return null
                        val body = text.substring(j + 1, close)
                        return SubBlock(lineStart, close + 1, parseBody(body))
                    }
                }
            }
            i++
        }
        return null
    }

    private fun closing(text: String, open: Int): Int? {
        var depth = 0
        var i = open
        while (i < text.length) {
            val c = text[i]
            when (c) {
                '#' -> { while (i < text.length && text[i] != '\n') i++; continue }
                '\'', '"' -> { i++; while (i < text.length && text[i] != c && text[i] != '\n') i++ }
                '{' -> depth++
                '}' -> { depth--; if (depth == 0) return i }
            }
            i++
        }
        return null
    }

    private fun parseBody(body: String): List<SubEntry> = body.lines().mapNotNull { line ->
        val t = line.trim()
        if (t.isEmpty() || t.startsWith("#")) return@mapNotNull null
        val m = entryRe.find(t) ?: return@mapNotNull null
        SubEntry(m.groupValues[1], m.groupValues[3])
    }

    fun entries(text: String): List<SubEntry> = find(text)?.entries ?: emptyList()
}

// ---- validation through the native API ----

data class ConfigIssue(val level: String, val line: Int?, val message: String)

class ValidationResult(val valid: Boolean, val issues: List<ConfigIssue>)

/** `POST /api/v1/config/validate`: full mode laid over the accepted main file first, syntax mode when that is refused. */
fun HonkApi.validateConfig(text: String): ValidationResult {
    fun body(mode: String, path: String?) = JSONObject()
        .put("mode", mode)
        .put("sources", JSONArray().put(JSONObject().put("id", "candidate").put("content", text).apply { if (path != null) put("path", path) }))
        .toString()
    val raw = try {
        val main = runCatching {
            val srcs = obj("/api/v1/config").optJSONArray("sources") ?: JSONArray()
            (0 until srcs.length()).map { srcs.getJSONObject(it) }.firstOrNull { it.optString("kind") == "main" }?.str("path")
        }.getOrNull() ?: "config.dae"
        call("POST", "/api/v1/config/validate", body("full", main), 20000)
    } catch (e: HttpError) {
        if (e.code == 401) throw e
        call("POST", "/api/v1/config/validate", body("syntax", null), 20000)
    }
    val j = JSONObject(raw)
    val diags = j.optJSONArray("diagnostics") ?: JSONArray()
    val issues = (0 until diags.length()).map { i ->
        val d = diags.getJSONObject(i)
        val line = d.num("line")?.toInt() ?: d.optJSONObject("span").num("start_line")?.toInt()
        ConfigIssue(d.optString("level", "error"), line, d.optString("message", d.optString("code")))
    }
    return ValidationResult(j.optBoolean("valid", issues.none { it.level == "error" }), issues)
}

// ---- applying config.dae to the running engine (see ConfigApply) ----

class ImportResult(val next: ConfigApply.Next, val message: String, val issues: List<ConfigIssue> = emptyList())

private fun diagIssues(details: JSONObject?): Pair<List<ConfigApply.Diag>, List<ConfigIssue>> {
    val arr = details?.optJSONArray("diagnostics") ?: JSONArray()
    val diags = ArrayList<ConfigApply.Diag>()
    val issues = ArrayList<ConfigIssue>()
    for (i in 0 until arr.length()) {
        val d = arr.optJSONObject(i) ?: continue
        val level = d.optString("level", "error")
        diags += ConfigApply.Diag(level, d.optString("code"))
        val line = d.num("line")?.toInt() ?: d.optJSONObject("span").num("start_line")?.toInt()
        issues += ConfigIssue(level, line, d.optString("message", d.optString("code")))
    }
    return diags to issues
}

private fun importFailure(error: JSONObject?, fallback: String): ImportResult {
    val details = error?.optJSONObject("details")
    val (diags, issues) = diagIssues(details)
    val reason = details?.str("reason")
    val msg = issues.firstOrNull { it.level == "error" }?.let { (it.line?.let { l -> "第 $l 行 " } ?: "") + it.message }
        ?: listOfNotNull(error?.str("message"), reason).joinToString(" · ").ifEmpty { fallback }
    return ImportResult(ConfigApply.afterImport(false, diags), msg, issues)
}

/**
 * `POST /api/v1/x-honk/config/import {"replace":true}`: the engine re-reads config.dae from disk, validates it,
 * hot-reloads it and records it as a new revision. Never throws.
 */
fun HonkApi.importConfig(): ImportResult {
    val body = try {
        call(
            "POST", "/api/v1/x-honk/config/import", JSONObject().put("replace", true).toString(), 30000,
            mapOf("Idempotency-Key" to java.util.UUID.randomUUID().toString()),
        )
    } catch (e: HttpError) {
        val err = runCatching { JSONObject(e.body).optJSONObject("error") }.getOrNull()
        return importFailure(err, "HTTP ${e.code}")
    } catch (e: Exception) {
        return ImportResult(ConfigApply.Next.Restart, e.message ?: e.javaClass.simpleName)
    }
    val op = try {
        finish(body, 60)
    } catch (e: Exception) {
        return ImportResult(ConfigApply.Next.Restart, e.message ?: "操作超时")
    }
    return if (op.optString("status") == "succeeded" || !op.has("status")) {
        ImportResult(ConfigApply.Next.Done, "已热更新")
    } else {
        importFailure(op.optJSONObject("error"), "热更新失败")
    }
}

/** Offline checks for when the engine is down: not empty, a dae document rather than HTML or a node list. */
fun basicConfigCheck(text: String): String? {
    val t = text.trim()
    return when {
        t.isEmpty() -> "内容为空"
        t.startsWith("<") -> "收到的是网页（HTML），不是配置文件"
        !t.contains('{') -> "看起来是节点订阅，不是完整的 dae 配置"
        t.count { it == '{' } != t.count { it == '}' } -> "大括号不配对"
        else -> null
    }
}

// ---- 订阅管理: 每个订阅是一份完整 dae 配置的链接，可存多个，一个在用 ----

/** One saved config URL (Clarity's 托管订阅). Times are epoch seconds; traffic from `subscription-userinfo`. */
data class HostedRec(
    val id: String,
    val url: String,
    val name: String,
    /** Hours between automatic pulls; 0 = manual. Only the active one is pulled in the background. */
    val interval: Int,
    val intervalHint: Int = 0,
    val lastOk: Long = 0,
    val lastTry: Long = 0,
    val lastStatus: String = "",
    val lastMsg: String = "",
    val upload: Long = 0,
    val download: Long = 0,
    val total: Long = 0,
    val expire: Long = 0,
) {
    fun toJson(): JSONObject = JSONObject().put("id", id).put("url", url).put("name", name).put("interval", interval)
        .put("interval_hint", intervalHint).put("last_ok", lastOk).put("last_try", lastTry).put("last_status", lastStatus)
        .put("last_msg", lastMsg).put("upload", upload).put("download", download).put("total", total).put("expire", expire)

    companion object {
        fun from(o: JSONObject) = HostedRec(
            id = o.optString("id"), url = o.optString("url"), name = o.optString("name"), interval = o.optInt("interval", 24),
            intervalHint = o.optInt("interval_hint"), lastOk = o.optLong("last_ok"), lastTry = o.optLong("last_try"),
            lastStatus = o.optString("last_status"), lastMsg = o.optString("last_msg"), upload = o.optLong("upload"),
            download = o.optLong("download"), total = o.optLong("total"), expire = o.optLong("expire"),
        )
    }
}

/**
 * The saved config URLs and the last config change's outcome, in app prefs. The active URL (and its interval) is
 * mirrored to config_sub.conf for module scripts. Older Honk Box prefs (one `list` URL) migrate on first read.
 */
class ConfigSubStore(ctx: Context) {
    private val prefs = ctx.applicationContext.getSharedPreferences("config_sub", Context.MODE_PRIVATE)

    var hosted: List<HostedRec>
        get() {
            val raw = prefs.getString("hosted", null)
            if (raw == null) {
                // 迁移：Honk Box 0.3 的单个配置链接
                val old = runCatching { JSONArray(prefs.getString("list", "[]")) }.getOrDefault(JSONArray())
                val url = (0 until old.length()).map { old.getJSONObject(it).optString("url") }.firstOrNull { it.isNotBlank() }
                if (url == null) return emptyList()
                val rec = HostedRec(newId(), url, "", prefs.getInt("interval", 0))
                hosted = listOf(rec)
                activeId = rec.id
                return listOf(rec)
            }
            val arr = runCatching { JSONArray(raw) }.getOrDefault(JSONArray())
            return (0 until arr.length()).map { HostedRec.from(arr.getJSONObject(it)) }
        }
        set(v) {
            val arr = JSONArray()
            v.forEach { arr.put(it.toJson()) }
            prefs.edit().putString("hosted", arr.toString()).apply()
        }

    /**
     * 包名改成 dev.gander.app 后 App 偏好是空的：第一次时从模块目录的 config_sub.conf（迁移过来的）
     * 收回在用的配置链接。阻塞（su），在 IO 线程调用。
     */
    fun adoptFromModule() {
        if (prefs.contains("hosted") || prefs.contains("list") || prefs.getBoolean("adopted", false)) return
        val out = runCatching { Su.sh("cat ${ConfigFile.SUB_CONF} 2>/dev/null", 10) }.getOrNull() ?: return
        if (out.code != 0) return   // 还没有这个文件（或没 root）：下次再看
        prefs.edit().putBoolean("adopted", true).apply()
        val text = out.text
        fun v(k: String) = text.lines().firstOrNull { it.startsWith("$k=") }?.substringAfter('=')?.trim()
            ?.removeSurrounding("'")?.replace("'\\''", "'")
        val url = v("CONFIG_URL")?.takeIf { it.startsWith("http") } ?: return
        val rec = HostedRec(newId(), url, "", v("CONFIG_SUB_INTERVAL")?.toIntOrNull() ?: 0)
        hosted = listOf(rec)
        activeId = rec.id
    }

    var activeId: String
        get() = prefs.getString("active_id", "") ?: ""
        set(v) = prefs.edit().putString("active_id", v).apply()

    fun active(): HostedRec? = hosted.let { l -> l.firstOrNull { it.id == activeId } }

    fun get(id: String): HostedRec? = hosted.firstOrNull { it.id == id }

    fun put(rec: HostedRec) {
        val l = hosted.toMutableList()
        val i = l.indexOfFirst { it.id == rec.id }
        if (i >= 0) l[i] = rec else l += rec
        hosted = l
    }

    fun remove(id: String) {
        hosted = hosted.filterNot { it.id == id }
        if (activeId == id) activeId = ""
    }

    /** The active config URL, or "" when none is in use. */
    val url: String get() = active()?.url ?: ""

    /** Hours between automatic pulls of the active URL; 0 is off. */
    val interval: Int get() = active()?.interval ?: 0

    /** When the active URL was last pulled (drives the catch-up pull on app open). */
    val lastTime: Long get() = (active()?.lastTry ?: 0) * 1000

    /** Outcome of the last config change of any kind (pull, import, editor save). */
    var statusTime: Long
        get() = prefs.getLong("status_time", prefs.getLong("last_time", 0))
        set(v) = prefs.edit().putLong("status_time", v).apply()

    var statusOk: Boolean
        get() = prefs.getBoolean("status_ok", prefs.getBoolean("last_ok", false))
        set(v) = prefs.edit().putBoolean("status_ok", v).apply()

    var statusMsg: String
        get() = prefs.getString("status_msg", null) ?: prefs.getString("last_result", "") ?: ""
        set(v) = prefs.edit().putString("status_msg", v).apply()

    /** What the 覆写 changed / warned about last time, one per line. */
    var overrideChanges: List<String>
        get() = prefs.getString("ovr_changes", "")!!.split('\n').filter { it.isNotBlank() }
        set(v) = prefs.edit().putString("ovr_changes", v.joinToString("\n")).apply()

    var overrideWarnings: List<String>
        get() = prefs.getString("ovr_warnings", "")!!.split('\n').filter { it.isNotBlank() }
        set(v) = prefs.edit().putString("ovr_warnings", v.joinToString("\n")).apply()

    fun record(r: ConfigPull.Result) {
        statusTime = System.currentTimeMillis()
        statusOk = r.ok
        statusMsg = r.message.lineSequence().first()
        if (r.override != null) {
            overrideChanges = r.override.changes
            overrideWarnings = r.override.warnings
        }
    }

    /** Writes config_sub.conf (KEY='VALUE' lines) through su. */
    fun mirror(): Su.Out {
        fun q(s: String) = "'" + s.replace("'", "'\\''") + "'"
        val text = buildString {
            append("# Gander 在用的配置链接（App 写入；模块脚本可读取）\n")
            append("CONFIG_URL=").append(q(url)).append('\n')
            append("CONFIG_SUB_INTERVAL=").append(q(interval.toString())).append('\n')
        }
        return ConfigFile.write(text, ConfigFile.SUB_CONF, backup = false)
    }

    companion object {
        fun newId(): String = java.util.UUID.randomUUID().toString().substring(0, 8)
    }
}

object ConfigPull {
    const val MAX_BYTES = 8 * 1024 * 1024

    /** A downloaded config and what its response headers said (`subscription-userinfo`, `profile-update-interval`). */
    class Download(val text: String, val upload: Long, val download: Long, val total: Long, val expire: Long, val intervalHint: Int)

    fun download(url: String): String = fetch(url).text

    fun fetch(url: String): Download {
        var target = URL(url.trim())
        repeat(5) {
            val c = target.openConnection() as HttpURLConnection
            try {
                c.instanceFollowRedirects = false
                c.connectTimeout = 15000
                c.readTimeout = 30000
                c.setRequestProperty("User-Agent", "honk dae")
                c.setRequestProperty("Accept", "*/*")
                val code = c.responseCode
                if (code in 300..399) {
                    val loc = c.getHeaderField("Location") ?: throw IllegalStateException("重定向缺少地址")
                    target = URL(target, loc)
                    return@repeat
                }
                if (code !in 200..299) throw IllegalStateException("HTTP $code")
                val bytes = c.inputStream.use { s ->
                    val buf = java.io.ByteArrayOutputStream()
                    val chunk = ByteArray(16384)
                    while (true) {
                        val r = s.read(chunk)
                        if (r < 0) break
                        buf.write(chunk, 0, r)
                        if (buf.size() > MAX_BYTES) throw IllegalStateException("文件超过 8 MB")
                    }
                    buf.toByteArray()
                }
                val info = (c.getHeaderField("subscription-userinfo") ?: "").split(';').mapNotNull { kv ->
                    val k = kv.substringBefore('=', "").trim().lowercase()
                    val v = kv.substringAfter('=', "").trim().toBigDecimalOrNull()?.toLong()
                    if (k.isEmpty() || v == null) null else k to v
                }.toMap()
                val hint = c.getHeaderField("profile-update-interval")?.trim()?.toIntOrNull() ?: 0
                return Download(
                    String(bytes, Charsets.UTF_8).removePrefix("\uFEFF"),
                    info["upload"] ?: 0, info["download"] ?: 0, info["total"] ?: 0, info["expire"] ?: 0, hint,
                )
            } finally {
                c.disconnect()
            }
        }
        throw IllegalStateException("重定向次数过多")
    }

    class Result(
        val ok: Boolean,
        val message: String,
        val issues: List<ConfigIssue> = emptyList(),
        val override: ConfigOverride.Result? = null,
    )

    /** Validation issues of the generated file, with line numbers pointing back into the source. */
    fun mapIssues(v: ValidationResult, o: ConfigOverride.Result): ValidationResult =
        ValidationResult(v.valid, v.issues.map { it.copy(line = it.line?.let { l -> o.sourceLine(l) }) })

    /** Polls until honk runs and its API answers, up to [seconds]. */
    private fun waitForApi(api: HonkApi, seconds: Int = 20): Status {
        var st = Su.status()
        repeat(seconds) {
            if (st.state == RootState.Running && runCatching { api.obj("/api/v1/runtime") }.isSuccess) return st
            Thread.sleep(1000)
            st = Su.status()
        }
        return st
    }

    private fun apiFor(status: Status) = HonkApi().apply {
        base = status.settings.apiAddress
        secret = status.settings["SECRET"]
    }

    /**
     * Makes the engine run the config.dae on disk ([ConfigApply]): hot import through the API when honk runs,
     * else (or when only a restart can apply it) a restart, where gander.sh re-imports the changed file.
     * [allowRestart] false: only the hot import is tried. Returns the outcome and, for a bad config, its issues.
     */
    fun pushToEngine(allowRestart: Boolean = true): Result {
        val status = Su.status()
        if (status.state == RootState.NoRoot) return Result(false, "没有 Root 权限")
        val api = apiFor(status)
        var why = "引擎未运行"
        if (status.state == RootState.Running) {
            val r = api.importConfig()
            when (r.next) {
                ConfigApply.Next.Done -> {
                    Su.markApplied()
                    return Result(true, "已热更新，无需重启")
                }
                ConfigApply.Next.Invalid -> return Result(false, "配置未生效：" + r.message, r.issues)
                ConfigApply.Next.Restart -> why = r.message
            }
        }
        if (!allowRestart) return Result(false, "需要重启才能生效（$why）")
        Su.control("restart")
        val after = waitForApi(apiFor(Su.status()))
        if (after.state != RootState.Running) {
            val tail = Su.log(15).lines().takeLast(6).joinToString("\n")
            return Result(false, "已写入，但没能启动（可「恢复备份」）\n$tail")
        }
        if (!after.configPending) return Result(true, "已更新并重启")
        Su.reseedError()?.let { return Result(false, "新配置没能加载，仍在用旧配置：$it") }
        // An older module (no re-import on start): the engine is up again, try the API once more.
        val r = apiFor(after).importConfig()
        if (r.next == ConfigApply.Next.Done) {
            Su.markApplied()
            return Result(true, "已更新并重启")
        }
        if (r.next == ConfigApply.Next.Invalid) return Result(false, "配置未生效：" + r.message, r.issues)
        return Result(false, "配置已写入，但当前模块重启后不会重新导入；请先「更新模块」并重启手机（$why）")
    }

    /**
     * [source] is the user's file. Generates the runnable config.dae from it ([ConfigOverride]), validates that
     * (API when the engine answers, else [basicConfigCheck]), backs up and writes both files, then makes the
     * engine run it ([pushToEngine]). An unchanged source is left alone unless [force] (or the engine does not run
     * it yet).
     */
    fun applyConfig(source: String, force: Boolean = true, push: Boolean = true): Result {
        val status = Su.status()
        if (status.state == RootState.NoRoot) return Result(false, "没有 Root 权限")
        val src = (source.removePrefix("\uFEFF")).let { if (it.endsWith("\n")) it else it + "\n" }
        basicConfigCheck(src)?.let { return Result(false, it) }
        val o = ConfigOverride.apply(src)
        val unchanged = ConfigFile.read(ConfigFile.SOURCE) == src && ConfigFile.read() == o.text
        if (!force && unchanged && !status.configPending) return Result(true, "配置没有变化", override = o)
        val api = apiFor(status)
        var checked = "未校验（引擎未运行）"
        if (status.state == RootState.Running) {
            try {
                val v = mapIssues(api.validateConfig(o.text), o)
                if (!v.valid) {
                    val first = v.issues.firstOrNull { it.level == "error" }
                    return Result(false, "校验失败：" + (first?.let { (it.line?.let { l -> "第 $l 行 " } ?: "") + it.message } ?: "配置无效"), v.issues, o)
                }
                checked = "已校验"
            } catch (e: Exception) {
                checked = "未校验（API 不可用）"
            }
        }
        if (!unchanged) {
            val ws = ConfigFile.write(src, ConfigFile.SOURCE)
            if (ws.code != 0) return Result(false, "写入失败：" + ws.text.takeLast(120), override = o)
            val w = ConfigFile.write(o.text)
            if (w.code != 0) return Result(false, "写入失败：" + w.text.takeLast(120), override = o)
        }
        if (!push) return Result(true, "已保存（$checked），下次启动时生效", override = o)
        val r = pushToEngine()
        if (!r.ok && r.issues.isNotEmpty()) {
            // The engine refused the file itself: put the previous files back so disk matches what runs.
            if (!unchanged) Su.sh("cd '${Su.DIR}' && [ -f config.source.dae.bak ] && cp -p config.source.dae.bak config.source.dae; [ -f config.dae.bak ] && cp -p config.dae.bak config.dae; true")
            return Result(false, r.message, mapIssues(ValidationResult(false, r.issues), o).issues, o)
        }
        return Result(r.ok, if (r.ok) r.message + " · " + checked else r.message, override = o)
    }

    /** Downloads the active config URL and applies it; records the outcome in [store]. */
    fun pull(store: ConfigSubStore, force: Boolean): Result {
        val rec = store.active() ?: return Result(false, "还没有在用的订阅")
        return pullOne(store, rec.id, apply = true, force = force)
    }

    /**
     * Downloads one saved config URL. [apply]: write it as the config and make the engine run it (the subscription
     * becomes the active one when that works); otherwise only check it and record traffic / status. Never throws.
     */
    fun pullOne(store: ConfigSubStore, id: String, apply: Boolean, force: Boolean = true): Result {
        val rec = store.get(id) ?: return Result(false, "订阅不存在")
        val now = System.currentTimeMillis() / 1000
        val d = try {
            fetch(rec.url)
        } catch (e: Exception) {
            val msg = "下载失败：" + (e.message ?: e.javaClass.simpleName)
            store.put(rec.copy(lastTry = now, lastStatus = "error", lastMsg = msg))
            return Result(false, msg)
        }
        val withInfo = rec.copy(
            lastTry = now,
            upload = d.upload, download = d.download, total = d.total, expire = d.expire,
            intervalHint = if (d.intervalHint > 0) d.intervalHint else rec.intervalHint,
        )
        val r = if (apply) {
            applyConfig(d.text, force)
        } else {
            basicConfigCheck(d.text)?.let { Result(false, it) } ?: Result(true, "已下载并检查（未使用）")
        }
        store.put(
            if (r.ok) withInfo.copy(lastOk = now, lastStatus = "ok", lastMsg = r.message.lineSequence().first())
            else withInfo.copy(lastStatus = if (r.issues.isNotEmpty()) "invalid" else "error", lastMsg = r.message.lineSequence().first()),
        )
        if (apply) {
            if (r.ok) store.activeId = id
            store.record(r)
        }
        return r
    }

    fun schedule(ctx: Context, hours: Int) {
        val wm = WorkManager.getInstance(ctx.applicationContext)
        if (hours <= 0) {
            wm.cancelUniqueWork(WORK)
            return
        }
        val req = PeriodicWorkRequestBuilder<ConfigSubWorker>(hours.toLong(), TimeUnit.HOURS)
            .setInitialDelay(hours.toLong(), TimeUnit.HOURS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        wm.enqueueUniquePeriodicWork(WORK, ExistingPeriodicWorkPolicy.UPDATE, req)
    }

    private const val WORK = "gander-config-sub"
}

/** Periodic pull of the config URL; only rewrites the files and restarts honk when the downloaded file changed. */
class ConfigSubWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val store = ConfigSubStore(applicationContext)
        if (store.interval <= 0 || store.url.isBlank()) return Result.success()
        ConfigPull.pull(store, force = false)
        return Result.success()
    }
}

// ---- 编辑器 / 订阅面板里改 subscription { } 块（dae 语法） ----

object DaeEdit {
    /** URL of the subscription tagged [name]. */
    fun subUrl(text: String, name: String): String? = DaeSubs.entries(text).firstOrNull { it.name == name }?.url

    /**
     * Replaces the URL of the subscription entry whose URL is [oldUrl] (else whose tag is [name]) with [url].
     * Null when the entry is not found.
     */
    fun replaceSubUrl(text: String, name: String, oldUrl: String?, url: String): String? {
        val b = DaeSubs.find(text) ?: return null
        val target = b.entries.firstOrNull { oldUrl != null && it.url == oldUrl } ?: b.entries.firstOrNull { it.name == name } ?: return null
        val block = text.substring(b.start, b.end)
        val i = block.indexOf(target.url)
        if (i < 0 || target.url.isEmpty()) return null
        val nb = block.substring(0, i) + url.replace("'", "%27") + block.substring(i + target.url.length)
        return text.substring(0, b.start) + nb + text.substring(b.end)
    }

    /** Adds `name: 'url'` to the subscription { } block (created when missing); null when the tag already exists. */
    fun insertSub(text: String, name: String, url: String): String? {
        val entry = "    $name: '" + url.replace("'", "%27") + "'"
        val b = DaeSubs.find(text)
        if (b == null) return text.trimEnd() + "\n\nsubscription {\n$entry\n}\n"
        if (b.entries.any { it.name == name }) return null
        val close = b.end - 1
        val lineStart = text.lastIndexOf('\n', close - 1) + 1
        return if (text.substring(lineStart, close).isBlank()) {
            text.substring(0, lineStart) + entry + "\n" + text.substring(lineStart)
        } else {
            text.substring(0, close) + "\n" + entry + "\n" + text.substring(close)
        }
    }
}
