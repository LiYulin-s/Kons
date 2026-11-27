package uk.yurin.wlroots

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import uk.yurin.wlroots.ffm.generated.WlrootsNative

class WlrootsLibraryTest {

    @Test
    fun loadsBundledPrivateWlrootsLibraryAndResolvesVersionSymbols() {
        WlrootsLibrary.load()
        WlrootsLibrary.load()

        val loadedPath = assertNotNull(WlrootsLibrary.loadedLibraryPath())
        assertTrue(loadedPath.fileName.toString() == "libwlroots-0.21.so")
        assertTrue(
            !loadedPath.toString().startsWith("/usr/"),
            "Expected private bundled wlroots library, got system path: $loadedPath",
        )

        assertEquals(0, WlrootsNative.wlr_version_get_major())
        assertEquals(21, WlrootsNative.wlr_version_get_minor())
        assertEquals(0, WlrootsNative.wlr_version_get_micro())
    }
}
