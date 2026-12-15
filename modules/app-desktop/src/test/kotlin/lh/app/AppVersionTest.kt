package lh.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AppVersionTest {
    @Test fun `window title carries the version`() {
        assertEquals("Lighthouse ${AppVersion.current()}", AppVersion.windowTitle())
        assertTrue(AppVersion.current().isNotBlank())
    }

    @Test fun `falls back to the development marker without a manifest`() {
        // Unit tests run from class directories, so there is no manifest.
        assertEquals(AppVersion.DEV, AppVersion.current())
    }
}
