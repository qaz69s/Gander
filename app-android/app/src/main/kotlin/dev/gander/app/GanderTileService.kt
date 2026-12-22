package dev.gander.app

import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import org.json.JSONObject
import kotlin.concurrent.thread

/** 快捷设置磁贴：一键启动 / 停止 Gander（模块的 gander.sh start / stop）。 */
class GanderTileService : TileService() {

    @Volatile private var busy = false
    private val core get() = "sh ${ModuleManager.MOD_DIR}/scripts/gander.sh"

    override fun onStartListening() {
        super.onStartListening()
        if (!busy) refresh()
    }

    override fun onClick() {
        super.onClick()
        if (busy) return
        val wasActive = qsTile?.state == Tile.STATE_ACTIVE
        busy = true
        show(Tile.STATE_UNAVAILABLE, if (wasActive) "正在停止…" else "正在启动…")
        thread {
            val r = if (wasActive) RootShell.run("$core stop", 30_000)
                    else RootShell.run("$core start", 90_000)
            busy = false
            if (!r.ok) show(Tile.STATE_INACTIVE, if (wasActive) "停止失败" else "启动失败")
            else refresh()
        }
    }

    private fun refresh() {
        thread {
            val r = RootShell.run("[ -d ${ModuleManager.MOD_DIR} ] || { echo NOMOD; exit 0; }; $core status --json", 20_000)
            when {
                r.code != 0 && r.out.isBlank() -> show(Tile.STATE_UNAVAILABLE, "无 root")
                r.out.trim() == "NOMOD" -> show(Tile.STATE_UNAVAILABLE, "未安装模块")
                else -> {
                    val running = parseRunning(r.out)
                    show(if (running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE, if (running) "运行中" else "已停止")
                }
            }
        }
    }

    private fun parseRunning(out: String): Boolean = try {
        val s = out.substring(out.indexOf('{'), out.lastIndexOf('}') + 1)
        JSONObject(s).optBoolean("running", false)
    } catch (_: Exception) { false }

    private fun show(state: Int, sub: String) {
        val t = qsTile ?: return
        t.state = state
        t.label = getString(R.string.app_name)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) t.subtitle = sub
        else t.contentDescription = "Gander $sub"
        t.updateTile()
    }
}
