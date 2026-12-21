package dev.honktun.gander

import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL

/**
 * 原生控制器客户端：App 直接请求本机 external-controller（127.0.0.1），
 * 不再经过 WebView 拦截 / JS 桥。只允许本机地址。
 * 原来 WebView 同源代理里的 PATCH 兼容写法保留在这里。
 */
object CtlProxy {
    private val LOCAL = setOf("127.0.0.1", "localhost", "[::1]", "::1")

    class Resp(val code: Int, val body: String) {
        val ok get() = code in 200..299
    }

    class TransportException(msg: String) : Exception(msg)

    fun isLocal(hostPort: String): Boolean {
        val host = if (hostPort.startsWith("[")) hostPort.substringBefore("]") + "]" else hostPort.substringBefore(':')
        return host in LOCAL
    }

    /** 发一次请求。连不上（传输层失败）抛 [TransportException]，HTTP 错误码照常返回。 */
    fun request(hostPort: String, method: String, path: String, body: String?, secret: String?, timeoutMs: Int = 8000): Resp {
        if (!isLocal(hostPort)) throw TransportException("forbidden host")
        val c = try {
            URL("http://$hostPort$path").openConnection(Proxy.NO_PROXY) as HttpURLConnection
        } catch (e: Exception) {
            throw TransportException(e.message ?: "bad url")
        }
        try {
            setMethod(c, method.uppercase())
            c.connectTimeout = 2500
            c.readTimeout = timeoutMs
            c.useCaches = false
            c.instanceFollowRedirects = false
            if (!secret.isNullOrEmpty()) c.setRequestProperty("Authorization", "Bearer $secret")
            c.setRequestProperty("Accept", "application/json")
            if (body != null) {
                val b = body.toByteArray(Charsets.UTF_8)
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.setFixedLengthStreamingMode(b.size)
                c.outputStream.use { it.write(b) }
            }
            val code = c.responseCode
            val stream = (if (code >= 400) c.errorStream else c.inputStream)
            val text = stream?.use { String(it.readBytes(), Charsets.UTF_8) } ?: ""
            return Resp(code, text)
        } catch (e: java.net.SocketTimeoutException) {
            throw TransportException("请求超时")
        } catch (e: java.io.IOException) {
            throw TransportException(e.message ?: "controller unreachable")
        } finally {
            c.disconnect()
        }
    }

    /**
     * /memory 是流（每秒一行 {"inuse":..,"oslimit":..}）：读到第一个 inuse>0 就断开。
     * 读不到返回 null。
     */
    fun firstMemory(hostPort: String, secret: String?, timeoutMs: Int = 2500): Long? {
        if (!isLocal(hostPort)) return null
        var c: HttpURLConnection? = null
        return try {
            c = URL("http://$hostPort/memory").openConnection(Proxy.NO_PROXY) as HttpURLConnection
            c.connectTimeout = 2000
            c.readTimeout = timeoutMs
            if (!secret.isNullOrEmpty()) c.setRequestProperty("Authorization", "Bearer $secret")
            if (c.responseCode !in 200..299) return null
            val deadline = System.currentTimeMillis() + timeoutMs
            val ins = c.inputStream
            val line = ByteArrayOutputStream()
            while (System.currentTimeMillis() < deadline) {
                val b = ins.read()
                if (b < 0) break
                if (b == '\n'.code) {
                    val s = line.toString("UTF-8")
                    line.reset()
                    val v = Regex("\"inuse\"\\s*:\\s*(\\d+)").find(s)?.groupValues?.get(1)?.toLongOrNull()
                    if (v != null && v > 0) return v
                } else line.write(b)
            }
            null
        } catch (_: Exception) {
            null
        } finally {
            try { c?.disconnect() } catch (_: Exception) { }
        }
    }

    /** 读一个流式接口（/logs）[ms] 毫秒，返回期间收到的每一行 */
    fun streamLines(hostPort: String, path: String, secret: String?, ms: Long): List<String> {
        if (!isLocal(hostPort)) return emptyList()
        val out = ArrayList<String>()
        var c: HttpURLConnection? = null
        try {
            c = URL("http://$hostPort$path").openConnection(Proxy.NO_PROXY) as HttpURLConnection
            c.connectTimeout = 2000
            c.readTimeout = ms.toInt().coerceAtLeast(500)
            if (!secret.isNullOrEmpty()) c.setRequestProperty("Authorization", "Bearer $secret")
            if (c.responseCode !in 200..299) return out
            val deadline = System.currentTimeMillis() + ms
            val ins = c.inputStream
            val line = ByteArrayOutputStream()
            while (System.currentTimeMillis() < deadline) {
                val b = try { ins.read() } catch (_: java.net.SocketTimeoutException) { break }
                if (b < 0) break
                if (b == '\n'.code) { if (line.size() > 0) out.add(line.toString("UTF-8")); line.reset() } else line.write(b)
            }
        } catch (_: Exception) {
        } finally {
            try { c?.disconnect() } catch (_: Exception) { }
        }
        return out
    }

    /** HttpURLConnection 不认 PATCH：先正常设置，不行就反射写 method 字段。 */
    private fun setMethod(c: HttpURLConnection, m: String) {
        try { c.requestMethod = m; return } catch (_: Exception) { }
        try {
            val f = HttpURLConnection::class.java.getDeclaredField("method")
            f.isAccessible = true
            f.set(c, m)
        } catch (_: Exception) { }
        // okhttp 包装类可能有自己的委托对象
        try {
            val d = c.javaClass.getDeclaredField("delegate").apply { isAccessible = true }.get(c)
            if (d is HttpURLConnection) {
                val f = HttpURLConnection::class.java.getDeclaredField("method")
                f.isAccessible = true
                f.set(d, m)
            }
        } catch (_: Exception) { }
    }
}
