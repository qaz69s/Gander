package dev.honktun.gander

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL

/** 出口 IP 类型：住宅 / 移动网络 / 商业 / 机房（与 FlClash 的 IpType 一致） */
enum class IpType(val label: String) { Residential("住宅"), Mobile("移动"), Business("商业"), Hosting("机房") }

/** 质量等级：Tor / 滥用记录 = 风险；住宅、移动、商业 = 优；机房 = 普通 */
enum class IpLevel(val label: String) { Good("优"), Normal("普通"), Risky("风险") }

/**
 * 一次出口 IP 质量查询的结果。
 * [native]：true = 原生（ASN 注册国 = IP 定位国），false = 广播，null = 不知道。
 */
data class IpQuality(
    val ip: String,
    val type: IpType,
    val native: Boolean?,
    val geo: String?,          // 定位国家代码，如 HK
    val reg: String?,          // ASN 注册国家代码
    val org: String?,
    val asn: Int?,
    val isProxy: Boolean = false,
    val isVpn: Boolean = false,
    val isTor: Boolean = false,
    val isAbuser: Boolean = false,
    val source: String,
    val at: Long = System.currentTimeMillis(),
) {
    val level: IpLevel
        get() = when {
            isTor || isAbuser -> IpLevel.Risky
            type == IpType.Hosting -> IpLevel.Normal
            else -> IpLevel.Good
        }

    fun toJson(): JSONObject = JSONObject()
        .put("ip", ip).put("type", type.name).put("native", native ?: JSONObject.NULL)
        .put("geo", geo ?: "").put("reg", reg ?: "").put("org", org ?: "").put("asn", asn ?: 0)
        .put("proxy", isProxy).put("vpn", isVpn).put("tor", isTor).put("abuser", isAbuser)
        .put("src", source).put("at", at)

    companion object {
        fun fromJson(o: JSONObject): IpQuality? = try {
            IpQuality(
                ip = o.getString("ip"),
                type = IpType.valueOf(o.getString("type")),
                native = if (o.isNull("native")) null else o.optBoolean("native"),
                geo = o.optString("geo").ifEmpty { null },
                reg = o.optString("reg").ifEmpty { null },
                org = o.optString("org").ifEmpty { null },
                asn = o.optInt("asn").takeIf { it > 0 },
                isProxy = o.optBoolean("proxy"), isVpn = o.optBoolean("vpn"),
                isTor = o.optBoolean("tor"), isAbuser = o.optBoolean("abuser"),
                source = o.optString("src"), at = o.optLong("at"),
            )
        } catch (_: Exception) { null }
    }
}

/**
 * 出口 IP 质量查询，移植自 FlClash（qaz69s/FlClash lib/common/ip_quality.dart）：
 *  1. 经代理（mixed-port / port / socks-port）请求 Cloudflare trace 拿到出口 IP 与定位国家；
 *  2. 免费接口分波次查询，先明确给出类型的来源胜出；
 *     第一波 ip-api.com + ipquery.io + iplocate.io，1 秒后 ipapi.is，再 1 秒后 proxycheck.io。
 *     ip-api / ipquery 只说"不是机房也不是移动"时只当推断的住宅，没有别的来源时才用。
 *  3. 原生 / 广播：FlClash 没有，这里比较 ASN 注册国与 IP 定位国（iplocate / ipapi.is 给出）。
 * 结果按 IP 缓存 6 小时。
 */
object IpQualityLookup {
    private const val TTL = 6 * 3600_000L
    private const val UA = "Gander"

    class Exit(val ip: String, val loc: String?)

    /** 代理入口：优先 mixed-port，其次 port（HTTP），再次 socks-port；都没有就直接请求（靠透明代理接管） */
    fun proxyOf(cfg: JSONObject): Proxy {
        val mixed = cfg.optInt("mixed-port")
        val http = cfg.optInt("port")
        val socks = cfg.optInt("socks-port")
        return when {
            mixed > 0 -> Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", mixed))
            http > 0 -> Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", http))
            socks > 0 -> Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", socks))
            else -> Proxy.NO_PROXY
        }
    }

    suspend fun exitIp(proxy: Proxy): Exit? = withContext(Dispatchers.IO) {
        for (u in listOf("https://www.cloudflare.com/cdn-cgi/trace", "https://1.1.1.1/cdn-cgi/trace")) {
            val body = get(u, proxy, 6000) ?: continue
            val kv = body.lines().mapNotNull { l -> l.indexOf('=').takeIf { it > 0 }?.let { l.substring(0, it) to l.substring(it + 1).trim() } }.toMap()
            val ip = kv["ip"]?.takeIf { it.isNotEmpty() } ?: continue
            return@withContext Exit(ip, kv["loc"]?.takeIf { it.length == 2 && it != "XX" })
        }
        null
    }

    fun cached(ip: String): IpQuality? {
        val s = Prefs.get("ipq.$ip") ?: return null
        val q = try { IpQuality.fromJson(JSONObject(s)) } catch (_: Exception) { null } ?: return null
        return q.takeIf { System.currentTimeMillis() - it.at < TTL }
    }

    /** 最近一次的结果（冷启动先显示） */
    fun last(): IpQuality? = Prefs.get("ipq.last")?.let { cached(it) }

    suspend fun lookup(exit: Exit, force: Boolean = false): IpQuality? {
        if (!force) cached(exit.ip)?.let { return it }
        val q = query(exit) ?: return null
        Prefs.set("ipq.${exit.ip}", q.toJson().toString())
        Prefs.set("ipq.last", exit.ip)
        return q
    }

    // -------------------------------------------------------------------- 查询

    private class Ans(val type: IpType?, val inferred: Boolean, val org: String?, val asn: Int?, val geo: String?, val reg: String?,
                      val proxy: Boolean = false, val vpn: Boolean = false, val tor: Boolean = false, val abuser: Boolean = false, val src: String)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private suspend fun query(exit: Exit): IpQuality? = coroutineScope {
        val ip = exit.ip
        val waves = listOf(
            listOf(::ipApiCom, ::ipQuery, ::ipLocate),
            listOf(::ipApiIs),
            listOf(::proxyCheck),
        )
        val all = ArrayList<kotlinx.coroutines.Deferred<Ans?>>()
        var winner: Ans? = null
        val deadline = System.currentTimeMillis() + 9000
        for ((i, w) in waves.withIndex()) {
            w.forEach { f -> all += async(Dispatchers.IO) { try { f(ip) } catch (_: Exception) { null } } }
            val hedgeEnd = if (i < waves.lastIndex) System.currentTimeMillis() + 1000 else deadline
            winner = waitWinner(all, hedgeEnd)
            if (winner != null) break
        }
        if (winner == null) winner = waitWinner(all, deadline)
        // 再给原生判断 / 组织信息最多 1.5 秒（iplocate 往往与胜出者同一波）
        withTimeoutOrNull(1500) { all.filter { !it.isCompleted }.forEach { it.await() } }
        val done = all.filter { it.isCompleted }.mapNotNull { it.getCompleted() }
        all.forEach { it.cancel() }
        val pick = winner ?: done.firstOrNull { it.type != null } ?: return@coroutineScope null
        val type = pick.type ?: return@coroutineScope null

        val geo = exit.loc ?: done.firstNotNullOfOrNull { it.geo }
        val reg = done.firstNotNullOfOrNull { it.reg }
        val native = if (geo != null && reg != null) geo.equals(reg, true) else null
        IpQuality(
            ip = ip, type = type, native = native, geo = geo, reg = reg,
            org = pick.org ?: done.firstNotNullOfOrNull { it.org },
            asn = pick.asn ?: done.firstNotNullOfOrNull { it.asn },
            isProxy = done.any { it.proxy }, isVpn = done.any { it.vpn },
            isTor = done.any { it.tor }, isAbuser = done.any { it.abuser },
            source = pick.src,
        )
    }

    /** 等到某个来源明确给出类型，或到 [until]；返回胜出者 */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private suspend fun waitWinner(all: List<kotlinx.coroutines.Deferred<Ans?>>, until: Long): Ans? {
        while (true) {
            all.firstOrNull { it.isCompleted && it.getCompleted()?.let { a -> a.type != null && !a.inferred } == true }?.let { return it.getCompleted() }
            val pending = all.filter { !it.isCompleted }
            val left = until - System.currentTimeMillis()
            if (pending.isEmpty() || left <= 0) return null
            withTimeoutOrNull(left) { select<Unit> { pending.forEach { d -> d.onAwait { } } } } ?: return null
        }
    }

    private fun ipApiCom(ip: String): Ans? {
        val j = json("http://ip-api.com/json/$ip?fields=status,countryCode,isp,org,as,mobile,proxy,hosting") ?: return null
        if (j.optString("status") != "success") return null
        val t = pickType(hosting = j.optBoolean("hosting"), mobile = j.optBoolean("mobile"))
        return Ans(t ?: IpType.Residential, t == null, text(j, "org") ?: text(j, "isp"), asn(j.opt("as")), text(j, "countryCode"), null,
            proxy = j.optBoolean("proxy"), src = "ip-api.com")
    }

    private fun ipQuery(ip: String): Ans? {
        val j = json("https://api.ipquery.io/$ip?format=json") ?: return null
        val risk = j.optJSONObject("risk") ?: JSONObject()
        val isp = j.optJSONObject("isp") ?: JSONObject()
        val loc = j.optJSONObject("location") ?: JSONObject()
        val t = pickType(hosting = risk.optBoolean("is_datacenter"), mobile = risk.optBoolean("is_mobile"))
        return Ans(t ?: IpType.Residential, t == null, text(isp, "org") ?: text(isp, "isp"), asn(isp.opt("asn")), text(loc, "country_code"), null,
            proxy = risk.optBoolean("is_proxy"), vpn = risk.optBoolean("is_vpn"), tor = risk.optBoolean("is_tor"), src = "ipquery.io")
    }

    private fun ipLocate(ip: String): Ans? {
        val j = json("https://iplocate.io/api/lookup/$ip") ?: return null
        val pv = j.optJSONObject("privacy") ?: JSONObject()
        val co = j.optJSONObject("company") ?: JSONObject()
        val an = j.optJSONObject("asn") ?: JSONObject()
        return Ans(
            pickType(hosting = pv.optBoolean("is_hosting"), declared = declared(co.opt("type")) ?: declared(an.opt("type"))), false,
            text(co, "name") ?: text(an, "name"), asn(an.opt("asn")), text(j, "country_code"), text(an, "country_code"),
            proxy = pv.optBoolean("is_proxy"), vpn = pv.optBoolean("is_vpn"), tor = pv.optBoolean("is_tor"), abuser = pv.optBoolean("is_abuser"), src = "iplocate.io",
        )
    }

    private fun ipApiIs(ip: String): Ans? {
        val j = json("https://api.ipapi.is/?q=$ip") ?: return null
        val co = j.optJSONObject("company") ?: JSONObject()
        val an = j.optJSONObject("asn") ?: JSONObject()
        val loc = j.optJSONObject("location") ?: JSONObject()
        return Ans(
            pickType(hosting = j.optBoolean("is_datacenter"), mobile = j.optBoolean("is_mobile"), declared = declared(co.opt("type")) ?: declared(an.opt("type"))), false,
            text(co, "name") ?: text(an, "org"), asn(an.opt("asn")), text(loc, "country_code"), text(an, "country")?.takeIf { it.length == 2 },
            proxy = j.optBoolean("is_proxy"), vpn = j.optBoolean("is_vpn"), tor = j.optBoolean("is_tor"), abuser = j.optBoolean("is_abuser"), src = "ipapi.is",
        )
    }

    private fun proxyCheck(ip: String): Ans? {
        val j = json("https://proxycheck.io/v3/$ip") ?: return null
        val st = j.optString("status")
        if (st != "ok" && st != "warning") return null
        val r = j.optJSONObject(ip) ?: return null
        val net = r.optJSONObject("network") ?: JSONObject()
        val det = r.optJSONObject("detections") ?: JSONObject()
        val loc = r.optJSONObject("location") ?: JSONObject()
        val nt = net.optString("type")
        return Ans(
            pickType(hosting = det.optBoolean("hosting") || nt == "Hosting", mobile = nt == "Wireless",
                declared = when (nt) { "Residential" -> IpType.Residential; "Business" -> IpType.Business; else -> null }), false,
            text(net, "organisation") ?: text(net, "provider"), asn(net.opt("asn")), text(loc, "country_code"), null,
            proxy = det.optBoolean("proxy"), vpn = det.optBoolean("vpn"), tor = det.optBoolean("tor"), src = "proxycheck.io",
        )
    }

    private fun pickType(hosting: Boolean, mobile: Boolean = false, declared: IpType? = null): IpType? = when {
        hosting || declared == IpType.Hosting -> IpType.Hosting
        mobile -> IpType.Mobile
        else -> declared
    }

    private fun declared(v: Any?): IpType? = when (v) {
        "isp" -> IpType.Residential
        "business", "education", "government", "banking" -> IpType.Business
        "hosting" -> IpType.Hosting
        else -> null
    }

    private fun text(o: JSONObject, k: String): String? = o.optString(k).takeIf { it.isNotEmpty() && it != "null" }

    private fun asn(v: Any?): Int? {
        val n = when (v) {
            is Int -> v
            is Number -> v.toInt()
            is String -> Regex("\\d+").find(v)?.value?.toIntOrNull()
            else -> null
        }
        return n?.takeIf { it > 0 }
    }

    private fun json(url: String): JSONObject? = get(url, Proxy.NO_PROXY, 7000)?.let { try { JSONObject(it) } catch (_: Exception) { null } }

    private fun get(url: String, proxy: Proxy, timeoutMs: Int): String? {
        var c: HttpURLConnection? = null
        return try {
            c = URL(url).openConnection(proxy) as HttpURLConnection
            c.connectTimeout = timeoutMs
            c.readTimeout = timeoutMs
            c.useCaches = false
            c.setRequestProperty("User-Agent", UA)
            c.setRequestProperty("Accept", "application/json, text/plain")
            if (c.responseCode != 200) null else c.inputStream.use { String(it.readBytes(), Charsets.UTF_8) }
        } catch (_: Exception) {
            null
        } finally {
            try { c?.disconnect() } catch (_: Exception) { }
        }
    }
}
