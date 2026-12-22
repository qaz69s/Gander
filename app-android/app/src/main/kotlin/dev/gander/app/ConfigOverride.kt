package dev.gander.app

/**
 * 覆写: turns the user's config file (often written for an OpenWrt router) into one gander-tund can run on the phone.
 * Pure Kotlin, no Android types: unit-tested on the JVM (src/test).
 *
 * The source text is kept as-is apart from these edits, line by line, so every output line can be traced back to
 * its source line (for validation messages in the editor):
 *  - global.nfqueue_enable forced to false (honk defaults it to true; the phone engine refuses it);
 *  - global.data_dir forced to [DATA_DIR] (replaced in place, or inserted; a missing global { } is created);
 *  - router-only global keys ([ROUTER_KEYS]: tproxy / eBPF / LAN-WAN capture) removed;
 *  - a top-level datapath { } block (tc / xdp backends, router-only) removed;
 *  - `assets { route: direct }` added when there is no assets block, so subscriptions and geodata download
 *    before any proxy node exists.
 *  - experimental.native_api / clash_api removed (an experimental { } left empty goes too): gander-tund serves the
 *    API itself (settings.conf API= / SECRET=) and binds no native_api listener; in the engine's config database a
 *    changed native_api block or secret is restart-only (the hot import refuses it) and clash_api is refused
 *    outright, so neither belongs in the phone config.
 * Routing rules using pname()/mac() (refused by the phone engine) are commented out.
 * Everything else (groups, dns, routing, subscription) is left as written.
 */
object ConfigOverride {
    const val DATA_DIR = "/data/adb/gander/data"

    /** Global keys that only mean something to dae/honk on a router (tproxy, eBPF, LAN/WAN capture). */
    val ROUTER_KEYS = listOf(
        "lan_interface",
        "wan_interface",
        "tproxy_port",
        "tproxy_port_protect",
        "auto_config_kernel_parameter",
        "so_mark_from_dae",
        "enable_local_tcp_fast_redirect",
    )

    class Result(
        val text: String,
        /** What was changed, in plain Chinese, one line each. */
        val changes: List<String>,
        /** Things left alone that will probably not work on the phone. */
        val warnings: List<String>,
        /** For each output line (index 0 = line 1): its 1-based source line, or 0 for a line the override added. */
        private val origin: IntArray,
    ) {
        /** Source line for 1-based output line [line]; null when that line was added by the override. */
        fun sourceLine(line: Int): Int? = origin.getOrNull(line - 1)?.takeIf { it > 0 }
    }

    private class Line(val text: String, val src: Int)

    /** Per-line structure: brace depth before the line, and the line with its comment and quoted text blanked. */
    private class Scan(val depth: IntArray, val code: List<String>)

    private fun scan(lines: List<String>): Scan {
        val depth = IntArray(lines.size)
        val code = ArrayList<String>(lines.size)
        var d = 0
        for ((i, l) in lines.withIndex()) {
            depth[i] = d
            val sb = StringBuilder(l.length)
            var j = 0
            while (j < l.length) {
                val c = l[j]
                when {
                    c == '#' -> break
                    c == '\'' || c == '"' -> {
                        sb.append(c)
                        j++
                        while (j < l.length && l[j] != c) { sb.append(' '); j++ }
                        if (j < l.length) sb.append(c)
                    }
                    else -> {
                        sb.append(c)
                        if (c == '{') d++ else if (c == '}') d = (d - 1).coerceAtLeast(0)
                    }
                }
                j++
            }
            code += sb.toString()
        }
        return Scan(depth, code)
    }

    /** A top-level `name {` … `}` block: [open] is the line with the keyword, [close] the line where it ends. */
    private class Block(val name: String, val open: Int, val close: Int)

    private val blockStart = Regex("""^\s*([A-Za-z_][A-Za-z0-9_]*)\s*\{""")
    private val keyLine = Regex("""^(\s*)([A-Za-z_][A-Za-z0-9_]*)\s*:""")

    private fun blocks(lines: List<String>, s: Scan): List<Block> {
        val out = ArrayList<Block>()
        var i = 0
        while (i < lines.size) {
            val m = if (s.depth[i] == 0) blockStart.find(s.code[i]) else null
            if (m == null) { i++; continue }
            var j = i
            // the block ends on the first line after which depth is back to 0
            while (j < lines.size) {
                val after = if (j + 1 < lines.size) s.depth[j + 1] else depthAfter(s.code[j], s.depth[j])
                if (after == 0) break
                j++
            }
            out += Block(m.groupValues[1], i, j.coerceAtMost(lines.size - 1))
            i = j + 1
        }
        return out
    }

    private fun depthAfter(code: String, start: Int): Int {
        var d = start
        for (c in code) if (c == '{') d++ else if (c == '}') d = (d - 1).coerceAtLeast(0)
        return d
    }

    private fun unquote(v: String): String {
        val t = v.trim()
        return if (t.length >= 2 && (t[0] == '\'' || t[0] == '"') && t.last() == t[0]) t.substring(1, t.length - 1) else t
    }

    fun apply(source: String): Result {
        val raw = source.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')
        val srcLines = raw.split('\n').let { if (it.size > 1 && it.last().isEmpty()) it.dropLast(1) else it }
        val s = scan(srcLines)
        val bl = blocks(srcLines, s)
        val changes = ArrayList<String>()
        val warnings = ArrayList<String>()

        val global = bl.firstOrNull { it.name == "global" && it.close > it.open }
        val singleLineGlobal = bl.firstOrNull { it.name == "global" && it.close == it.open }
        val datapath = bl.filter { it.name == "datapath" }
        val hasAssets = bl.any { it.name == "assets" }

        val drop = HashSet<Int>()
        val replace = HashMap<Int, String>()
        val removedKeys = LinkedHashSet<String>()
        var dataDirFixed = false
        var dataDirSeen = false
        var nfqFixed = false
        var nfqSeen = false
        var keyIndent: String? = null

        if (global != null) {
            for (i in global.open + 1..global.close) {
                if (s.depth[i] != 1) continue
                val m = keyLine.find(s.code[i]) ?: continue
                val indent = m.groupValues[1]
                val key = m.groupValues[2]
                if (keyIndent == null) keyIndent = indent
                // a key line that also carries a brace keeps the brace: only the `key: value` part goes
                val code = s.code[i]
                val brace = code.indexOfFirst { it == '{' || it == '}' }
                val rest = if (brace >= 0) srcLines[i].substring(brace) else ""
                when {
                    key in ROUTER_KEYS -> {
                        removedKeys += key
                        if (rest.isEmpty()) drop += i else replace[i] = indent + rest
                    }
                    key == "nfqueue_enable" -> {
                        // honk defaults this to true, and the phone engine refuses it: force false
                        nfqSeen = true
                        val valueEnd = if (brace >= 0) brace else code.length
                        val value = unquote(srcLines[i].substring(m.range.last + 1, valueEnd).substringBefore('#'))
                        if (value != "false") {
                            replace[i] = "${indent}nfqueue_enable: false" + (if (rest.isNotEmpty()) " $rest" else "")
                            nfqFixed = true
                        }
                    }
                    key == "data_dir" -> {
                        dataDirSeen = true
                        val valueEnd = if (brace >= 0) brace else code.length
                        val value = unquote(srcLines[i].substring(m.range.last + 1, valueEnd).substringBefore('#'))
                        if (value != DATA_DIR) {
                            replace[i] = "${indent}data_dir: '$DATA_DIR'" + (if (rest.isNotEmpty()) " $rest" else "")
                            dataDirFixed = true
                        }
                    }
                }
            }
        }
        for (b in datapath) for (i in b.open..b.close) drop += i

        // experimental { native_api { … } clash_api { … } }: drop those sub-blocks, and experimental when nothing is left.
        val droppedApis = LinkedHashSet<String>()
        val droppedBlocks = ArrayList<Block>(datapath)
        for (b in bl.filter { it.name == "experimental" && it.close > it.open }) {
            var i = b.open + 1
            while (i < b.close) {
                val m = if (s.depth[i] == 1) blockStart.find(s.code[i]) else null
                val name = m?.groupValues?.get(1)
                if (name != "native_api" && name != "clash_api") { i++; continue }
                var j = i
                while (j < b.close) {
                    val after = if (j + 1 < srcLines.size) s.depth[j + 1] else depthAfter(s.code[j], s.depth[j])
                    if (after <= 1) break
                    j++
                }
                val after = if (j + 1 < srcLines.size) s.depth[j + 1] else 0
                if (j >= b.close || after != 1) {
                    warnings += "experimental.$name 和外层括号写在同一行，没有自动删除，请分行写"
                    i = j + 1
                    continue
                }
                for (k in i..j) drop += k
                droppedApis += name
                i = j + 1
            }
            if (droppedApis.isNotEmpty() && (b.open + 1 until b.close).all { it in drop || s.code[it].isBlank() } &&
                s.code[b.open].trim().matches(Regex("""experimental\s*\{""")) && s.code[b.close].trim() == "}"
            ) {
                for (k in b.open..b.close) drop += k
                droppedBlocks += b
            }
        }

        // The phone engine refuses pname()/mac() rules: comment out whole one-line rules that use them.
        val procRe = Regex("""\b(pname|mac)\s*\(""")
        val found = LinkedHashSet<String>()
        var procCommented = 0
        var procLeft = false
        for (b in bl.filter { it.name == "routing" }) for (i in b.open + 1 until b.close) {
            val hits = procRe.findAll(s.code[i]).map { it.groupValues[1] }.toList()
            if (hits.isEmpty()) continue
            found += hits
            if (s.depth[i] == 1 && s.code[i].contains("->") && !s.code[i].contains('{') && !s.code[i].contains('}')) {
                val ind = srcLines[i].takeWhile { it == ' ' || it == '\t' }
                replace[i] = ind + "# [手机不支持，已停用] " + srcLines[i].trim()
                procCommented++
            } else procLeft = true
        }

        val out = ArrayList<Line>(srcLines.size + 8)
        if (global == null && singleLineGlobal == null) {
            out += Line("global {", 0)
            out += Line("    data_dir: '$DATA_DIR'", 0)
            out += Line("    nfqueue_enable: false", 0)
            out += Line("}", 0)
            out += Line("", 0)
            changes += "补上 global { }，data_dir 设为手机路径"
            if (!hasAssets) {
                out += Line("assets {", 0)
                out += Line("    route: direct", 0)
                out += Line("}", 0)
                out += Line("", 0)
            }
        }
        var skipBlank = false
        for (i in srcLines.indices) {
            if (i in drop) {
                // a removed top-level block takes one following blank line with it
                skipBlank = droppedBlocks.any { it.close == i }
                continue
            }
            if (skipBlank && srcLines[i].isBlank()) { skipBlank = false; continue }
            skipBlank = false
            out += Line(replace[i] ?: srcLines[i], i + 1)
            if (global != null && i == global.open && !dataDirSeen) {
                out += Line((keyIndent ?: "    ") + "data_dir: '$DATA_DIR'", 0)
            }
            if (global != null && i == global.open && !nfqSeen) {
                out += Line((keyIndent ?: "    ") + "nfqueue_enable: false", 0)
            }
            if (global != null && i == global.close && !hasAssets) {
                out += Line("", 0)
                out += Line("assets {", 0)
                out += Line("    route: direct", 0)
                out += Line("}", 0)
            }
        }
        if (global != null && (dataDirFixed || !dataDirSeen)) changes.add(0, "data_dir 改为手机路径")
        if (global != null && (nfqFixed || !nfqSeen)) changes += "关闭 nfqueue（手机不支持）"
        if (removedKeys.isNotEmpty()) changes += "删除路由器专用设置：" + removedKeys.joinToString(", ")
        if (datapath.isNotEmpty()) changes += "删除路由器专用的 datapath 段"
        if (droppedApis.isNotEmpty()) changes += "删除 experimental." + droppedApis.joinToString("/") + "（手机上的 API 由 gander-tund 提供，见 settings.conf）"
        if (!hasAssets) changes += "添加 assets { route: direct }，没有节点时也能下载订阅和规则"
        if (singleLineGlobal != null) warnings += "global { } 写在一行里，没有自动调整，请分行写"

        if (procCommented > 0) changes += "停用手机不支持的 " + found.joinToString("、") { "$it(…)" } + " 分流规则（" + procCommented + " 条，已注释）"
        if (procLeft) warnings += "routing 里还有跨行的 pname/mac 规则没能自动停用，请手动删掉"

        val text = out.joinToString("\n") { it.text } + "\n"
        return Result(text, changes, warnings, IntArray(out.size) { out[it].src })
    }
}
