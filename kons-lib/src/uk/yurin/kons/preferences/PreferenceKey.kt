package uk.yurin.kons.preferences

import androidx.compose.runtime.Immutable
import kotlinx.serialization.KSerializer

/** A stable storage key and the encoding/default policy for one preference value. */
@Immutable
class PreferenceKey<T>(
    val key: String,
    val serializer: KSerializer<T>,
    val default: () -> T,
    val normalize: (T) -> T = { it },
)
