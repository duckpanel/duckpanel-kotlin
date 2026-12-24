package io.duckpanel

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(DuckpanelInternal::class)
class NamingTest {
    @Test fun endpoints() {
        assertEquals("api.example.com/users/*/orders", endpointName("https://api.example.com/users/8841/orders"))
        assertEquals("api.example.com/v1/users", endpointName("https://API.Example.com/v1/users"))
        assertEquals("api.example.com/a", endpointName("https://api.example.com:443/a"))
        assertEquals("localhost:8080/items/*", endpointName("http://localhost:8080/items/42?x=1#f"))
        assertEquals("localhost/items", endpointName("http://localhost:80/items"))
        assertEquals("api.example.com/x", endpointName("https://u:p@api.example.com/x"))
        assertEquals("api.example.com/orders/*", endpointName("https://api.example.com/orders/3f2a9c1e-8b7d-4c6a-9e5f-1a2b3c4d5e6f"))
        assertEquals("api.example.com/commits/*", endpointName("https://api.example.com/commits/9fceb02d0ae598e95dc970b74767f19372d61af8"))
        assertEquals("api.example.com/files/deadbeefcafe", endpointName("https://api.example.com/files/deadbeefcafe"))
        assertEquals("api.example.com/tokens/*", endpointName("https://api.example.com/tokens/abcDEF123456ghiJKL"))
        assertEquals("api.example.com/v2/report-2024", endpointName("https://api.example.com/v2/report-2024"))
        assertEquals("h.example/", endpointName("https://h.example"))
        assertEquals("h.example/", endpointName("https://h.example?x=1"))
        assertEquals("api.example.com/search", endpointName("https://api.example.com/search?q=1"))
        for (url in listOf("data:x", "ftp://h/x", "not a url", "http:///x")) assertEquals(null, endpointName(url))
    }

    @Test fun routes() {
        assertEquals("/orders/*", routeName("/orders/8841"))
        assertEquals("/orders/*", routeName("/orders/8841?tab=items"))
        assertEquals("/docs/v1/intro", routeName("/docs/v1/intro#top"))
        assertEquals("/settings/profile", routeName("/settings/profile"))
        assertEquals("/u/*/edit", routeName("/u/3f2a9c1e-8b7d-4c6a-9e5f-1a2b3c4d5e6f/edit"))
        assertEquals("/blog/*/*/my-post", routeName("/blog/2024/12/my-post"))
        assertEquals("/level_1", routeName("/level_1"))
        assertEquals("/", routeName("/"))
        assertEquals("/", routeName(""))
        assertEquals("/", routeName("?tab=1"))
        assertEquals("/", routeName("#top"))
        assertEquals("/n/١٢٣٤", routeName("/n/١٢٣٤"))
    }

    @Test fun identifiers() {
        assertTrue(idLike("8841"))
        assertFalse(idLike("١٢٣٤٥٦٧٨٩٠١٢٣٤٥٦"))
        assertTrue(idLike("3f2a9c1e-8b7d-4c6a-9e5f-1a2b3c4d5e6f"))
        assertTrue(idLike("9fceb02d0ae598e95dc970b74767f19372d61af8"))
        assertTrue(idLike("abcDEF123456ghiJKL"))
        for (segment in listOf("deadbeefcafe", "report-2024", "level_1", "v1")) assertFalse(idLike(segment))
    }
}
