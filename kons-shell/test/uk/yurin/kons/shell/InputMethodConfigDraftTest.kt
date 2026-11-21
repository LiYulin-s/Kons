// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.shell

import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import uk.yurin.kons.inputmethod.fcitx.InputConfigScope
import uk.yurin.kons.inputmethod.fcitx.RawConfig
import uk.yurin.kons.shell.inputmethod.CustomDraft
import uk.yurin.kons.shell.inputmethod.EnumDraft
import uk.yurin.kons.shell.inputmethod.EnumListDraft
import uk.yurin.kons.shell.inputmethod.ExternalDraft
import uk.yurin.kons.shell.inputmethod.InputMethodConfigDraft
import uk.yurin.kons.shell.inputmethod.IntDraft
import uk.yurin.kons.shell.inputmethod.KeyDraft
import uk.yurin.kons.shell.inputmethod.ListDraft
import uk.yurin.kons.shell.inputmethod.ListElementDraft
import uk.yurin.kons.shell.inputmethod.RawDraft
import uk.yurin.kons.shell.inputmethod.BoolDraft
import uk.yurin.kons.shell.inputmethod.externalConfigTarget
import uk.yurin.kons.shell.inputmethod.keyConstraintError
import uk.yurin.kons.shell.inputmethod.validatedEnabledMethods

class InputMethodConfigDraftTest {

    @Test
    fun booleanFieldsWriteNativeTokensAndPreserveUnknownCfgNodes() {
        val draft = draftOf(
            cfg = cfg(
                RawConfig("UnknownRoot", "a comment", "keep me", arrayOf(RawConfig("nested", "😀"))),
                RawConfig("Toggle", "False"),
            ),
            descField("Toggle", "Boolean", RawConfig("Description", "A toggle")),
        )
        val toggle = assertIs<BoolDraft>(draft.fields.single())
        assertEquals("A toggle", toggle.title)
        assertFalse(toggle.value)
        val before = draft.apply()
        assertEquals("False", before["Toggle"].value, "untouched apply keeps the loaded value")
        assertEquals("keep me", before["UnknownRoot"].value)
        assertEquals("a comment", before["UnknownRoot"].comment)
        assertEquals("😀", before["UnknownRoot"]["nested"].value)
        assertContentEquals(listOf("UnknownRoot", "Toggle"), before.subItems!!.map { it.name })

        toggle.value = true
        val applied = draft.apply()
        assertEquals("True", applied["Toggle"].value, "booleans serialize as the native True token")
        assertEquals("😀", applied["UnknownRoot"]["nested"].value)
    }

    @Test
    fun integerConstraintsRejectOutOfRangeDraftsBeforeApply() {
        val draft = draftOf(
            cfg = cfg(RawConfig("PageSize", "5")),
            descField(
                "PageSize", "Integer",
                RawConfig("IntMin", "1"), RawConfig("IntMax", "10"), RawConfig("DefaultValue", "5"),
            ),
        )
        val field = assertIs<IntDraft>(draft.fields.single())
        field.text = "7"
        assertNull(field.validate())
        assertEquals("7", draft.apply()["PageSize"].value)

        field.text = "11"
        assertNotNull(field.validate())
        assertEquals(field, draft.firstInvalid())

        field.text = "0"
        assertNotNull(field.validate())
        field.text = "not-a-number"
        assertNotNull(field.validate())
    }

    @Test
    fun enumFieldsSerializeWireValuesNotTranslatedLabels() {
        val draft = draftOf(
            cfg = cfg(RawConfig("Policy", "All")),
            descField(
                "Policy", "String",
                RawConfig("IsEnum", true),
                RawConfig("Enum", arrayOf(RawConfig("0", "All"), RawConfig("1", "Program"), RawConfig("2", "No"))),
                RawConfig("EnumI18n", arrayOf(RawConfig("0", "全部"), RawConfig("1", "程序"), RawConfig("2", "无"))),
            ),
        )
        val field = assertIs<EnumDraft>(draft.fields.single())
        assertEquals("全部", field.currentLabel, "labels come from EnumI18n")
        field.value = "Program"
        val applied = draft.apply()
        assertEquals("Program", applied["Policy"].value, "the wire value is stored, not the label")
        field.value = "程序"
        assertNotNull(field.validate(), "labels are rejected as values")
    }

    @Test
    fun enumListsKeepWireOrderAndMembership() {
        val draft = draftOf(
            cfg = cfg(
                RawConfig("Order", arrayOf(
                    RawConfig("0", "keep enum comment", "Program", arrayOf(RawConfig("Future", "keep"))),
                    RawConfig("1", "All"),
                )),
            ),
            descField(
                "Order", "List|Enum",
                RawConfig("Enum", arrayOf(RawConfig("0", "All"), RawConfig("1", "Program"), RawConfig("2", "No"))),
            ),
        )
        val field = assertIs<EnumListDraft>(draft.fields.single())
        field.move(1, -1)
        val applied = draft.apply()
        assertEquals(listOf("All", "Program"), applied["Order"].subItems!!.map { it.value })
        assertEquals(listOf("0", "1"), applied["Order"].subItems!!.map { it.name })
        assertEquals("keep enum comment", applied["Order"]["1"].comment)
        assertEquals("keep", applied["Order"]["1"]["Future"].value)

        field.add("No")
        field.remove(0)
        assertEquals(listOf("Program", "No"), draft.apply()["Order"].subItems!!.map { it.value })
    }

    @Test
    fun keyFieldsEnforceNativeModifierConstraints() {
        val draft = draftOf(
            cfg = cfg(RawConfig("Trigger", "Control+space")),
            descField(
                "Trigger", "Key",
                RawConfig("AllowModifierOnly", true), RawConfig("AllowModifierLess", true),
            ),
        )
        val field = assertIs<KeyDraft>(draft.fields.single())
        field.text = "Shift_L"
        assertNull(field.validate())
        field.text = "space"
        assertNull(field.validate())
        field.text = "Control+Alt+Return"
        assertNull(field.validate())
        field.text = "Control+"
        assertNotNull(field.validate())
    }

    @Test
    fun keyConstraintDefaultsRejectBareAndModifierOnlyKeys() {
        // Native KeyConstrain defaults: modifiers required, modifier keys alone rejected.
        assertNotNull(keyConstraintError("space", allowModifierOnly = false, allowModifierLess = false))
        assertNotNull(keyConstraintError("Shift_L", allowModifierOnly = false, allowModifierLess = true))
        assertNull(keyConstraintError("Control+space", allowModifierOnly = false, allowModifierLess = false))
        assertNull(keyConstraintError("Shift_L", allowModifierOnly = true, allowModifierLess = true))
        assertNotNull(keyConstraintError("Meta_L", allowModifierOnly = true, allowModifierLess = false))
        assertNull(keyConstraintError("Control+Meta_L", allowModifierOnly = true, allowModifierLess = false))
        assertNotNull(keyConstraintError("Control+", allowModifierOnly = true, allowModifierLess = true))
        assertNull(keyConstraintError("", allowModifierOnly = false, allowModifierLess = false))
    }

    @Test
    fun listFieldsReplaceOnlyNumericChildrenAndKeepTheRest() {
        val draft = draftOf(
            cfg = cfg(
                RawConfig(
                    "TriggerKeys",
                    arrayOf(
                        RawConfig("0", "Control+space"),
                        RawConfig("1", "keep this comment", "Zenkaku_Hankaku", arrayOf(RawConfig("Future", "keep"))),
                        RawConfig("TrailingNote", "engine owned", "unknown", arrayOf(RawConfig("deep", "1"))),
                    ),
                ),
            ),
            descField(
                "TriggerKeys", "List|Key",
                RawConfig(
                    "ListConstrain",
                    arrayOf(RawConfig("AllowModifierOnly", true), RawConfig("AllowModifierLess", true)),
                ),
            ),
        )
        val field = assertIs<ListDraft>(draft.fields.single())
        assertEquals(2, field.elements.size)
        field.move(1, -1)
        field.remove(1)
        field.add()
        (field.elements.last() as ListElementDraft.KeyElement).text = "Alt+space"
        val applied = draft.apply()
        val items = applied["TriggerKeys"].subItems!!
        assertEquals(listOf("0", "1", "TrailingNote"), items.map { it.name })
        assertEquals(listOf("Zenkaku_Hankaku", "Alt+space"), items.take(2).map { it.value })
        assertEquals("keep this comment", items[0].comment)
        assertEquals("keep", items[0]["Future"].value)
        assertEquals("unknown", items[2].value)
        assertEquals("engine owned", items[2].comment)
        assertEquals("1", items[2]["deep"].value)
    }

    @Test
    fun listConstrainRulesValidateEachElement() {
        val draft = draftOf(
            cfg = cfg(
                RawConfig("Sizes", arrayOf(RawConfig("0", "1"), RawConfig("1", "3"))),
            ),
            descField(
                "Sizes", "List|Integer",
                RawConfig("ListConstrain", arrayOf(RawConfig("IntMin", "0"), RawConfig("IntMax", "10"))),
            ),
        )
        val field = assertIs<ListDraft>(draft.fields.single())
        assertNull(field.validate())
        (field.elements[0] as ListElementDraft.IntElement).text = "99"
        assertNotNull(field.validate(), "IntMin/IntMax from ListConstrain apply per element")
        (field.elements[0] as ListElementDraft.IntElement).text = "4"
        assertNull(field.validate())
        assertEquals(listOf("4", "3"), draft.apply()["Sizes"].subItems!!.map { it.value })
    }

    @Test
    fun customGroupsRecurseIntoTheirOwnDefinition() {
        val draft = draftOf(
            cfg = cfg(RawConfig("Behavior", arrayOf(RawConfig("DefaultPageSize", "5")))),
            descField("Behavior", "GlobalConfig\$Behavior\$BehaviorConfig"),
            custom = listOf(
                RawConfig(
                    "GlobalConfig\$Behavior\$BehaviorConfig",
                    arrayOf(
                        descField(
                            "DefaultPageSize", "Integer",
                            RawConfig("IntMin", "1"), RawConfig("IntMax", "10"),
                            RawConfig("DefaultValue", "5"),
                        ),
                    ),
                ),
            ),
        )
        val group = assertIs<CustomDraft>(draft.fields.single())
        val pageSize = assertIs<IntDraft>(group.fields.single())
        pageSize.text = "8"
        val applied = draft.apply()
        assertEquals("8", applied["Behavior"]["DefaultPageSize"].value)
        pageSize.text = "30"
        assertNotNull(draft.firstInvalid())
    }

    @Test
    fun unsupportedNativeTypesKeepAndEditTheirRawTree() {
        val draft = draftOf(
            cfg = cfg(
                RawConfig(
                    "Color", "#112233", "", arrayOf(
                        RawConfig("Alpha", "255"),
                        RawConfig("EngineOwned", "do-not-flatten"),
                    ),
                ),
            ),
            descField("Color", "Color", RawConfig("Description", "Accent color")),
        )
        val field = assertIs<RawDraft>(draft.fields.single())
        assertEquals("Accent color", field.title)
        val tree = assertNotNull(field.tree)
        assertEquals("Alpha", tree.children[0].name)
        tree.value = "#445566"
        val applied = draft.apply()
        assertEquals("#445566", applied["Color"].value)
        assertEquals("do-not-flatten", applied["Color"]["EngineOwned"].value)
        assertEquals("255", applied["Color"]["Alpha"].value)
    }

    @Test
    fun absentFieldsAreNotCreatedByUntouchedApplies() {
        val draft = draftOf(
            cfg = cfg(RawConfig("Known", "1")),
            descField("Known", "String"),
            descField("Absent", "Integer", RawConfig("DefaultValue", "42")),
            descField("AbsentList", "List|String"),
        )
        val applied = draft.apply()
        assertNull(applied.findByName("Absent"), "an untouched absent option stays absent")
        assertNull(applied.findByName("AbsentList"), "an untouched absent list stays absent")
        val absent = assertIs<IntDraft>(draft.fields[1])
        absent.text = "9"
        assertEquals("9", draft.apply()["Absent"].value, "editing an absent field writes it")
    }

    @Test
    fun applyClonesTheWholeConfigTreeWithoutMutatingTheSource() {
        val cfg = cfg(
            RawConfig("Toggle", "False"),
            RawConfig("Group", arrayOf(RawConfig("Inner", "a"))),
        )
        val draft = draftOf(
            cfg = cfg,
            descField("Toggle", "Boolean"),
            descField("Group", "Form\$Group\$GroupConfig"),
            custom = listOf(
                RawConfig("Form\$Group\$GroupConfig", arrayOf(descField("Inner", "String"))),
            ),
        )
        (draft.fields[0] as BoolDraft).value = true
        val applied = draft.apply()
        assertEquals("False", cfg["Toggle"].value, "the source cfg is never mutated")
        assertEquals("True", applied["Toggle"].value)
        assertEquals("a", applied["Group"]["Inner"].value)
        applied["Group"]["Inner"].value = "changed"
        assertEquals("a", cfg["Group"]["Inner"].value)
    }

    @Test
    fun externalFieldsNeverWriteBackAndOnlyKnownUrisRoute() {
        val draft = draftOf(
            cfg = cfg(RawConfig("Punctuation", "", "engine state", arrayOf(RawConfig("x", "y")))),
            descField(
                "Punctuation", "External",
                RawConfig("External", "fcitx://config/addon/punctuation/punctuationmap/zh_CN"),
                RawConfig("DefaultValue", ""),
            ),
        )
        val field = assertIs<ExternalDraft>(draft.fields.single())
        assertEquals(
            "fcitx://config/addon/punctuation/punctuationmap/zh_CN", field.uri,
        )
        val applied = draft.apply()
        assertEquals("engine state", applied["Punctuation"].value)
        assertEquals("y", applied["Punctuation"]["x"].value)

        val chttrans = externalConfigTarget("fcitx://config/addon/chttrans")
        assertNotNull(chttrans)
        assertEquals(InputConfigScope.Addon, chttrans.scope)
        assertEquals("chttrans", chttrans.name)

        val punctuation = externalConfigTarget("fcitx://config/addon/punctuation/punctuationmap/zh_CN")
        assertNotNull(punctuation)
        assertEquals(InputConfigScope.Subconfig, punctuation.scope)
        assertEquals("punctuation", punctuation.name)
        assertEquals("punctuationmap/zh_CN", punctuation.path)

        assertNull(externalConfigTarget("fcitx://config/addon/pinyin/dictmanager"))
        assertNull(externalConfigTarget("fcitx://config/addon/pinyin/customphrase"))
        assertNull(externalConfigTarget("fcitx://config/addon/quickphrase/editor"))
        assertNull(externalConfigTarget("file:///etc/passwd"))
    }

    @Test
    fun fieldsWithoutDescriptionsFallBackToTheirOptionName() {
        val draft = draftOf(
            cfg = cfg(RawConfig("CamelCaseOption", "x")),
            descField("CamelCaseOption", "String", RawConfig("Description", "")),
        )
        assertEquals("CamelCaseOption", draft.fields.single().title)
    }

    @Test
    fun enabledEngineUpdatesRejectEmptyListsAndDuplicates() {
        assertNull(validatedEnabledMethods(emptyList()))
        assertEquals(listOf("keyboard-us", "pinyin"), validatedEnabledMethods(listOf("keyboard-us", "pinyin")))
        assertEquals(listOf("pinyin"), validatedEnabledMethods(listOf("pinyin", "pinyin")))
    }

    @Test
    fun customListEditsKeepUnknownChildrenAndNewEntriesUseNativeDefaults() {
        val draft = draftOf(
            cfg(RawConfig("Rules", arrayOf(RawConfig("0", "original comment", "", arrayOf(
                RawConfig("Known", "old"), RawConfig("Future", arrayOf(RawConfig("nested", "keep"))),
            ))))),
            descField("Rules", "List|Form\$Entry\$EntryConfig"),
            custom = listOf(RawConfig("Form\$Entry\$EntryConfig", arrayOf(
                descField("Known", "String", RawConfig("DefaultValue", "new")),
                descField("Enabled", "Boolean", RawConfig("DefaultValue", "True")),
                descField("Keys", "List|Key", RawConfig("DefaultValue", arrayOf(RawConfig("0", "Control+space")))),
                descField("Modes", "List|Enum",
                    RawConfig("Enum", arrayOf(RawConfig("0", "All"), RawConfig("1", "Program"))),
                    RawConfig("DefaultValue", arrayOf(RawConfig("0", "Program")))),
            ))),
        )
        val field = assertIs<ListDraft>(draft.fields.single())
        val first = assertIs<ListElementDraft.CustomElement>(field.elements.single())
        assertIs<uk.yurin.kons.shell.inputmethod.StringDraft>(first.fields[0]).text = "changed"
        field.add()
        val result = draft.apply()["Rules"]
        assertEquals("original comment", result["0"].comment)
        assertEquals("keep", result["0"]["Future"]["nested"].value)
        assertEquals("changed", result["0"]["Known"].value)
        assertEquals("True", result["1"]["Enabled"].value)
        assertEquals("Control+space", result["1"]["Keys"]["0"].value)
        assertEquals("Program", result["1"]["Modes"]["0"].value)
        assertNull(result["0"].findByName("Keys"))
        assertNull(result["0"].findByName("Modes"))
    }

    @Test
    fun absentBooleanShowsItsNativeDefaultWithoutWritingItImplicitly() {
        val draft = draftOf(cfg(), descField("Enabled", "Boolean", RawConfig("DefaultValue", "True")))
        val field = assertIs<BoolDraft>(draft.fields.single())
        assertTrue(field.value)
        assertNull(draft.apply().findByName("Enabled"))
        field.value = false
        assertEquals("False", draft.apply()["Enabled"].value)
    }

    @Test
    fun nestedListsApplyTheirInnerNativeConstraints() {
        val draft = draftOf(
            cfg(RawConfig("Rows", arrayOf(RawConfig("0", arrayOf(RawConfig("0", "3")))))),
            descField("Rows", "List|List|Integer", RawConfig("ListConstrain", arrayOf(
                RawConfig("ListConstrain", arrayOf(RawConfig("IntMin", "1"), RawConfig("IntMax", "5"))),
            ))),
        )
        val outer = assertIs<ListDraft>(draft.fields.single())
        val nested = assertIs<ListElementDraft.NestedListElement>(outer.elements.single())
        val inner = assertIs<ListDraft>(nested.field)
        val value = assertIs<ListElementDraft.IntElement>(inner.elements.single())
        value.text = "7"
        assertNotNull(draft.firstInvalid())
        value.text = "4"
        assertNull(draft.firstInvalid())
        assertEquals("4", draft.apply()["Rows"]["0"]["0"].value)
    }

    @Test
    fun rawNativeTreesCanAddAndRemoveChildrenWithoutFlatteningUnknownData() {
        val draft = draftOf(
            cfg(RawConfig("Optional", "retained comment", "", arrayOf(RawConfig("Future", "keep")))),
            descField("Optional", "Optional"),
        )
        val raw = assertIs<RawDraft>(draft.fields.single())
        val child = raw.tree.addChild()
        child.name = "Value"
        child.value = "enabled"
        assertNull(draft.firstInvalid())
        assertEquals("keep", draft.apply()["Optional"]["Future"].value)
        assertEquals("enabled", draft.apply()["Optional"]["Value"].value)
        assertEquals("retained comment", draft.apply()["Optional"].comment)
        child.name = "Future"
        assertNotNull(draft.firstInvalid())
        raw.tree.children.remove(child)
        assertNull(draft.firstInvalid())
        assertNull(draft.apply()["Optional"].findByName("Value"))
    }

    private fun cfg(vararg items: RawConfig) = RawConfig("cfg", arrayOf(*items))

    private fun descField(name: String, type: String, vararg extra: RawConfig) =
        RawConfig(name, arrayOf(RawConfig("Type", type), *extra))

    private fun draftOf(
        cfg: RawConfig,
        vararg fields: RawConfig,
        custom: List<RawConfig> = emptyList(),
    ): InputMethodConfigDraft {
        val desc = RawConfig(
            "desc",
            arrayOf(
                RawConfig("TestForm", arrayOf(*fields)),
                *custom.toTypedArray(),
            ),
        )
        return InputMethodConfigDraft.of(cfg, desc).getOrThrow()
    }
}
