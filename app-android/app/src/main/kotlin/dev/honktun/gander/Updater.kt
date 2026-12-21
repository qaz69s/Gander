package dev.honktun.gander

import android.content.Context
import org.json.JSONArray
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * 从 GitHub Release 检查 / 更新 App 与模块内核。
 * CI 每次推送 main 发布 gander-b<构建号>，正文里写 app=<versionCode>、module=<模块 versionCode>，
 * 附件 Gander.apk、gander-module.zip。
 */
object Updater {
    data class Release(
        val tag: String,
        val appCode: Int,
        val moduleCode: Int,
        val moduleVersion: String,
        val apkUrl: String?,
        val moduleUrl: String?,
    )

    private const val PREFIX = "gander-b"

    /** 最新一个 gander-b* release；没有或网络失败抛异常。 */
    fun latest(): Release? {
        val c = open("https://api.github.com/repos/${BuildConfig.UPDATE_REPO}/releases?per_page=30", "application/vnd.github+json")
        val body = c.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        val arr = JSONArray(body)
        var best: Release? = null
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val tag = o.optString("tag_name")
            if (!tag.startsWith(PREFIX) || o.optBoolean("draft")) continue
            val kv = o.optString("body").lines().mapNotNull { l ->
                l.indexOf('=').takeIf { it > 0 }?.let { l.substring(0, it).trim() to l.substring(it + 1).trim() }
            }.toMap()
            val assets = o.optJSONArray("assets") ?: JSONArray()
            var apk: String? = null
            var mod: String? = null
            for (j in 0 until assets.length()) {
                val a = assets.getJSONObject(j)
                val n = a.optString("name")
                val u = a.optString("browser_download_url")
                if (n.endsWith(".apk")) apk = u
                if (n == "gander-module.zip") mod = u
            }
            val r = Release(
                tag = tag,
                appCode = kv["app"]?.toIntOrNull() ?: 0,
                moduleCode = kv["module"]?.toIntOrNull() ?: 0,
                moduleVersion = kv["module_version"] ?: "",
                apkUrl = apk,
                moduleUrl = mod,
            )
            if (best == null || r.appCode > best.appCode) best = r
        }
        return best
    }

    /** 下载到 cacheDir，返回文件。 */
    fun download(ctx: Context, url: String, name: String): File {
        val f = File(ctx.cacheDir, name)
        val tmp = File(ctx.cacheDir, "$name.part")
        open(url).inputStream.use { i -> tmp.outputStream().use { o -> i.copyTo(o) } }
        if (!tmp.renameTo(f)) { tmp.copyTo(f, true); tmp.delete() }
        return f
    }

    /** root 下 pm install 覆盖安装；成功后当前进程会被系统结束。 */
    fun installApk(apk: File): RootShell.Result {
        val tmp = "/data/local/tmp/gander-update.apk"
        return RootShell.run(
            "cp -f ${RootShell.q(apk.absolutePath)} $tmp && chmod 644 $tmp && pm install -r $tmp; rc=\$?; rm -f $tmp; exit \$rc",
            180_000,
        )
    }

    private fun open(url: String, accept: String? = null): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000
        c.readTimeout = 60_000
        c.instanceFollowRedirects = true
        c.setRequestProperty("User-Agent", "Gander/${BuildConfig.VERSION_NAME}")
        // 请求头必须在 responseCode 之前设置
        if (accept != null) c.setRequestProperty("Accept", accept)
        val code = c.responseCode
        if (code !in 200..299) throw RuntimeException("HTTP $code")
        return c
    }
}
