package uk.yurin.kons.extra.appindicator

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.freedesktop.dbus.types.Variant
import org.junit.jupiter.api.Test

class AppIndicatorTest {
    @Test
    fun selectsBestPixmapAndDecodesBigEndianArgb32() {
        val small = TrayPixmap(16, 16, ByteArray(16 * 16 * 4))
        val target = TrayPixmap(32, 32, ByteArray(32 * 32 * 4))
        val large = TrayPixmap(64, 64, ByteArray(64 * 64 * 4))
        assertEquals(target, SniPixmapDecoder.selectBestPixmap(listOf(small, large, target), targetPx = 28))
        assertEquals(large, SniPixmapDecoder.selectBestPixmap(listOf(small, target, large), targetPx = 128))

        // 2x1 ARGB32: pixel 0 = opaque red (FF, FF, 00, 00), pixel 1 = opaque blue (FF, 00, 00, FF)
        val argb = byteArrayOf(
            0xFF.toByte(), 0xFF.toByte(), 0x00, 0x00,
            0xFF.toByte(), 0x00, 0x00, 0xFF.toByte(),
        )
        val bitmap = SniPixmapDecoder.decodeArgb32Pixmap(TrayPixmap(2, 1, argb))
        assertNotNull(bitmap)
        assertEquals(2, bitmap.width)
        assertEquals(1, bitmap.height)
    }

    @Test
    fun parsesDbusMenuTreeStripsMnemonicsAndCollapsesSeparators() {
        fun menuVariant(id: Int, props: Map<String, Variant<*>>, children: List<Any> = emptyList()): Variant<*> =
            Variant(arrayOf<Any>(id, props, children), "(ia{sv}av)")

        val rawRoot = arrayOf<Any>(
            0,
            emptyMap<String, Variant<*>>(),
            listOf(
                menuVariant(1, mapOf("type" to Variant("separator"))),
                menuVariant(
                    2,
                    mapOf(
                        "label" to Variant("_Open App"),
                        "enabled" to Variant(true),
                        "visible" to Variant(true),
                    ),
                ),
                menuVariant(
                    3,
                    mapOf("label" to Variant("Hidden Item"), "visible" to Variant(false)),
                ),
                menuVariant(4, mapOf("type" to Variant("separator"))),
                menuVariant(5, mapOf("type" to Variant("separator"))),
                menuVariant(
                    6,
                    mapOf(
                        "label" to Variant("A__B _Options"),
                        "toggle-type" to Variant("checkmark"),
                        "toggle-state" to Variant(1),
                    ),
                    listOf(menuVariant(7, mapOf("label" to Variant("_Quit")))),
                ),
                menuVariant(8, mapOf("type" to Variant("separator"))),
            ),
        )

        val nodes = DbusMenuParser.parseLayoutRoot(rawRoot)
        assertEquals(3, nodes.size)
        assertEquals("Open App", nodes[0].label)
        assertTrue(nodes[1].isSeparator)
        assertEquals("A_B Options", nodes[2].label)
        assertEquals("checkmark", nodes[2].toggleType)
        assertEquals(1, nodes[2].toggleState)
        assertEquals(1, nodes[2].children.size)
        assertEquals("Quit", nodes[2].children.single().label)
    }

    @Test
    fun statusNotifierRegistryHandlesRegistrationFormatsAndOwnerVanish() {
        val registry = StatusNotifierRegistry()

        // Format 1: object path only -> uses sender bus name.
        val e1 = registry.registerItem("/StatusNotifierItem", sender = ":1.42")
        assertNotNull(e1)
        assertEquals(":1.42/StatusNotifierItem", e1.key)

        // Duplicate registration returns null.
        assertNull(registry.registerItem("/StatusNotifierItem", sender = ":1.42"))

        // Format 2: well-known bus name only -> defaults to /StatusNotifierItem.
        val e2 = registry.registerItem("org.example.Tray", sender = ":1.99", resolvedOwner = ":1.99")
        assertNotNull(e2)
        assertEquals("org.example.Tray/StatusNotifierItem", e2.key)

        // Format 3: combined service + custom path.
        val e3 = registry.registerItem("org.example.Custom/org/ayatana/NotificationItem/app", sender = ":1.100", resolvedOwner = ":1.100")
        assertNotNull(e3)
        assertEquals("org.example.Custom", e3.service)
        assertEquals("/org/ayatana/NotificationItem/app", e3.objectPath)

        assertTrue(registry.registerHost("org.kde.StatusNotifierHost-123"))
        assertTrue(registry.isHostRegistered)

        // Vanishing owner cleans up all associated items.
        val removed = registry.onNameOwnerVanished("org.example.Tray", ":1.99")
        assertEquals(listOf(e2), removed)
        assertEquals(2, registry.registeredItemKeys.size)

        registry.onNameOwnerVanished("org.kde.StatusNotifierHost-123", "")
        assertFalse(registry.isHostRegistered)
    }
}
