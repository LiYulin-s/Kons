@file:JvmName("BorrowedImageInterop")

package org.jetbrains.skia

import org.jetbrains.skia.impl.Native
import org.jetbrains.skia.impl.NativePointer
import org.jetbrains.skia.impl.Stats
import org.jetbrains.skia.impl.getPtr
import org.jetbrains.skia.impl.reachabilityBarrier

/**
 * Creates a GPU-backed [Image] that samples [backendTexture] without taking ownership of it.
 *
 * The texture must stay valid and unchanged until [onRelease] is called. The native layer invokes
 * [onRelease] exactly once, either when the returned image is disposed or when it stops referring
 * to the texture. Unlike `Image.Companion.adoptTextureFrom`, disposing the returned image never
 * deletes [backendTexture].
 *
 * [onRelease] may be invoked on a thread chosen by Skia, not necessarily the caller's thread.
 * It must only record/enqueue the release; it must not touch the texture or wait for the
 * compositor. If this call returns null, [onRelease] has already been called before returning.
 * Exceptions thrown by [onRelease] are routed to the uncaught exception handler captured from
 * the calling thread. If that handler is unavailable or itself fails, the JNI layer contains
 * and reports the escaping exception as a last resort.
 *
 * @param context GPU context that owns the texture
 * @param backendTexture texture residing on the GPU
 * @param origin origin of [backendTexture]
 * @param colorType color type of the resulting image
 * @param alphaType alpha type of the resulting image
 * @param colorSpace color space of the texture, or null
 * @param onRelease called exactly once when the borrowed texture can be released
 * @return the borrowed image, or null if the texture cannot be wrapped
 */
fun Image.Companion.borrowTextureFrom(
    context: DirectContext,
    backendTexture: BackendTexture,
    origin: SurfaceOrigin,
    colorType: ColorType,
    alphaType: ColorAlphaType,
    colorSpace: ColorSpace?,
    onRelease: () -> Unit,
): Image? {
    val originThread = Thread.currentThread()
    val originHandler: Thread.UncaughtExceptionHandler? = originThread.uncaughtExceptionHandler
    val releaseCallback: () -> Unit = {
        try {
            onRelease()
        } catch (failure: Throwable) {
            val handler = originHandler ?: throw failure
            // If the handler itself throws, the exception escapes to JNI, which
            // contains and reports it.
            handler.uncaughtException(originThread, failure)
        }
    }
    return try {
        Stats.onNativeCall()
        val ptr = _nBorrowTextureFrom(
            getPtr(context),
            getPtr(backendTexture),
            origin.ordinal,
            colorType.ordinal,
            alphaType.ordinal,
            getPtr(colorSpace),
            releaseCallback
        )
        if (ptr == Native.NullPointer) null else Image(ptr)
    } finally {
        reachabilityBarrier(context)
        reachabilityBarrier(backendTexture)
        reachabilityBarrier(colorSpace)
        reachabilityBarrier(onRelease)
        reachabilityBarrier(releaseCallback)
    }
}

private external fun _nBorrowTextureFrom(
    contextPtr: NativePointer,
    backendTexturePtr: NativePointer,
    surfaceOrigin: Int,
    colorType: Int,
    alphaType: Int,
    colorSpacePtr: NativePointer,
    onRelease: () -> Unit
): NativePointer
