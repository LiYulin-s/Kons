/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 *
 * Kons modification (2026-11-14): retained core/FcitxEvent.kt's typed payloads;
 * removed the ordinal event factory, unchecked JNI arrays and integer enum
 * lookup. Documented Unicode units; these payloads are not a wire protocol.
 */
package uk.yurin.kons.inputmethod.fcitx

import uk.yurin.kons.inputmethod.KeyStates
import uk.yurin.kons.inputmethod.KeySym

/** Local Fcitx payloads; transport context, generations and ordering are separate. */
sealed class FcitxEvent<T>(open val data: T) {
    data class CandidateListEvent(override val data: Data) :
        FcitxEvent<CandidateListEvent.Data>(data) {
        data class Data(val total: Int = -1, val candidates: Array<CandidateWord> = emptyArray()) {
            override fun toString(): String =
                "total=$total, candidates=[${candidates.joinToString(limit = 5)}]"

            override fun equals(other: Any?): Boolean {
                if (this === other) return true
                if (javaClass != other?.javaClass) return false

                other as Data

                if (total != other.total) return false
                if (!candidates.contentEquals(other.candidates)) return false

                return true
            }

            override fun hashCode(): Int {
                var result = total
                result = 31 * result + candidates.contentHashCode()
                return result
            }
        }
    }

    data class CommitStringEvent(override val data: Data) :
        FcitxEvent<CommitStringEvent.Data>(data) {
        /** [cursor] is a Unicode scalar offset in [text], or -1 for its end. */
        data class Data(val text: String, val cursor: Int)
    }

    data class ClientPreeditEvent(override val data: FormattedText) :
        FcitxEvent<FormattedText>(data) {
        override fun toString(): String = "ClientPreeditEvent('$data', ${data.cursor})"
    }

    data class InputPanelEvent(override val data: Data) : FcitxEvent<InputPanelEvent.Data>(data) {
        data class Data(
            val preedit: FormattedText,
            val auxUp: FormattedText,
            val auxDown: FormattedText,
            val tabs: Array<CandidateAction>
        ) {
            constructor() : this(
                FormattedText.Empty,
                FormattedText.Empty,
                FormattedText.Empty,
                emptyArray()
            )

            override fun equals(other: Any?): Boolean {
                if (this === other) return true
                if (javaClass != other?.javaClass) return false

                other as Data

                if (preedit != other.preedit) return false
                if (auxUp != other.auxUp) return false
                if (auxDown != other.auxDown) return false
                if (!tabs.contentEquals(other.tabs)) return false

                return true
            }

            override fun hashCode(): Int {
                var result = preedit.hashCode()
                result = 31 * result + auxUp.hashCode()
                result = 31 * result + auxDown.hashCode()
                result = 31 * result + tabs.contentHashCode()
                return result
            }
        }
    }

    data class ReadyEvent(override val data: Unit = Unit) : FcitxEvent<Unit>(data) {
        override fun toString(): String = "ReadyEvent"
    }

    data class KeyEvent(override val data: Data) : FcitxEvent<KeyEvent.Data>(data) {
        data class Data(
            val sym: KeySym,
            val states: KeyStates,
            /** A complete Unicode code point, not a UTF-16 char; zero if absent. */
            val unicode: Int,
            val up: Boolean,
            /** Native callback timestamp in milliseconds, retaining its 32-bit representation. */
            val timestamp: Int
        )
    }

    data class IMChangeEvent(override val data: InputMethodEntry) :
        FcitxEvent<InputMethodEntry>(data)

    data class StatusAreaEvent(override val data: Data) : FcitxEvent<StatusAreaEvent.Data>(data) {
        data class Data(val actions: Array<Action>, val im: InputMethodEntry) {
            override fun equals(other: Any?): Boolean {
                if (this === other) return true
                if (javaClass != other?.javaClass) return false

                other as Data

                if (!actions.contentEquals(other.actions)) return false
                if (im != other.im) return false

                return true
            }

            override fun hashCode(): Int {
                var result = actions.contentHashCode()
                result = 31 * result + im.hashCode()
                return result
            }
        }
    }

    data class DeleteSurroundingEvent(override val data: Data) :
        FcitxEvent<DeleteSurroundingEvent.Data>(data) {
        /** Counts of Unicode scalars before and after the surrounding-text cursor. */
        data class Data(val before: Int, val after: Int)
    }

    data class PagedCandidateEvent(override val data: Data) :
        FcitxEvent<PagedCandidateEvent.Data>(data) {
        enum class LayoutHint {
            NotSet, Vertical, Horizontal
        }

        data class Data(
            val candidates: Array<CandidateWord>,
            val cursorIndex: Int,
            val layoutHint: LayoutHint,
            val hasPrev: Boolean,
            val hasNext: Boolean
        ) {
            companion object {
                @Suppress("BooleanLiteralArgument")
                val Empty = Data(emptyArray(), -1, LayoutHint.NotSet, false, false)
            }

            override fun equals(other: Any?): Boolean {
                if (this === other) return true
                if (javaClass != other?.javaClass) return false

                other as Data

                if (!candidates.contentEquals(other.candidates)) return false
                if (cursorIndex != other.cursorIndex) return false
                if (layoutHint != other.layoutHint) return false
                if (hasPrev != other.hasPrev) return false
                if (hasNext != other.hasNext) return false

                return true
            }

            override fun hashCode(): Int {
                var result = candidates.contentHashCode()
                result = 31 * result + cursorIndex
                result = 31 * result + layoutHint.hashCode()
                result = 31 * result + hasPrev.hashCode()
                result = 31 * result + hasNext.hashCode()
                return result
            }
        }
    }

    data class SwitchInputMethodEvent(override val data: Data) :
        FcitxEvent<SwitchInputMethodEvent.Data>(data) {
        /**
         * The reason why the input method is switched to another.
         *
         * translated from
         * [fcitx/event.h](https://github.com/fcitx/fcitx5/blob/5.1.16/src/lib/fcitx/event.h#L41)
         */
        enum class Reason {
            Trigger, Deactivate, AltTrigger, Activate, Enumerate, GroupChange, CapabilityChanged, Other
        }

        data class Data(val reason: Reason, val oldInputMethod: String)
    }
}
