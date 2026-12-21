package io.duckpanel

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class EndpointTest {
    @Test fun resolution() {
        assertEquals("https://ingest.duckpanel.io", Duckpanel.DEFAULT_ENDPOINT)
        assertEquals(Duckpanel.DEFAULT_ENDPOINT, resolveEndpoint())
        for (value in listOf(null, "", "   ")) assertEquals(Duckpanel.DEFAULT_ENDPOINT, resolveEndpoint(value))
        val base = "https://ingest.acme.dev"
        assertEquals(base, resolveEndpoint(base))
        assertEquals(base, resolveEndpoint("$base///"))
        assertEquals("http://localhost:8090/duckpanel", resolveEndpoint("http://localhost:8090/duckpanel/"))
        for (value in listOf("ftp://x.example", "x.example", "https://x.example/?a=1", "https://x.example/#f", 42, "http:///bad")) {
            val warnings = mutableListOf<String>()
            assertNull(resolveEndpoint(value, warnings::add))
            assertEquals(listOf("duckpanel: invalid endpoint; expected an http(s) base URL without query or fragment"), warnings)
        }
    }
}
