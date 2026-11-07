package org.jetbrains.skiko

import org.jetbrains.skia.Canvas

fun interface SkikoRenderDelegate {
    fun onRender(canvas: Canvas, width: Int, height: Int, nanoTime: Long)
}
