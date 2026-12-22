package dev.honktun.gander

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Process
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.util.concurrent.ConcurrentHashMap

/**
 * 连接 → 应用（名称、包名、图标）。
 * Android 上内核拿到的进程名大多是 app_process64（zygote），没用；
 * 这里用连接的源端口在 /proc/net/{tcp,udp}{,6} 里查发起它的 uid，再换成应用。
 * 内核自己给了 uid 时直接用。图标按包名缓存成 ImageBitmap，在 IO 线程加载。
 */
object ConnApps {
    /** label：显示名；pkg：有包名时才有图标（root / 系统 / 未知 uid 为 null） */
    data class App(val uid: Int, val label: String, val pkg: String?)

    // UI 线程读、IO 线程写：用并发 Map
    /** 连接 id → uid（查不到记 -1，避免反复查） */
    private val byConn = ConcurrentHashMap<String, Int>()
    private val uidApp = ConcurrentHashMap<Int, App>()
    private val icons = ConcurrentHashMap<String, ImageBitmap>()
    private val noIcon = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var uidPkgs: Map<Int, List<String>>? = null
    @Volatile private var lastScan = 0L

    fun appOf(c: Conn): App? = byConn[c.id]?.takeIf { it >= 0 }?.let { uidApp[it] }
    fun of(c: Conn): String? = appOf(c)?.label?.ifEmpty { null }

    /** 已加载的图标（不触发加载） */
    fun cachedIcon(pkg: String): ImageBitmap? = icons[pkg]

    /** 在 IO 线程调用：PackageManager.getApplicationIcon → ImageBitmap，按包名缓存；失败返回 null */
    fun loadIcon(ctx: Context, pkg: String, px: Int = 96): ImageBitmap? {
        icons[pkg]?.let { return it }
        if (pkg in noIcon) return null
        val bmp = try {
            toBitmap(ctx.packageManager.getApplicationIcon(pkg), px).asImageBitmap()
        } catch (_: Exception) { null }
        if (bmp != null) icons[pkg] = bmp else noIcon.add(pkg)
        return bmp
    }

    private fun toBitmap(d: Drawable, px: Int): Bitmap {
        if (d is BitmapDrawable && d.bitmap != null) {
            val b = d.bitmap
            return if (b.width <= px * 2) b else Bitmap.createScaledBitmap(b, px, px, true)
        }
        val b = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
        val cv = Canvas(b)
        d.setBounds(0, 0, px, px)
        d.draw(cv)
        return b
    }

    /** 在 IO 线程调用：给新连接补上应用，返回是否有新结果 */
    fun resolve(ctx: Context, conns: List<Conn>): Boolean {
        val live = conns.mapTo(HashSet()) { it.id }
        byConn.keys.retainAll(live)
        var changed = false
        val todo = ArrayList<Conn>()
        for (c in conns) {
            if (byConn.containsKey(c.id)) continue
            val u = c.uid.toIntOrNull()
            if (u != null) { app(ctx, u); byConn[c.id] = u; changed = true } else todo.add(c)
        }
        if (todo.isEmpty()) return changed
        val now = System.currentTimeMillis()
        if (now - lastScan < 1500) return changed
        lastScan = now
        val r = RootShell.run(
            "for f in tcp tcp6 udp udp6; do echo \"#\$f\"; cat /proc/net/\$f 2>/dev/null; done" +
                (if (uidPkgs == null) "; echo '#pkgs'; cat /data/system/packages.list 2>/dev/null" else ""),
            10_000,
        )
        if (!r.ok && r.out.isEmpty()) return changed
        val tcp = HashMap<Int, Int>()
        val udp = HashMap<Int, Int>()
        val pk = HashMap<Int, MutableList<String>>()
        var sec = ""
        for (line in r.out.lineSequence()) {
            if (line.startsWith("#")) { sec = line.substring(1); continue }
            val f = line.trim().split(Regex("\\s+"))
            if (sec == "pkgs") {
                f.getOrNull(1)?.toIntOrNull()?.let { pk.getOrPut(it) { mutableListOf() }.add(f[0]) }
                continue
            }
            if (f.size < 8 || !f[0].endsWith(":")) continue
            val port = f[1].substringAfterLast(':').toIntOrNull(16) ?: continue
            val uid = f[7].toIntOrNull() ?: continue
            (if (sec.startsWith("tcp")) tcp else udp)[port] = uid
        }
        if (uidPkgs == null && pk.isNotEmpty()) uidPkgs = pk
        for (c in todo) {
            val port = c.srcPort.toIntOrNull() ?: continue
            val uid = (if (c.network.equals("udp", true)) udp[port] else tcp[port]) ?: tcp[port] ?: udp[port]
            if (uid != null) { app(ctx, uid); byConn[c.id] = uid; changed = true }
        }
        return changed
    }

    private fun app(ctx: Context, uid: Int): App = uidApp.getOrPut(uid) {
        when {
            uid == 0 -> App(uid, "root", null)
            uid == 1000 -> App(uid, "Android 系统", null)
            // 自己：直接用 Gander 的名字和图标
            uid == Process.myUid() -> App(uid, ctx.applicationInfo.loadLabel(ctx.packageManager).toString().ifBlank { "Gander" }, ctx.packageName)
            else -> {
                val pm = ctx.packageManager
                val pkgs = pm.getPackagesForUid(uid)?.toList() ?: (uidPkgs?.get(uid) ?: uidPkgs?.get(uid % 100000)).orEmpty()
                val pkg = pkgs.firstOrNull()
                if (pkg == null) App(uid, "uid $uid", null)
                else try {
                    App(uid, pm.getApplicationInfo(pkg, PackageManager.GET_META_DATA).loadLabel(pm).toString().ifBlank { pkg }, pkg)
                } catch (_: Exception) { App(uid, pkg, pkg) }
            }
        }
    }
}
