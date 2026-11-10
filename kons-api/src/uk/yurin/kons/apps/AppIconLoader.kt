package uk.yurin.kons.apps

import androidx.compose.ui.graphics.ImageBitmap

interface AppIconLoader {
    fun load(icon: String, sizePx: Int): ImageBitmap?
}
