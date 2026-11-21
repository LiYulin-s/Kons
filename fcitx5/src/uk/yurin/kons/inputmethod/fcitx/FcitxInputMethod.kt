// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.inputmethod.fcitx

import kotlinx.coroutines.CoroutineScope
import uk.yurin.kons.inputmethod.InputMethodEngine

/** Starts the verified private Fcitx helper; the process engine stays an internal detail. */
suspend fun startFcitxInputMethod(scope: CoroutineScope): InputMethodEngine = FcitxProcessEngine.start(scope)
