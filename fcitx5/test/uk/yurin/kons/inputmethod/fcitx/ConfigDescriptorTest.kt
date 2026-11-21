/* SPDX-License-Identifier: GPL-3.0-or-later */
package uk.yurin.kons.inputmethod.fcitx

import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import org.junit.jupiter.api.Test

class ConfigDescriptorTest {
    @Test
    fun stringEnumsKeepNativeValuesTranslationsAndUnknownDescriptorMetadata() {
        val raw = descriptor(
            "Choice",
            "String",
            RawConfig("IsEnum", true),
            RawConfig("DefaultValue", "native-a"),
            RawConfig("Enum", arrayOf(RawConfig("0", "native-a"), RawConfig("1", "native-b"))),
            RawConfig("EnumI18n", arrayOf(RawConfig("0", "标签甲"), RawConfig("1", "标签乙"))),
            RawConfig("FutureConstraint", "preserve this comment", "", arrayOf(RawConfig("nested", "😀"))),
        )
        val parsed = assertIs<ConfigDescriptor.ConfigEnum>(ConfigDescriptor.parse(raw).getOrThrow())
        assertEquals(listOf("native-a", "native-b"), parsed.entries)
        assertEquals(listOf("标签甲", "标签乙"), parsed.entriesI18n)
        assertEquals("native-a", parsed.defaultValue)
        assertSame(raw, parsed.raw)
        assertEquals("preserve this comment", parsed.raw!!["FutureConstraint"].comment)
        assertEquals("😀", parsed.raw!!["FutureConstraint"]["nested"].value)
    }

    @Test
    fun keyAndListConstraintsSurviveParsing() {
        val rawKey = descriptor(
            "Hotkey",
            "Key",
            RawConfig("AllowModifierOnly", true),
            RawConfig("AllowModifierLess", false),
            RawConfig("Tooltip", "Native key syntax"),
        )
        val key = assertIs<ConfigDescriptor.ConfigKey>(ConfigDescriptor.parse(rawKey).getOrThrow())
        assertEquals(true, key.allowModifierOnly)
        assertEquals(false, key.allowModifierLess)
        assertEquals("Native key syntax", key.tooltip)

        val constrain = RawConfig(
            "ListConstrain",
            arrayOf(RawConfig("IntMin", "0"), RawConfig("FutureConstraint", arrayOf(RawConfig("0", "x")))),
        )
        val rawList = descriptor(
            "Numbers",
            "List|Integer",
            RawConfig("DefaultValue", arrayOf(RawConfig("0", "3"), RawConfig("1", "1"))),
            constrain,
        )
        val list = assertIs<ConfigDescriptor.ConfigList>(ConfigDescriptor.parse(rawList).getOrThrow())
        assertEquals(
            listOf(
                ConfigDescriptor.ConfigList.ConfigListValue.IntValue(3),
                ConfigDescriptor.ConfigList.ConfigListValue.IntValue(1),
            ),
            list.defaultValue,
        )
        assertSame(constrain, list.listConstrain)
        assertEquals("x", list.listConstrain!!["FutureConstraint"]["0"].value)
    }

    @Test
    fun nativeTypesWithoutSpecializedEditorsKeepTheirFullTrees() {
        for (type in listOf("Optional|Color", "Version", "I18NString", "FutureNativeType")) {
            val default = RawConfig("DefaultValue", "native comment", "raw value", arrayOf(RawConfig("nested", "中😀")))
            val raw = descriptor("Native", type, default)
            val parsed = assertIs<ConfigDescriptor.ConfigRaw>(ConfigDescriptor.parse(raw).getOrThrow())
            assertEquals(type, parsed.ty.typeName)
            assertSame(default, parsed.defaultValue)
            assertSame(raw, parsed.raw)
        }
        assertIs<ConfigType.Companion.UnknownConfigTypeException>(ConfigType.parse("FutureNativeType").exceptionOrNull())
        val nested = ConfigType.parse("List|List|Integer").getOrThrow()
        assertEquals("List|List|Integer", ConfigType.pretty(nested))
    }

    @Test
    fun customDefinitionsAndStructuredListDefaultsAreRetained() {
        val customName = "Example\$Profile"
        val customDefinition = RawConfig(customName, arrayOf(descriptor("Name", "String")))
        val listDefault = RawConfig("0", "", "", arrayOf(RawConfig("Name", "profile😀")))
        val root = RawConfig(
            arrayOf(
                RawConfig(
                    "Main",
                    arrayOf(
                        descriptor("Profile", customName),
                        descriptor("Profiles", "List|$customName", RawConfig("DefaultValue", arrayOf(listDefault))),
                    ),
                ),
                customDefinition,
            ),
        )
        val parsed = ConfigDescriptor.parseTopLevel(root).getOrThrow()
        val custom = assertIs<ConfigDescriptor.ConfigCustom>(parsed.values[0])
        assertSame(parsed.customTypes[0], custom.customTypeDef)
        assertSame(customDefinition, parsed.customTypes[0].raw)
        assertSame(root, parsed.raw)
        val list = assertIs<ConfigDescriptor.ConfigList>(parsed.values[1])
        val rawDefault = assertIs<ConfigDescriptor.ConfigList.ConfigListValue.RawValue>(list.defaultValue!![0])
        assertSame(listDefault, rawDefault.value)
    }

    @Test
    fun malformedScalarDefaultsAndEmptyDescriptionReturnFailures() {
        val integer = ConfigDescriptor.parse(descriptor("Integer", "Integer", RawConfig("DefaultValue", "2147483648")))
        assertEquals("DefaultValue", assertIs<ConfigDescriptor.Companion.ParseException.BadValue>(integer.exceptionOrNull()).field)
        val boolean = ConfigDescriptor.parse(descriptor("Boolean", "Boolean", RawConfig("DefaultValue", "invalid")))
        assertIs<ConfigDescriptor.Companion.ParseException.BadValue>(boolean.exceptionOrNull())
        assertIs<ConfigDescriptor.Companion.ParseException.NoEnumFound>(
            ConfigDescriptor.parse(descriptor("Enum", "Enum")).exceptionOrNull(),
        )
        assertIs<ConfigDescriptor.Companion.ParseException.BadFormDesc>(
            ConfigDescriptor.parseTopLevel(RawConfig()).exceptionOrNull(),
        )
    }

    @Test
    fun unknownRawNodesRoundTripAndDraftCopiesDoNotMutateTheSource() {
        val raw = RawConfig(
            "root",
            "root comment",
            "root value",
            arrayOf(
                RawConfig("unknown", "native comment", "😀e\u0301", null),
                RawConfig("branch", arrayOf(RawConfig("leaf", "original"))),
                RawConfig("empty", "", "", emptyArray()),
            ),
        )
        val restored = Json.decodeFromString<RawConfig>(Json.encodeToString(raw))
        assertEquals(raw, restored)
        assertNull(restored["unknown"].subItems)
        assertEquals(0, restored["empty"].subItems!!.size)
        val draft = raw.deepCopy()
        assertNotSame(raw.subItems, draft.subItems)
        draft["branch"]["leaf"].value = "edited"
        assertEquals("original", raw["branch"]["leaf"].value)
        assertEquals("😀e\u0301", draft["unknown"].value)
    }

    private fun descriptor(name: String, type: String, vararg fields: RawConfig): RawConfig =
        RawConfig(name, arrayOf(RawConfig("Type", type), *fields))
}
