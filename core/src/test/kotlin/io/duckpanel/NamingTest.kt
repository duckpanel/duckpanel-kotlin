package io.duckpanel

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NamingTest {
    @Test fun routes() {
        assertEquals("/orders/*", routeName("/orders/8841"))
        assertEquals("/orders/*", routeName("/orders/8841?tab=items"))
        assertEquals("/docs/v1/intro", routeName("/docs/v1/intro#top"))
        assertEquals("/settings/profile", routeName("/settings/profile"))
        assertEquals("/u/*/edit", routeName("/u/3f2a9c1e-8b7d-4c6a-9e5f-1a2b3c4d5e6f/edit"))
        assertEquals("/blog/*/*/my-post", routeName("/blog/2024/12/my-post"))
        assertEquals("/level_1", routeName("/level_1"))
        assertEquals("/", routeName("/"))
        assertEquals("/", routeName("?tab=items"))
    }

    @Test fun identifiers() {
        assertTrue(idLike("8841"))
        assertTrue(idLike("3f2a9c1e-8b7d-4c6a-9e5f-1a2b3c4d5e6f"))
        assertTrue(idLike("9fceb02d0ae598e95dc970b74767f19372d61af8"))
        assertTrue(idLike("abcDEF123456ghiJKL"))
        for (segment in listOf("deadbeefcafe", "report-2024", "level_1", "v1")) assertFalse(idLike(segment))
    }
}
