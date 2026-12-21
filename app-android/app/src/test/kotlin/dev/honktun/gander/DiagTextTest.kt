package dev.honktun.gander

import dev.honktun.clarity.DiagText.Endpoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class DiagTextTest {
    @Test
    fun endpoints() {
        assertEquals(Endpoint("1.2.3.4", 443), DiagText.endpoint("vless://0f1e2d3c-1111-2222-3333-444455556666@1.2.3.4:443?security=reality&sni=a.com#HK%201"))
        assertEquals(Endpoint("2001:db8::5", 8443), DiagText.endpoint("trojan://pw@[2001:db8::5]:8443?sni=x#n"))
        assertEquals(Endpoint("hk.example.org", 20000), DiagText.endpoint("hysteria2://secret@hk.example.org:20000/?sni=x"))
        assertEquals(Endpoint("5.6.7.8", 8388), DiagText.endpoint("ss://YWVzLTI1Ni1nY206cGFzcw@5.6.7.8:8388#ss"))
        val legacy = Base64.getEncoder().encodeToString("aes-256-gcm:pass@9.9.9.9:1234".toByteArray())
        assertEquals(Endpoint("9.9.9.9", 1234), DiagText.endpoint("ss://$legacy#x"))
        val vmess = Base64.getEncoder().encodeToString("{\"v\":\"2\",\"add\":\"v.example.org\",\"port\":\"443\",\"id\":\"x\"}".toByteArray())
        assertEquals(Endpoint("v.example.org", 443), DiagText.endpoint("vmess://$vmess"))
        assertNull(DiagText.endpoint("direct"))
    }

    @Test
    fun redaction() {
        val r = DiagText.redact(
            "SECRET=abc123\nfetch https://sub.example.com/api/v1/client/subscribe?token=XYZ failed\n" +
                "node vless://uuid@1.2.3.4:443 id 0f1e2d3c-1111-2222-3333-444455556666 password: hunter2\n" +
                "api http://127.0.0.1:9090 ok\nAuthorization: Bearer tok",
        )
        assertFalse(r.contains("abc123"))
        assertFalse(r.contains("XYZ"))
        assertFalse(r.contains("subscribe"))
        assertFalse(r.contains("hunter2"))
        assertFalse(r.contains("0f1e2d3c"))
        assertFalse(r.contains("1.2.3.4:443"))
        assertFalse(r.contains(" tok"))
        assertTrue(r.contains("https://sub.example.com/***"))
        assertTrue(r.contains("http://127.0.0.1:9090"))
        assertTrue(r.contains("vless://***"))
    }

    @Test
    fun scrapeAndMark() {
        val found = DiagText.scrape("x vless://u@1.2.3.4:443?a  trojan://p@[2001:db8::1]:80 server: 5.5.5.5, port: 99 socks5://127.0.0.1:1080 a@b.example.com:1")
        assertTrue(Endpoint("1.2.3.4", 443) in found)
        assertTrue(Endpoint("2001:db8::1", 80) in found)
        assertTrue(Endpoint("5.5.5.5", 99) in found)
        assertFalse(found.any { it.host.startsWith("127.") || it.host.endsWith("example.com") })
        assertEquals("0x40020000", DiagText.mark("0x40020000"))
        assertNull(DiagText.mark("0x1; reboot"))
        assertTrue(DiagText.isIpv6("2001:db8::1"))
        assertFalse(DiagText.isIp("hk.example.org"))
    }
}
