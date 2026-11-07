package org.jetbrains.skiko

/**
 * Load the OpenGL library into memory.
 *
 * On Linux the compositor host owns the EGL/GL context and the GL symbols are
 * already linked by the process (or resolved through the host's EGL
 * implementation), so there is nothing to load here. Keeping this function
 * preserves the Skia GPU entry points that call it.
 */
internal fun loadOpenGLLibrary() {
    // Intentionally empty on the headless Linux JVM host.
}
