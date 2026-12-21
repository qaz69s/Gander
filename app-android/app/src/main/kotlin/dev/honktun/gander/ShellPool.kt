package dev.honktun.gander

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 常驻 root shell 池：省掉每次 ksu.exec 都要重新起 su 的开销（几百毫秒 / 次）。
 * 命令输出先写到临时文件再 cat 回来，后台进程继承的是文件而不是管道，不会串到下一条命令。
 * 任何异常都退回 RootShell.run（一次性 su）。
 */
object ShellPool {
    private const val MAX = 4
    private val idle = ConcurrentLinkedQueue<Sh>()
    private val alive = AtomicInteger(0)
    private val seq = AtomicLong(0)
    private val killer = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "shell-timeout").apply { isDaemon = true } }
    @Volatile private var broken = false

    private class Sh(val p: Process) {
        val out = BufferedInputStream(p.inputStream, 16384)
        val err = BufferedInputStream(p.errorStream, 4096)
        val inp: OutputStream = p.outputStream
        @Volatile var dead = false
    }

    fun run(cmd: String, timeoutMs: Long = 120_000): RootShell.Result {
        if (broken) return RootShell.run(cmd, timeoutMs)
        val sh = idle.poll() ?: spawn() ?: return RootShell.run(cmd, timeoutMs)
        val id = seq.incrementAndGet()
        val tok = "__CLR${System.nanoTime()}_$id"
        val f = "/data/local/tmp/.gander_${android.os.Process.myPid()}_$id"
        val script = "( $cmd\n) </dev/null >$f.o 2>$f.e; __c=\$?; cat $f.o 2>/dev/null; rm -f $f.o; " +
            "printf '\\n%s %d\\n' $tok \$__c; cat $f.e >&2 2>/dev/null; rm -f $f.e; printf '\\n%s\\n' $tok >&2\n"
        val timer = killer.schedule({ sh.dead = true; try { sh.p.destroy() } catch (_: Exception) { } }, timeoutMs, TimeUnit.MILLISECONDS)
        return try {
            sh.inp.write(script.toByteArray()); sh.inp.flush()
            val (outBytes, codeLine) = readUntil(sh.out, tok, true)
            val (errBytes, _) = readUntil(sh.err, tok, false)
            timer.cancel(false)
            val code = codeLine.trim().toIntOrNull() ?: 1
            idle.offer(sh)
            RootShell.Result(code, String(outBytes, Charsets.UTF_8).trimEnd('\n'), String(errBytes, Charsets.UTF_8).trimEnd('\n'))
        } catch (e: Exception) {
            timer.cancel(false)
            discard(sh)
            if (sh.dead) RootShell.Result(124, "", "timeout") else RootShell.run(cmd, timeoutMs)
        }
    }

    private fun spawn(): Sh? {
        if (alive.incrementAndGet() > MAX) { alive.decrementAndGet(); return null }
        return try {
            Sh(ProcessBuilder("su").start()).also { s ->
                // 首次确认真的是 root，否则以后都走旧路径
                s.inp.write("id -u; echo __CLR_READY\n".toByteArray()); s.inp.flush()
                val (b, _) = readUntilLine(s.out, "__CLR_READY")
                if (String(b).trim() != "0") { broken = true; discard(s); return null }
            }
        } catch (e: Exception) { alive.decrementAndGet(); null }
    }

    private fun discard(sh: Sh) {
        try { sh.p.destroy() } catch (_: Exception) { }
        alive.decrementAndGet()
    }

    /** 读到以 <tok> 开头的行为止；返回之前的内容（去掉 printf 加的前导换行）和该行剩余部分。 */
    private fun readUntil(ins: InputStream, tok: String, withCode: Boolean): Pair<ByteArray, String> {
        val tb = tok.toByteArray()
        var a = ByteArray(8192)
        var n = 0
        var lineStart = 0
        while (true) {
            val c = ins.read()
            if (c < 0) throw java.io.EOFException()
            if (n == a.size) a = a.copyOf(a.size * 2)
            a[n++] = c.toByte()
            if (c == '\n'.code) {
                val lineLen = n - 1 - lineStart
                if (lineLen >= tb.size && matches(a, lineStart, tb)) {
                    val rest = String(a, lineStart + tb.size, lineLen - tb.size)
                    val end = if (lineStart > 0) lineStart - 1 else 0
                    return Pair(a.copyOfRange(0, end), rest)
                }
                lineStart = n
            }
        }
    }

    private fun readUntilLine(ins: InputStream, marker: String): Pair<ByteArray, String> {
        val buf = ByteArrayOutputStream()
        val sb = StringBuilder()
        while (true) {
            val c = ins.read()
            if (c < 0) throw java.io.EOFException()
            if (c == '\n'.code) {
                if (sb.toString() == marker) return Pair(buf.toByteArray(), "")
                buf.write(sb.toString().toByteArray()); buf.write('\n'.code); sb.setLength(0)
            } else sb.append(c.toChar())
        }
    }

    private fun matches(a: ByteArray, off: Int, t: ByteArray): Boolean {
        for (i in t.indices) if (a[off + i] != t[i]) return false
        return true
    }
}
