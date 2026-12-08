package com.muimex11.official

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PrivateDnsTest {

    @Test
    fun shellApplyCommandTargetsReportedFailingCommand() {
        assertEquals(
            "settings put global private_dns_mode hostname && " +
                "settings put global private_dns_specifier p2.freedns.controld.com",
            PrivateDnsHelper.buildShellApplyCmd("p2.freedns.controld.com")
        )
    }

    @Test
    fun shellClearCommandResetsModeAndDeletesSpecifier() {
        assertEquals(
            "settings put global private_dns_mode default && " +
                "settings delete global private_dns_specifier",
            PrivateDnsHelper.buildShellClearCmd()
        )
    }

    @Test
    fun validHostsAccepted() {
        listOf(
            "p2.freedns.controld.com",
            "one.one.one.one",
            "dns.google",
            "family-filter-dns.cleanbrowsing.org",
            "x"
        ).forEach { assertTrue("expected valid: $it", PrivateDnsHelper.isValidHost(it)) }
    }

    @Test
    fun hostileOrMalformedHostsRejected() {
        listOf(
            "",
            " ",
            "a b.com",
            "a.com; rm -rf /",
            "a.com && reboot",
            "a|b.com",
            "\$(reboot)",
            "`reboot`",
            "a'b.com",
            "a\"b.com",
            "-leading-dash.com",
            "trailing-dot.",
            null
        ).forEach { assertFalse("expected invalid: $it", PrivateDnsHelper.isValidHost(it)) }
    }

    @Test
    fun serviceHostValidationMatchesKotlinHelper() {
        // The Java UserService repeats the host check server-side; keep both
        // honest about the same inputs (no Android APIs involved).
        listOf("dns.google", "a.com;reboot", "", "x").forEach { host ->
            assertEquals(
                "mismatch for '$host'",
                PrivateDnsHelper.isValidHost(host),
                PrivateDnsService.isValidHost(host)
            )
        }
    }
}
