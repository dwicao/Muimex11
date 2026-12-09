package com.muimex11.official

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PrivilegedRouterTest {

    private fun kinds(cmd: String): List<PrivilegedRouter.Kind>? =
        PrivilegedRouter.plan(cmd)?.map { it.kind }

    @Test
    fun pureSettingsPutChainIsRouted() {
        assertEquals(
            listOf(
                PrivilegedRouter.Kind.Put("global", "private_dns_mode", "hostname"),
                PrivilegedRouter.Kind.Put("global", "private_dns_specifier", "p2.freedns.controld.com")
            ),
            kinds("settings put global private_dns_mode hostname && settings put global private_dns_specifier p2.freedns.controld.com")
        )
    }

    @Test
    fun settingsDeleteRoutesWithNullValue() {
        assertEquals(
            listOf(PrivilegedRouter.Kind.Put("global", "private_dns_specifier", null)),
            kinds("settings delete global private_dns_specifier")
        )
    }

    @Test
    fun quotedValueWithSpaceIsSingleToken() {
        assertEquals(
            listOf(PrivilegedRouter.Kind.Put("secure", "some_key", "a b")),
            kinds("settings put secure some_key \"a b\"")
        )
    }

    @Test
    fun killAllExactRoutes() {
        assertEquals(listOf(PrivilegedRouter.Kind.KillAll), kinds("cmd activity kill-all"))
    }

    @Test
    fun killAllCombinedWithPlainSegmentRoutes() {
        assertEquals(
            listOf(PrivilegedRouter.Kind.KillAll, PrivilegedRouter.Kind.Shell("pm trim-caches 256G")),
            kinds("cmd activity kill-all && pm trim-caches 256G")
        )
    }

    @Test
    fun forceStopChainRoutesWithSemicolonSeparators() {
        val plan = PrivilegedRouter.plan("am force-stop com.a.b; am force-stop com.c.d")
        assertEquals(
            listOf(
                PrivilegedRouter.Kind.ForceStop("com.a.b"),
                PrivilegedRouter.Kind.ForceStop("com.c.d")
            ),
            plan?.map { it.kind }
        )
        assertEquals(';', plan!![1].sepBefore)
    }

    @Test
    fun separatorsAreRecorded() {
        val plan = PrivilegedRouter.plan("settings put global a 1; settings put global b 2 && settings put global c 3")
        assertEquals(listOf(';', ';', '&'), plan!!.map { it.sepBefore })
    }

    @Test
    fun readOnlyGetsStayLegacy() {
        assertNull(kinds("settings get global private_dns_mode"))
        assertNull(kinds("settings get global a && settings get global b"))
    }

    @Test
    fun complexScriptsStayLegacy() {
        listOf(
            "dumpsys activity | grep top",
            "settings put global a 1 > /dev/null",
            "{ settings put global a 1; true; } && echo done",
            "cd /sdcard && settings put global a 1",
            "export X=1 && settings put global a 1",
            "settings put global a 1 &&",
            "settings put global a \"unterminated",
            "echo $(settings put global a 1)",
            "settings put global a 1 & echo bg",
            "settings put global a 1\necho newline"
        ).forEach { assertNull("expected legacy for: $it", kinds(it)) }
    }

    @Test
    fun dollarValuesStayLegacy() {
        assertNull(kinds("settings put global low_power_trigger_level \$v"))
        assertNull(kinds("settings put global a \$v && settings put global b 1"))
    }

    @Test
    fun multiTokenPutValueStaysShellSegment() {
        // Not an exact 5-token put: planned as Shell when mixed with a gated
        // step, and legacy (null) when alone.
        assertNull(kinds("settings put global x a b"))
        val mixed = kinds("settings put global x a b && settings put global y 1")
        assertTrue(mixed?.first() is PrivilegedRouter.Kind.Shell)
        assertEquals(PrivilegedRouter.Kind.Put("global", "y", "1"), mixed?.last())
    }

    @Test
    fun plainCommandsAloneStayLegacy() {
        assertNull(kinds("pm trim-caches 256G"))
        assertNull(kinds("dumpsys battery"))
        assertNull(kinds("sh -c 'echo hi'"))
    }

    @Test
    fun tokenizeHonorsQuotesAndEscapes() {
        assertEquals(listOf("a", "b c", "d\"e"), PrivilegedRouter.tokenize("a \"b c\" d\\\"e"))
        assertNull(PrivilegedRouter.tokenize("\"unterminated"))
    }
}
