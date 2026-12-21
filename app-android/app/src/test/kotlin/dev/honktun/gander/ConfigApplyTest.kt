package dev.honktun.gander

import dev.honktun.clarity.ConfigApply.Diag
import dev.honktun.clarity.ConfigApply.Next
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigApplyTest {
    private val a = "a".repeat(64)
    private val b = "B".repeat(64)

    @Test
    fun importOutcome() {
        assertEquals(Next.Done, ConfigApply.afterImport(true, emptyList()))
        // 403 listener_settings_changed, 503, timeouts: no diagnostics -> restart re-imports
        assertEquals(Next.Restart, ConfigApply.afterImport(false, emptyList()))
        // valid but restart-only settings changed
        assertEquals(Next.Restart, ConfigApply.afterImport(false, listOf(Diag("error", "restart-required"), Diag("warning", "x"))))
        // a real error in the file: do not restart for it
        assertEquals(Next.Invalid, ConfigApply.afterImport(false, listOf(Diag("error", "restart-required"), Diag("error", "invalid-config-value"))))
        assertEquals(Next.Restart, ConfigApply.afterImport(false, listOf(Diag("warning", "deprecated"))))
    }

    @Test
    fun pending() {
        assertFalse(ConfigApply.pending(a, a))
        assertFalse(ConfigApply.pending(a, " $a\n"))
        assertFalse(ConfigApply.pending(b, b.lowercase()))
        assertTrue(ConfigApply.pending(a, b))
        assertTrue(ConfigApply.pending(a, null))
        assertTrue(ConfigApply.pending(a, ""))
        // unknown config.dae (missing file, no sha256sum): nothing to push
        assertFalse(ConfigApply.pending(null, a))
        assertFalse(ConfigApply.pending("sha256sum: not found", null))
    }
}
