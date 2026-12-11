package dev.agyremote.app.client

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HostPolicyTest {
    @Test
    fun allowsTailnetAddresses() {
        for (h in listOf("100.64.0.1", "100.100.34.127", "100.127.255.254")) {
            assertTrue(HostPolicy.isAllowed(h), h)
        }
    }

    @Test
    fun rejectsAddressesJustOutsideTailnetRange() {
        for (h in listOf("100.63.255.255", "100.128.0.1", "100.0.0.1", "99.100.34.127")) {
            assertFalse(HostPolicy.isAllowed(h), h)
        }
    }

    @Test
    fun allowsTsNetNamesOnlyOnLabelBoundary() {
        assertTrue(HostPolicy.isAllowed("devbox.tail1234.ts.net"))
        assertTrue(HostPolicy.isAllowed("DEVBOX.TAIL1234.TS.NET"))
        assertFalse(HostPolicy.isAllowed("evil.ts.net.attacker.com"))
        assertFalse(HostPolicy.isAllowed("notts.net"))
        assertFalse(HostPolicy.isAllowed("ts.net"))
    }

    @Test
    fun allowsLoopbackForAdbReverse() {
        for (h in listOf("localhost", "127.0.0.1", "127.8.9.10", "::1", "[::1]")) {
            assertTrue(HostPolicy.isAllowed(h), h)
        }
    }

    @Test
    fun rejectsPublicPrivateAndMalformedHosts() {
        for (h in listOf("", " ", "example.com", "8.8.8.8", "192.168.1.5", "10.0.0.1", "100.100.34", "100.100.34.256", "100.64.0.1.evil.com", "http://100.64.0.1")) {
            assertFalse(HostPolicy.isAllowed(h), h)
        }
    }

    @Test
    fun rejectsIpv4SegmentsWithLeadingZerosBecauseResolversMayReadThemAsOctal() {
        // 100.064.0.1 在十进制下是 tailnet 地址，但有的解析器把 064 当八进制（52），实际连到公网地址
        for (h in listOf("100.064.0.1", "100.64.00.1", "100.64.0.01", "0100.64.0.1", "127.00.0.1", "127.0.0.001")) {
            assertFalse(HostPolicy.isAllowed(h), h)
        }
        assertTrue(HostPolicy.isAllowed("100.64.0.0"))
        assertTrue(HostPolicy.isAllowed("127.0.0.1"))
    }

    @Test
    fun trimsWhitespace() {
        assertTrue(HostPolicy.isAllowed("  100.100.34.127 "))
    }

    @Test
    fun tsNetNamesMustBeValidDnsLabels() {
        // OkHttp 会拒绝这些名字并抛 IllegalArgumentException
        for (h in listOf("a..ts.net", "-a.ts.net", "a-.ts.net", "a_b.ts.net", "a b.ts.net", "${"x".repeat(64)}.ts.net")) {
            assertFalse(HostPolicy.isAllowed(h), h)
        }
        assertTrue(HostPolicy.isAllowed("a.b-c.ts.net"))
        assertTrue(HostPolicy.isAllowed("${"x".repeat(63)}.ts.net"))
    }
}
