package dev.honktun.gander

import android.content.Context
import android.content.pm.PackageManager
import java.util.concurrent.ConcurrentHashMap

/**
 * 连接 → 应用名。
 * Android 上内核拿到的进程名大多是 app_process64（zygote），没用；
 * 这里用连接的源端口在 /proc/net/{tcp,udp}{,6} 里查发起它的 uid，再换成应用名称。
 * 内核自己给了 uid 时直接用。
 */
object ConnApps {
    /** 连接 id → 应用名（查不到记空串，避免反复查） */
    // UI 线程读、IO 线程写：用并发 Map
    private val byConn = ConcurrentHashMap<String, String>()
    private val uidLabel = ConcurrentHashMap<Int, String>()
    @Volatile private var uidPkgs: Map<Int, List<String>>? = null
    @Volatile private var lastScan = 0L

    fun of(c: Conn): String? = byConn[c.id]?.ifEmpty { null }

    /** 在 IO 线程调用：给新连接补上应用名，返回是否有新结果 */
    fun resolve(ctx: Context, conns: List<Conn>): Boolean {
        val live = conns.mapTo(HashSet()) { it.id }
        byConn.keys.retainAll(live)
        var changed = false
        val todo = ArrayList<Conn>()
        for (c in conns) {
            if (byConn.containsKey(c.id)) continue
            val u = c.uid.toIntOrNull()
            if (u != null) { byConn[c.id] = label(ctx, u); changed = true } else todo.add(c)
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
            if (uid != null) { byConn[c.id] = label(ctx, uid); changed = true }
        }
        return changed
    }

    private fun label(ctx: Context, uid: Int): String = uidLabel.getOrPut(uid) {
        when {
            uid == 0 -> "root"
            uid == 1000 -> "Android 系统"
            else -> {
                val pm = ctx.packageManager
                val pkgs = pm.getPackagesForUid(uid)?.toList() ?: (uidPkgs?.get(uid) ?: uidPkgs?.get(uid % 100000)).orEmpty()
                val pkg = pkgs.firstOrNull()
                if (pkg == null) "uid $uid"
                else try {
                    pm.getApplicationInfo(pkg, PackageManager.GET_META_DATA).loadLabel(pm).toString().ifBlank { pkg }
                } catch (_: Exception) { pkg }
            }
        }
    }
}
