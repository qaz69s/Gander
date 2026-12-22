package dev.gander.app

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

/**
 * The 诊断 report: one plain-text dump of what the root shell sees (rules, routes, addresses, the path to each
 * node server with honk's fwmark) plus the engine log tail. Everything passes [DiagText.redact]. Blocking.
 */
object Diagnose {
    private const val MAX_NODES = 6

    fun collect(api: HonkApi, settings: Settings, appVersion: String, progress: (String) -> Unit): String {
        val out = StringBuilder()
        fun add(text: String) {
            out.append(DiagText.redact(text)).append('\n')
            progress(out.toString())
        }
        val dir = Su.DIR
        add("Gander 诊断  " + java.time.LocalDateTime.now().withNano(0).toString().replace('T', ' '))
        add("App $appVersion")

        // 1 + 2 + 5: versions, status, rules, routes, addresses
        val tun = settings["TUN"].ifEmpty { "gander0" }.takeIf { it.matches(Regex("[A-Za-z0-9_.-]+")) } ?: "gander0"
        val table = settings["TABLE"].takeIf { it.matches(Regex("\\d+")) } ?: "2024"
        val base = Su.sh(
            """
            echo "== 模块"
            grep -E '^(version|versionCode)=' ${Su.MOD}/module.prop 2>&1
            [ -f ${Su.MOD_UPDATE}/module.prop ] && { echo "待生效:"; grep -E '^(version|versionCode)=' ${Su.MOD_UPDATE}/module.prop; }
            echo "== gander.sh status"
            sh ${Su.SH} status 2>&1; echo "(exit ${'$'}?)"
            [ -f ${Su.NO_AUTOSTART} ] && echo "开机自启: 关"
            [ -f ${Su.RESEED_ERR} ] && { echo "reseed.err:"; head -c 600 ${Su.RESEED_ERR}; echo; }
            echo "config.dae sha: ${'$'}(sha256sum $dir/config.dae 2>/dev/null | cut -c1-12)  applied: ${'$'}(cut -c1-12 ${Su.APPLIED} 2>/dev/null)"
            echo "== settings.conf (无 SECRET)"
            grep -vE '^[[:space:]]*(#|SECRET|${'$'})' ${Su.SETTINGS} 2>&1
            echo "== ip -4 rule"
            ip -4 rule 2>&1
            echo "== ip -6 rule"
            ip -6 rule 2>&1
            echo "== ip -4 route table $table"
            ip -4 route show table $table 2>&1 | head -n 20
            echo "== ip -6 route (all tables, 无 local/fe80/multicast/ff00，最多 80 行)"
            ip -6 route show table all 2>&1 | grep -vE '^(local|fe80|multicast|ff00|anycast)' | head -n 80
            echo "== ip -6 addr (global)"
            ip -6 addr show scope global 2>&1 | grep -E '^[0-9]+:|inet6' | head -n 40
            echo "== ip link $tun"
            ip link show $tun 2>&1 | head -n 3
            echo "== ipv6 内核"
            echo "disable_ipv6(all): ${'$'}(cat /proc/sys/net/ipv6/conf/all/disable_ipv6 2>&1)"
            echo "if_inet6 行数: ${'$'}(cat /proc/net/if_inet6 2>/dev/null | wc -l)"
            """.trimIndent(),
            40,
        )
        add(base.text)

        // 3: node servers
        add("== 节点服务器")
        val endpoints = LinkedHashMap<DiagText.Endpoint, String>()
        try {
            add("gander-tund: " + (runCatching { api.version() }.getOrNull() ?: "?"))
            val nodes = runCatching { api.nodes() }.getOrDefault(emptyMap())
            val leaves = api.groups().flatMap { listOfNotNull(it.leaf, it.selected) }.distinct().filter { id -> nodes[id]?.builtin != true }
            var linkErrors = 0
            for (id in leaves) {
                if (endpoints.size >= MAX_NODES) break
                val name = nodes[id]?.name ?: id
                try {
                    val ep = DiagText.endpoint(api.shareLink(id))
                    if (ep != null && ep !in endpoints) endpoints[ep] = "当前选中: $name"
                } catch (e: Exception) {
                    linkErrors++
                    if (linkErrors <= 3) add("  $name: 取不到地址 (" + ((e as? HttpError)?.code?.let { "HTTP $it" } ?: e.javaClass.simpleName) + ")")
                }
            }
        } catch (e: Exception) {
            add("API 不可用: " + ((e as? HttpError)?.code?.let { "HTTP $it" } ?: e.message ?: e.javaClass.simpleName))
        }
        if (endpoints.isEmpty()) {
            // fallback: host:port literals in config.dae and the engine's state db (cached subscription bodies)
            val raw = Su.sh(
                "cat $dir/config.dae 2>/dev/null | grep -v '^[[:space:]]*#' | grep -aoE '@[^ \"/?#]+:[0-9]+|server\"?[[:space:]]*[:=][^,}]*[,}][^,}]*port\"?[[:space:]]*[:=][[:space:]]*\"?[0-9]+' | head -n 200; " +
                    "for f in $dir/data/state/honk.db $dir/data/state/honk.db-wal; do [ -f \$f ] && grep -aoE '@[^ \"/?#@]+:[0-9]+' \$f | head -n 200; done",
                30,
            ).text
            DiagText.scrape(raw, MAX_NODES).forEach { endpoints[it] = "配置/缓存里找到" }
            if (endpoints.isEmpty()) add("（没有找到节点服务器地址）")
        }

        val mark = DiagText.mark(settings["MARK"])
        add("MARK=" + (mark ?: "(无效: ${settings["MARK"]})"))
        val script = StringBuilder()
        for ((ep, label) in endpoints) {
            val ips: List<InetAddress> = if (DiagText.isIp(ep.host)) {
                listOfNotNull(runCatching { InetAddress.getByName(ep.host) }.getOrNull())
            } else {
                val all = runCatching { InetAddress.getAllByName(ep.host).toList() }.getOrDefault(emptyList())
                listOfNotNull(all.firstOrNull { it is Inet4Address }, all.firstOrNull { it is Inet6Address })
            }
            val portNote = "端口 ${ep.port}"
            script.append("echo; echo ").append(quote("### ${ep.host} $portNote ($label)")).append('\n')
            if (ips.isEmpty()) {
                script.append("echo '  解析失败'\n")
                continue
            }
            if (!DiagText.isIp(ep.host)) script.append("echo ").append(quote("  App 系统 DNS 解析 → ${ips.joinToString { it.hostAddress?.substringBefore('%') ?: "" }}（经 TUN 时可能是 fake-ip）")).append('\n')
            for (addr in ips) {
                val ip = addr.hostAddress?.substringBefore('%')?.takeIf { DiagText.isIp(it) } ?: continue
                val v6 = addr is Inet6Address
                val fam = if (v6) "-6" else "-4"
                val ping = if (v6) "ping6" else "ping"
                script.append("echo '-- $ip'\n")
                if (mark != null) {
                    script.append("ip $fam route get $ip mark $mark 2>&1\n")
                    script.append(
                        """
                        o=${'$'}($ping -c 2 -W 2 -m $mark $ip 2>&1)
                        case "${'$'}o" in *nvalid*|*sage:*|*nknown*option*) echo "($ping 不支持 -m，以下不带 mark，会进 TUN)"; o=${'$'}($ping -c 2 -W 2 $ip 2>&1);; esac
                        echo "${'$'}o" | grep -vE '^${'$'}' | tail -n 4

                        """.trimIndent(),
                    )
                } else {
                    script.append("ip $fam route get $ip 2>&1\n$ping -c 2 -W 2 $ip 2>&1 | tail -n 4\n")
                }
            }
        }
        if (script.isNotEmpty()) add(Su.sh(script.toString(), 20L + endpoints.size * 14L).text)
        add("（TCP 连接测试未做：Android 的 nc 不能打 fwmark）")

        // 4: engine log
        add("")
        add("== 引擎日志 (最后 60 行)")
        add(Su.engineLog(60))
        return out.toString()
    }

    /** Single-quoted shell word. */
    private fun quote(s: String) = "'" + s.replace("'", "'\\''") + "'"
}
