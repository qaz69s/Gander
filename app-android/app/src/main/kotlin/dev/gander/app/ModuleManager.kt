package dev.gander.app

import android.content.Context
import java.io.File

/** 检查 / 安装 Gander 模块（id gander）（Magisk、KernelSU、APatch 通用）。内置模块是 CI 放进 assets 的 module.zip。 */
object ModuleManager {
    val MOD_ID = BuildConfig.MODULE_ID
    val MOD_DIR = "/data/adb/modules/$MOD_ID"
    private val UPDATE_DIR = "/data/adb/modules_update/$MOD_ID"
    /** 改名前的模块（id honk_tun，数据 /data/adb/honk） */
    const val LEGACY_DIR = "/data/adb/modules/honk_tun"

    data class State(
        /** 已生效的模块版本号，未安装为 -1 */
        val activeCode: Int,
        val activeVersion: String,
        /** 已安装但需重启生效的版本号，没有为 -1 */
        val pendingCode: Int,
        val disabled: Boolean,
        val removing: Boolean,
        /** 还装着旧模块 honk_tun（安装 gander 时自动迁移数据并卸载它） */
        val legacy: Boolean = false,
    ) {
        val installed get() = activeCode >= 0
        val bundledCode get() = BuildConfig.MODULE_VERSION_CODE
        val outdated get() = installed && activeCode < bundledCode && pendingCode < bundledCode
        val pendingReboot get() = pendingCode >= 0
    }

    fun state(): State {
        val r = RootShell.run(
            """
            p(){ [ -f "$1/module.prop" ] && sed -n "s/^$2=//p" "$1/module.prop" | head -n1; }
            echo "A=$(p $MOD_DIR versionCode)"
            echo "V=$(p $MOD_DIR version)"
            echo "U=$(p $UPDATE_DIR versionCode)"
            [ -f $MOD_DIR/disable ] && echo D=1
            [ -f $MOD_DIR/remove ] && echo R=1
            [ -d $LEGACY_DIR ] && [ ! -f $LEGACY_DIR/remove ] && echo L=1
            true
            """.trimIndent()
        )
        val m = r.out.lines().mapNotNull { l -> l.indexOf('=').takeIf { it > 0 }?.let { l.substring(0, it) to l.substring(it + 1).trim() } }.toMap()
        return State(
            activeCode = m["A"]?.toIntOrNull() ?: -1,
            activeVersion = m["V"] ?: "",
            pendingCode = m["U"]?.toIntOrNull() ?: -1,
            disabled = m["D"] == "1",
            removing = m["R"] == "1",
            legacy = m["L"] == "1",
        )
    }

    /** 用设备上的 root 管理器安装模块 zip（默认 App 内置的，src 为下载的 zip），日志逐行回调。 */
    fun install(ctx: Context, src: File? = null, onLine: (String) -> Unit): Boolean {
        val zip = src ?: File(ctx.cacheDir, "gander-module.zip")
        if (src == null) try {
            ctx.assets.open("module.zip").use { i -> zip.outputStream().use { o -> i.copyTo(o) } }
        } catch (e: Exception) {
            onLine("! 解包内置模块失败：${e.message}")
            return false
        }
        val tmp = "/data/local/tmp/gander-module.zip"
        val code = RootShell.stream(
            """
            cp -f ${RootShell.q(zip.absolutePath)} $tmp && chmod 644 $tmp || { echo "! 复制模块失败"; exit 1; }
            if [ -x /data/adb/ksud ]; then
              echo "- 使用 KernelSU 安装"; /data/adb/ksud module install $tmp
            elif [ -x /data/adb/apd ]; then
              echo "- 使用 APatch 安装"; /data/adb/apd module install $tmp
            elif command -v magisk >/dev/null 2>&1; then
              echo "- 使用 Magisk 安装"; magisk --install-module $tmp
            else
              echo "! 没找到 Magisk / KernelSU / APatch"; false
            fi
            rc=${'$'}?; rm -f $tmp; exit ${'$'}rc
            """.trimIndent(),
            onLine,
        )
        zip.delete()
        return code == 0
    }

    fun reboot() { RootShell.run("svc power reboot || reboot") }
}
