package dev.honktun.gander

import java.util.Base64

/** Pure text helpers for the 诊断 page: secret redaction and node endpoint parsing. No Android APIs (JVM-tested). */
object DiagText {
    private val uuid = Regex("\\b[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\\b")
    private val proxyLink = Regex(
        "\\b(vless|vmess|trojan|ss|ssr|hysteria2?|hy2|tuic|anytls|socks5?|socks5h|wireguard|wg|juicity|naive\\+https|naive|mieru|shadowtls)://[^\\s\"'<>]+",
        RegexOption.IGNORE_CASE,
    )
    private val httpUrl = Regex("\\bhttps?://([^/\\s\"'<>?#]+)([^\\s\"'<>]*)", RegexOption.IGNORE_CASE)
    private val keyValue = Regex(
        "(?i)\\b(secret|password|passwd|pwd|passphrase|uuid|token|auth|auth_str|psk|pre_?shared_?key|private_?key|obfs[-_]?password|sub(scription)?_?url|config_url)(\\s*[:=]\\s*)(\"[^\"]*\"|'[^']*'|[^\\s,;}]+)",
    )
    private val bearer = Regex("(?i)\\b(bearer)\\s+[^\\s\"']+")

    /** Masks secrets, subscription / proxy links, UUIDs and credential key=value pairs. Loopback http URLs are kept. */
    fun redact(text: String): String {
        var t = text
        t = proxyLink.replace(t) { m -> m.groupValues[1] + "://***" }
        t = httpUrl.replace(t) { m ->
            val host = m.groupValues[1].substringAfter('@')
            val local = host.startsWith("127.") || host.startsWith("localhost") || host.startsWith("[::1]")
            if (local || m.groupValues[2].isEmpty() || m.groupValues[2] == "/") m.value.replace(m.groupValues[1], host) else "${m.value.substringBefore("://")}://$host/***"
        }
        t = keyValue.replace(t) { m -> m.groupValues[1] + m.groupValues[3] + "***" }
        t = bearer.replace(t) { m -> m.groupValues[1] + " ***" }
        t = uuid.replace(t, "<uuid>")
        return t
    }

    data class Endpoint(val host: String, val port: Int)

    /** server host and port of a proxy share link (vless/trojan/ss/hy2/tuic/anytls/vmess...), or null. */
    fun endpoint(link: String): Endpoint? {
        val l = link.trim()
        val scheme = l.substringBefore("://", "").lowercase()
        if (scheme.isEmpty()) return null
        var rest = l.substringAfter("://")
        if (scheme == "vmess") {
            val json = decodeB64(rest.substringBefore('#').substringBefore('?')) ?: return hostPort(rest)
            val add = Regex("\"add\"\\s*:\\s*\"([^\"]+)\"").find(json)?.groupValues?.get(1) ?: return null
            val port = Regex("\"port\"\\s*:\\s*\"?(\\d+)").find(json)?.groupValues?.get(1)?.toIntOrNull() ?: return null
            return Endpoint(add.trim().removePrefix("[").removeSuffix("]"), port)
        }
        rest = rest.substringBefore('#')
        if ((scheme == "ss" || scheme == "ssr") && !rest.substringBefore('?').substringBefore('/').contains('@')) {
            // legacy ss://base64(method:pass@host:port), ssr://base64(host:port:proto:method:obfs:pass/...)
            val decoded = decodeB64(rest.substringBefore('?').substringBefore('/')) ?: return null
            if (scheme == "ssr") {
                val parts = decoded.substringBefore('/').split(':')
                if (parts.size < 6) return null
                val port = parts[parts.size - 5].toIntOrNull() ?: return null
                return Endpoint(parts.dropLast(5).joinToString(":").removePrefix("[").removeSuffix("]"), port)
            }
            return hostPort(decoded.substringAfterLast('@'))
        }
        return hostPort(rest)
    }

    private fun hostPort(s: String): Endpoint? {
        val auth = s.substringBefore('/').substringBefore('?').substringAfterLast('@')
        val host: String
        val portText: String
        if (auth.startsWith("[")) {
            host = auth.substringAfter('[').substringBefore(']')
            portText = auth.substringAfter("]:", "").takeWhile { it.isDigit() }
        } else {
            host = auth.substringBeforeLast(':', auth)
            portText = auth.substringAfterLast(':', "").takeWhile { it.isDigit() }
        }
        // hysteria2 port hopping "1000-2000,3000": first port
        val port = portText.toIntOrNull() ?: return null
        if (host.isBlank() || port !in 1..65535) return null
        return Endpoint(host, port)
    }

    private fun decodeB64(s: String): String? {
        val clean = s.trim().replace('-', '+').replace('_', '/').trimEnd('=')
        if (clean.isEmpty()) return null
        val padded = clean + "=".repeat((4 - clean.length % 4) % 4)
        return runCatching { String(Base64.getDecoder().decode(padded), Charsets.UTF_8) }.getOrNull()
    }

    private val scrapePatterns = listOf(
        // share links: ...@host:port
        Regex("@(\\[[0-9A-Fa-f:.]+\\]|[A-Za-z0-9][A-Za-z0-9.-]*\\.[A-Za-z0-9-]+|\\d{1,3}(?:\\.\\d{1,3}){3}):(\\d{1,5})"),
        // clash yaml / json: server: x ... port: n
        Regex("\"?server\"?\\s*[:=]\\s*\"?(\\[?[0-9A-Fa-f:.]+\\]?|[A-Za-z0-9][A-Za-z0-9.-]*\\.[A-Za-z]{2,})\"?\\s*[,}\\n ]+\\s*\"?port\"?\\s*[:=]\\s*\"?(\\d{1,5})"),
    )

    /** host:port pairs found in config / cache text (grep output); de-duplicated, loopback and example hosts dropped. */
    fun scrape(text: String, max: Int = 8): List<Endpoint> {
        val out = LinkedHashSet<Endpoint>()
        for (p in scrapePatterns) {
            for (m in p.findAll(text)) {
                val host = m.groupValues[1].removePrefix("[").removeSuffix("]")
                val port = m.groupValues[2].toIntOrNull() ?: continue
                if (port !in 1..65535) continue
                if (host.startsWith("127.") || host == "::1" || host.endsWith("example.com") || host.endsWith("example.net") || host == "localhost") continue
                if (host.contains(':') && !isIp(host)) continue
                if (!host.contains(':') && host.all { it.isDigit() || it == '.' } && !isIp(host)) continue
                out += Endpoint(host, port)
                if (out.size >= max) return out.toList()
            }
        }
        return out.toList()
    }

    private val v4 = Regex("^(25[0-5]|2[0-4]\\d|1?\\d?\\d)(\\.(25[0-5]|2[0-4]\\d|1?\\d?\\d)){3}$")
    private val v6 = Regex("^[0-9A-Fa-f:.]+$")

    fun isIpv4(s: String) = v4.matches(s)

    fun isIpv6(s: String) = s.contains(':') && v6.matches(s) && s.count { it == ':' } in 2..7

    fun isIp(s: String) = isIpv4(s) || isIpv6(s)

    /** settings.conf MARK if it is a plain number (hex or decimal), safe to put in a shell command. */
    fun mark(raw: String): String? = raw.trim().takeIf { it.matches(Regex("^(0[xX][0-9a-fA-F]{1,8}|\\d{1,10})$")) }
}
