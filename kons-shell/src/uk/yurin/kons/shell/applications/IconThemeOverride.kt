package uk.yurin.kons.shell.applications

import uk.yurin.kons.apps.XdgDirs

/** `KONS_ICON_THEME` is shell policy; the library only receives the resolved theme name. */
internal fun iconThemeOverride(dirs: XdgDirs = XdgDirs()): String? =
    dirs["KONS_ICON_THEME"]?.takeIf { it.isNotBlank() }
