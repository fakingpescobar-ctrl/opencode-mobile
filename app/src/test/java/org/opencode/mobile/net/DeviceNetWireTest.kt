package org.opencode.mobile.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceNetWireTest {
    @Test
    fun `formats ipv4 address with prefix`() {
        val value = DeviceNetWire.formatAddress("192.168.1.5", 24)

        assertEquals("192.168.1.5/24", value)
    }

    @Test
    fun `formats ipv6 address with prefix and strips zone`() {
        val value = DeviceNetWire.formatAddress("fe80::1%wlan0", 64)

        assertEquals("fe80::1/64", value)
    }

    @Test
    fun `serializes interfaces and active network`() {
        val snapshot = DeviceNetSnapshot(
            interfaces = listOf(
                NetInterfaceSnapshot(
                    name = "wlan0",
                    up = true,
                    loopback = false,
                    ipv4 = listOf("192.168.1.5/24"),
                    ipv6 = listOf("fe80::2/64"),
                ),
            ),
            active = ActiveNetworkSnapshot(
                interfaceName = "wlan0",
                addresses = listOf("192.168.1.5/24"),
                gateways = listOf("192.168.1.1"),
                dnsServers = listOf("8.8.8.8"),
            ),
            timestamp = 1234L,
        )

        val json = DeviceNetWire.toJson(snapshot)

        assertEquals(1234L, json.getLong("timestamp"))
        val interfaces = json.getJSONArray("interfaces")
        assertEquals(1, interfaces.length())
        val first = interfaces.getJSONObject(0)
        assertEquals("wlan0", first.getString("name"))
        assertTrue(first.getBoolean("up"))
        assertEquals(false, first.getBoolean("loopback"))
        assertEquals("192.168.1.5/24", first.getJSONArray("ipv4").getString(0))
        val active = json.getJSONObject("active")
        assertEquals("wlan0", active.getString("interfaceName"))
        assertEquals("192.168.1.1", active.getJSONArray("gateways").getString(0))
        assertEquals("8.8.8.8", active.getJSONArray("dnsServers").getString(0))
    }

    @Test
    fun `serializes empty interfaces and missing active network`() {
        val snapshot = DeviceNetSnapshot(
            interfaces = emptyList(),
            active = null,
            timestamp = 55L,
        )

        val json = DeviceNetWire.toJson(snapshot)

        assertEquals(0, json.getJSONArray("interfaces").length())
        assertTrue(json.isNull("active"))
        assertNull(json.optJSONObject("active"))
    }
}
