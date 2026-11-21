// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.inputmethod

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal data class KeyRepeatPolicy(val rate: Int, val delayMillis: Int, val repeatable: Boolean)

internal fun repeatKey(
    scope: CoroutineScope,
    policy: KeyRepeatPolicy,
    active: () -> Boolean,
    tick: () -> Unit,
): Job? {
    if (!policy.repeatable || policy.rate <= 0) return null
    return scope.launch {
        delay(policy.delayMillis.coerceAtLeast(0).toLong())
        while (active()) {
            tick()
            delay((1_000L / policy.rate).coerceAtLeast(1L))
        }
    }
}
