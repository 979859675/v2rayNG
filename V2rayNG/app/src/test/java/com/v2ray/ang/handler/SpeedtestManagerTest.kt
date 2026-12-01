package com.v2ray.ang.handler

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class SpeedtestManagerTest {

    @Test
    fun `parses the ip_sb shape`() {
        val info = SpeedtestManager.parseEndpointInfo(
            """{"ip":"203.0.113.9","country":"Japan","country_code":"JP"}"""
        )

        assertNotNull(info)
        assertEquals("JP", info!!.country)
        assertEquals("203.0.113.9", info.ipAddress)
    }

    @Test
    fun `parses an ip-api style shape`() {
        val info = SpeedtestManager.parseEndpointInfo(
            """{"query":"198.51.100.4","countryCode":"SG"}"""
        )

        assertNotNull(info)
        assertEquals("SG", info!!.country)
        assertEquals("198.51.100.4", info.ipAddress)
    }

    @Test
    fun `a body without an ip or country yields no endpoint`() {
        // Gson does not throw on stray text; it produces an object with every field null, so the
        // parse must be judged by its fields rather than by an exception.
        val info = SpeedtestManager.parseEndpointInfo("<html>not json</html>")
        assertNull(info)
    }
}
