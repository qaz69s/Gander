package dev.gander.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigOverrideTest {
    private fun res(name: String): String =
        javaClass.classLoader!!.getResourceAsStream(name)!!.use { it.readBytes().toString(Charsets.UTF_8) }

    /** Comments and all whitespace dropped, so formatting differences (tabs, spaces after commas) do not count. */
    private fun norm(text: String): List<String> = text.lines().map { line ->
        val sb = StringBuilder()
        var q: Char? = null
        for (c in line) {
            if (q != null) { sb.append(c); if (c == q) q = null; continue }
            if (c == '#') break
            if (c == '\'' || c == '"') q = c
            if (!c.isWhitespace()) sb.append(c)
        }
        sb.toString()
    }.filter { it.isNotEmpty() }

    private fun split(lines: List<String>): Pair<Set<String>, List<String>> {
        val start = lines.indexOf("global{")
        val end = lines.indexOf("}")
        return lines.subList(start + 1, end).toSet() to (lines.subList(0, start) + lines.subList(end, lines.size))
    }

    @Test
    fun routerConfigMatchesHandPortedAndroidConfig() {
        val r = ConfigOverride.apply(res("router-original.dae"))
        // The hand-ported file also dropped the router's pname(...) rules; the override leaves routing alone.
        val got = norm(r.text).filterNot { it.startsWith("pname(") }
        val want = norm(res("router-android.dae"))
        val (gGlobal, gRest) = split(got)
        val (wGlobal, wRest) = split(want)
        assertEquals(wGlobal, gGlobal)
        assertEquals(wRest, gRest)
        // pname rules are commented out (the phone engine refuses them), no warning left
        assertTrue(r.text.contains("# [手机不支持，已停用] pname(dnsmasq, odhcpd,panda-zig,komari-agent) -> direct(must)"))
        assertFalse(r.text.lines().any { it.trimStart().startsWith("pname(") })
        assertTrue(r.changes.any { "pname" in it && "2 条" in it })
        assertTrue(r.warnings.isEmpty())
        assertTrue(r.changes.contains("data_dir 改为手机路径"))
        assertTrue(r.changes.any { it.startsWith("删除路由器专用设置") && "lan_interface" in it && "wan_interface" in it && "tproxy_port" in it && "auto_config_kernel_parameter" in it })
        assertTrue(r.changes.any { it.startsWith("添加 assets") })
        assertTrue(r.changes.any { it.startsWith("删除 experimental.native_api") })
        assertFalse(r.text.contains("experimental"))
        assertFalse(r.text.contains("test-secret"))
        assertTrue(r.text.contains("    nfqueue_enable: false\n"))
        // tabs and the rest of the text survive byte for byte
        assertTrue(r.text.contains("\t  final: direct\n"))
        assertTrue(r.text.contains("    data_dir: '/data/adb/gander/data'\n"))
        assertFalse(r.text.contains("v2ray"))
    }

    @Test
    fun runnableConfigIsLeftUnchanged() {
        val src = res("router-android.dae")
        val r = ConfigOverride.apply(src)
        assertEquals(src.trimEnd('\n') + "\n", r.text)
        assertTrue(r.changes.isEmpty())
        assertTrue(r.warnings.isEmpty())
    }

    @Test
    fun idempotent() {
        val once = ConfigOverride.apply(res("router-original.dae")).text
        val twice = ConfigOverride.apply(once)
        assertEquals(once, twice.text)
        assertTrue(twice.changes.isEmpty())
    }

    @Test
    fun missingGlobalAndAssetsAreAdded() {
        val r = ConfigOverride.apply("routing {\n  fallback: direct\n}\n")
        val n = norm(r.text)
        assertEquals(listOf("global{", "data_dir:'/data/adb/gander/data'", "nfqueue_enable:false", "}", "assets{", "route:direct", "}", "routing{", "fallback:direct", "}"), n)
        assertNull(r.sourceLine(1))
        assertEquals(1, r.sourceLine(10))
        assertEquals(2, r.sourceLine(11))
    }

    @Test
    fun dataDirInsertedWithExistingIndentAndLinesMapBack() {
        val src = "global {\n\tlog_level: info\n\tlan_interface: br-lan # lan\n}\nassets {\n  route: direct\n}\nrouting {\n  fallback: direct\n}\n"
        val r = ConfigOverride.apply(src)
        val lines = r.text.lines()
        assertEquals("global {", lines[0])
        assertEquals("\tdata_dir: '/data/adb/gander/data'", lines[1])
        assertEquals("\tnfqueue_enable: false", lines[2])
        assertEquals("\tlog_level: info", lines[3])
        assertEquals("}", lines[4])
        assertFalse(r.text.contains("lan_interface"))
        assertNull(r.sourceLine(2))
        assertNull(r.sourceLine(3))
        assertEquals(2, r.sourceLine(4))
        assertEquals(4, r.sourceLine(5))
        assertEquals(8, r.sourceLine(9))
        assertEquals(9, r.sourceLine(10))
    }

    @Test
    fun keyLineSharingTheClosingBraceKeepsTheBrace() {
        val r = ConfigOverride.apply("global {\n  data_dir: \"/etc/dae\" }\nassets { route: direct }\n")
        assertEquals("global {\n  nfqueue_enable: false\n  data_dir: '/data/adb/gander/data' }\nassets { route: direct }\n", r.text)
        val r2 = ConfigOverride.apply("global {\n  log_level: info\n  wan_interface: auto }\nassets { route: direct }\n")
        assertEquals("global {\n  data_dir: '/data/adb/gander/data'\n  nfqueue_enable: false\n  log_level: info\n  }\nassets { route: direct }\n", r2.text)
    }

    @Test
    fun datapathBlockRemovedNestedBracesAndQuotesRespected() {
        val src = "global {\n  data_dir: '/data/adb/gander/data'\n  tcp_check_url: 'http://x/{a}#b'\n}\n\ndatapath {\n  backend: tc\n  tun {\n    queues: 2\n  }\n}\n\nassets {\n  route: direct\n}\n"
        val r = ConfigOverride.apply(src)
        assertEquals("global {\n  nfqueue_enable: false\n  data_dir: '/data/adb/gander/data'\n  tcp_check_url: 'http://x/{a}#b'\n}\n\nassets {\n  route: direct\n}\n", r.text)
        assertEquals(listOf("关闭 nfqueue（手机不支持）", "删除路由器专用的 datapath 段"), r.changes)
    }

    @Test
    fun keysInsideNestedBlocksAndCommentsAreNotTouched() {
        val src = "global {\n  data_dir: '/data/adb/gander/data'\n  nfqueue_enable: false\n  # tproxy_port: 1\n}\nassets { route: direct }\ngroup {\n  lan_interface {\n    policy: min\n  }\n}\n"
        val r = ConfigOverride.apply(src)
        assertEquals(src, r.text)
    }

    @Test
    fun nativeApiDroppedOtherExperimentalKept() {
        val base = "global {\n  data_dir: '/data/adb/gander/data'\n  nfqueue_enable: false\n}\nassets { route: direct }\n"
        val src = base + "experimental {\n  native_api {\n    listen: '0.0.0.0:9527'\n    secret: 's'\n  }\n  clash_api { external_controller: '0.0.0.0:9090' }\n  cache_file {\n    enabled: true\n  }\n}\nrouting {\n  fallback: direct\n}\n"
        val r = ConfigOverride.apply(src)
        assertEquals(base + "experimental {\n  cache_file {\n    enabled: true\n  }\n}\nrouting {\n  fallback: direct\n}\n", r.text)
        assertEquals(listOf("删除 experimental.native_api/clash_api（手机上的 API 由 gander-tund 提供，见 settings.conf）"), r.changes)
        // lines after the removed block still map back to the source
        assertEquals(12, r.sourceLine(r.text.lines().indexOf("  cache_file {") + 1))
        assertEquals(ConfigOverride.apply(r.text).text, r.text)
    }

    @Test
    fun experimentalLeftEmptyIsRemovedWithItsBlankLine() {
        val base = "global {\n  data_dir: '/data/adb/gander/data'\n  nfqueue_enable: false\n}\nassets { route: direct }\n"
        val r = ConfigOverride.apply(base + "experimental {\n  native_api {\n    enabled: true\n  }\n}\n\nrouting {\n  fallback: direct\n}\n")
        assertEquals(base + "routing {\n  fallback: direct\n}\n", r.text)
    }

    @Test
    fun crlfAndBom() {
        val r = ConfigOverride.apply("\uFEFFglobal {\r\n  data_dir: /x\r\n}\r\nassets {\r\n route: direct\r\n}\r\n")
        assertEquals("global {\n  nfqueue_enable: false\n  data_dir: '/data/adb/gander/data'\n}\nassets {\n route: direct\n}\n", r.text)
    }
}
