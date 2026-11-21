// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.inputmethod

/** Owner-thread editing endpoint. It never communicates directly with an engine. */
internal interface TextInputTarget {
    val appId: String
    val acceptsEngine: Boolean get() = true
    /** Native unconsumed keys repeat in the client, never in a second timer. */
    val ownsLocalKeyRepeat: Boolean get() = false
    val contentType: InputContentType
    val capabilities: Long
    val surrounding: InputSurrounding?
    val caret: InputRect?
    val isAlive: Boolean

    /** Refresh committed text/layout; true if the engine-facing snapshot changed. */
    fun refresh(): Boolean

    /** Validate the entire destructive transaction before applying any part. */
    fun apply(edit: InputMethodEvent.Edit): Boolean

    /** Delete visible composition, not FinishComposingText alone. */
    fun clearPreedit()

    /** Complete exactly the displayed client preedit, then insert the whole literal. */
    fun commitLiteral(text: String)

    /** Local fallback for ordinary Unicode or a virtual editor action. */
    fun fallbackKey(key: TargetInputMethodOperation.Key): Boolean
}
