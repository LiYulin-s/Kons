package uk.yurin.kons.shell

import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.junit.jupiter.api.Test
import uk.yurin.kons.apps.XdgDirs
import uk.yurin.kons.shell.applications.iconThemeOverride

class IconThemeOverrideTest {
    private fun dirs(env: Map<String, String>) = XdgDirs(env + ("HOME" to "/nonexistent-home"))

    @Test
    fun shellIconThemeOverrideIgnoresBlankValues() {
        assertEquals("Custom", iconThemeOverride(dirs(mapOf("KONS_ICON_THEME" to "Custom"))))
        assertNull(iconThemeOverride(dirs(mapOf("KONS_ICON_THEME" to "  "))))
        assertNull(iconThemeOverride(dirs(emptyMap())))
    }
}
