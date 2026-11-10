package uk.yurin.kons.apps

/** Creates an icon loader using the shared theme resolver and Skia rasterizer. */
fun createAppIconLoader(resolver: IconThemeResolver = IconThemeResolver()): AppIconLoader =
    SkiaAppIconLoader { icon, size -> resolver.resolve(icon, size) }
