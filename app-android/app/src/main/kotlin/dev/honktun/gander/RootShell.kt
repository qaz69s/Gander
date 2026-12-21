package dev.honktun.gander

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.TimeUnit

/**
 * 以 root 执行 shell 命令。
 * 与 KernelSU WebUI 的 ksu.exec 语义一致：每次调用起一个新的 su 进程，
 * 返回退出码、stdout、stderr。模块脚本原本就是按这种方式被调用的。
 */
object RootShell {

    data class Result(val code: Int, val out: String, val err: String) {
        val ok get() = code == 0
    }

    class RawResult(val code: Int, val out: ByteArray)

    @Volatile private var rootCache: Boolean? = null

    /** 是否拿到了 root（首次会触发管理器的授权弹窗）。 */
    fun hasRoot(force: Boolean = false): Boolean {
        if (!force) rootCache?.let { return it }
        val r = try { run("id -u", 60_000) } catch (e: Exception) { Result(-1, "", e.toString()) }
        val ok = r.code == 0 && r.out.trim() == "0"
        rootCache = ok
        return ok
    }

    fun run(cmd: String, timeoutMs: Long = 120_000): Result {
        var err = ""
        val raw = runRaw(cmd, timeoutMs) { err = it }
        return Result(raw.code, String(raw.out, Charsets.UTF_8).trimEnd('\n'), err.trimEnd('\n'))
    }

    /** stdout 原样字节（读取文件用）。 */
    fun runRaw(cmd: String, timeoutMs: Long = 120_000, onErr: ((String) -> Unit)? = null): RawResult {
        val p = try {
            ProcessBuilder("su").start()
        } catch (e: Exception) {
            onErr?.invoke("su: ${e.message}")
            return RawResult(127, ByteArray(0))
        }
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val tOut = pump(p.inputStream, out)
        val tErr = pump(p.errorStream, err)
        try {
            p.outputStream.use { os ->
                // 子 shell + 关闭 stdin，避免命令里的 cd / exit / read 影响外层
                os.write("( $cmd\n) </dev/null\n".toByteArray())
                os.flush()
            }
        } catch (_: Exception) { }
        val finished = p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        if (!finished) p.destroyForcibly()
        // 后台进程可能继承了管道：进程退出后最多再等 1.5 秒收尾
        tOut.join(1500); tErr.join(1500)
        val code = if (finished) p.exitValue() else 124
        if (!finished || tOut.isAlive || tErr.isAlive) try { p.destroy() } catch (_: Exception) { }
        val errStr = synchronized(err) { String(err.toByteArray(), Charsets.UTF_8) }
        onErr?.invoke(errStr)
        return RawResult(code, synchronized(out) { out.toByteArray() })
    }

    /** 合并 stdout/stderr，逐行回调（安装模块时显示日志）。返回退出码。 */
    fun stream(cmd: String, onLine: (String) -> Unit): Int {
        val p = try { ProcessBuilder("su").redirectErrorStream(true).start() } catch (e: Exception) {
            onLine("su: ${e.message}"); return 127
        }
        val reader = Thread {
            try {
                p.inputStream.bufferedReader().forEachLine { onLine(it) }
            } catch (_: Exception) { }
        }.apply { isDaemon = true; start() }
        try {
            p.outputStream.use { it.write("( $cmd\n) </dev/null 2>&1\n".toByteArray()) }
        } catch (_: Exception) { }
        val code = p.waitFor()
        reader.join(2000)
        return code
    }

    private fun pump(input: InputStream, sink: ByteArrayOutputStream): Thread =
        Thread {
            val buf = ByteArray(8192)
            try {
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    synchronized(sink) { sink.write(buf, 0, n) }
                }
            } catch (_: Exception) { }
        }.apply { isDaemon = true; start() }

    /** POSIX 单引号转义 */
    fun q(s: String) = "'" + s.replace("'", "'\\''") + "'"
}
