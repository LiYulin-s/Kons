// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.inputmethod.fcitx

import java.io.IOException
import java.net.URI
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions

/** A private, relocatable native prefix, never an executable discovered through PATH. */
internal data class FcitxRuntime(val prefix: Path) {
    val executable: Path get() = prefix.resolve("bin/kons-fcitx5")

    fun validate() {
        requireFile("bin/kons-fcitx5")
        if (!Files.isExecutable(executable)) throw IOException("Kons input method helper is not executable: $executable")
        addonIds.forEach { id ->
            requireFile("share/fcitx5/addon/$id.conf")
            requireFile("lib/fcitx5/lib$id.so")
        }
        requiredFiles.forEach(::requireFile)
        inputMethodIds.forEach { requireFile("share/fcitx5/inputmethod/$it.conf") }
        tableDictionaries.forEach { requireFile("share/fcitx5/table/$it.main.dict") }
        requirePopulatedDirectory("share/opencc")
        requirePopulatedDirectory("share/locale")
    }

    private fun requireFile(relative: String) {
        val file = prefix.resolve(relative)
        if (!Files.isRegularFile(file) || !Files.isReadable(file) || Files.size(file) == 0L) {
            throw IOException("Missing or unreadable Kons input method resource: $file")
        }
    }

    private fun requirePopulatedDirectory(relative: String) {
        val directory = prefix.resolve(relative)
        if (!Files.isDirectory(directory) || !Files.isReadable(directory)) {
            throw IOException("Missing or unreadable Kons input method resource directory: $directory")
        }
        Files.newDirectoryStream(directory).use {
            if (!it.iterator().hasNext()) throw IOException("Empty Kons input method resource directory: $directory")
        }
    }

    companion object {
        internal val addonIds = listOf(
            "androidfrontend", "androidkeyboard", "pinyin", "table", "punctuation", "pinyinhelper",
            "fullwidth", "spell", "quickphrase", "unicode", "clipboard", "chttrans",
        )
        internal val inputMethodIds = listOf(
            "pinyin", "shuangpin", "cangjie", "db", "erbi", "qxm", "wanfeng", "wbpy", "wbx", "zrm",
        )
        internal val tableDictionaries = listOf("cj", "db", "erbi", "qxm", "wanfeng", "wbpy", "wbx", "zrm")
        internal val requiredFiles = listOf(
            "lib/libFcitx5Core.so.7",
            "lib/libFcitx5Config.so.6",
            "lib/libFcitx5Utils.so.2",
            "lib/libime/zh_CN.lm",
            "lib/libime/zh_CN.lm.predict",
            "share/libime/sc.dict",
            "share/libime/extb.dict",
            "share/fcitx5/spell/en_dict.fscd",
            "share/fcitx5/pinyin/symbols",
            "share/fcitx5/pinyin/chaizi.dict",
            "share/fcitx5/pinyinhelper/py_stroke.mb",
            "share/fcitx5/pinyinhelper/py_table.mb",
            "share/fcitx5/punctuation/punc.mb.zh_CN",
            "share/fcitx5/punctuation/punc.mb.zh_HK",
            "share/fcitx5/punctuation/punc.mb.zh_TW",
            "share/fcitx5/chttrans/gbks2t.tab",
            "share/fcitx5/unicode/charselectdata",
        )

        fun locate(
            configuredHome: String? = System.getProperty("kons.fcitx.home"),
            codeSource: URI? = FcitxProcessEngine::class.java.protectionDomain.codeSource?.location?.toURI(),
        ): FcitxRuntime {
            val directory = if (configuredHome != null) {
                if (configuredHome.isBlank()) throw IOException("kons.fcitx.home must identify a private native prefix")
                Path.of(configuredHome)
            } else {
                val location = codeSource ?: throw IOException("Cannot locate Kons input method runtime; set kons.fcitx.home")
                if (location.scheme != "file") throw IOException("Cannot locate Kons input method runtime; set kons.fcitx.home")
                val jar = Path.of(location)
                val library = jar.parent ?: throw IOException("Cannot locate Kons installation library directory")
                if (!jar.fileName.toString().endsWith(".jar") || library.fileName?.toString() != "lib") {
                    throw IOException("Development runs must set kons.fcitx.home to the staged native prefix")
                }
                val install = library.parent ?: throw IOException("Cannot locate Kons installation prefix")
                install.resolve("libexec/kons-fcitx5")
            }
            return FcitxRuntime(directory.toRealPath()).also(FcitxRuntime::validate)
        }
    }
}

/** Persistent C/D/K are never removed. Only this launch's fresh runtime child is disposable. */
internal class FcitxChildEnvironment private constructor(
    val variables: Map<String, String>,
    val runtimeDirectory: Path,
    private val runtimeFileKey: Any?,
) : AutoCloseable {
    override fun close() {
        if (!Files.exists(runtimeDirectory, NOFOLLOW_LINKS)) return
        val attributes = Files.readAttributes(runtimeDirectory, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        if (!attributes.isDirectory || attributes.fileKey() != runtimeFileKey) {
            throw IOException("Refusing to remove replaced input method runtime directory: $runtimeDirectory")
        }
        Files.walkFileTree(runtimeDirectory, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attributes: BasicFileAttributes): FileVisitResult {
                Files.delete(file)
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(directory: Path, error: IOException?): FileVisitResult {
                if (error != null) throw error
                Files.delete(directory)
                return FileVisitResult.CONTINUE
            }
        })
    }

    companion object {
        private val permissions = PosixFilePermissions.fromString("rwx------")
        private val mode = PosixFilePermissions.asFileAttribute(permissions)

        fun create(prefix: Path, inherited: Map<String, String> = System.getenv()): FcitxChildEnvironment {
            val home = inherited["HOME"]?.takeIf(String::isNotBlank)?.let(Path::of)
                ?: throw IOException("HOME is required for the private input method runtime")
            if (!home.isAbsolute) throw IOException("HOME must be absolute for the private input method runtime")
            fun standard(name: String, fallback: String): Path = inherited[name]?.takeIf(String::isNotBlank)
                ?.let(Path::of)?.takeIf(Path::isAbsolute) ?: home.resolve(fallback)
            val config = standard("XDG_CONFIG_HOME", ".config").resolve("kons/input-method")
            val data = standard("XDG_DATA_HOME", ".local/share").resolve("kons/input-method")
            val cache = standard("XDG_CACHE_HOME", ".cache").resolve("kons/input-method")
            listOf(config, data, cache, config.resolve("fcitx5"), data.resolve("fcitx5")).forEach { directory ->
                Files.createDirectories(directory, mode)
                if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) throw IOException("Invalid private input method directory: $directory")
                Files.setPosixFilePermissions(directory, permissions)
            }
            val parentRuntime = inherited["XDG_RUNTIME_DIR"]?.takeIf(String::isNotBlank)?.let(Path::of)
                ?: throw IOException("XDG_RUNTIME_DIR is required for the private input method runtime")
            if (!parentRuntime.isAbsolute || !Files.isDirectory(parentRuntime)) {
                throw IOException("Invalid parent XDG_RUNTIME_DIR for the private input method runtime")
            }
            val runtime = Files.createTempDirectory(parentRuntime, "kons-ime-", mode)
            try {
                val variables = inherited.toMutableMap().apply {
                    put("SKIP_FCITX_PATH", "1")
                    put("SKIP_FCITX_SYSTEM_PATH", "0")
                    put("SKIP_FCITX_USER_PATH", "0")
                    put("XDG_CONFIG_HOME", config.toString())
                    put("FCITX_CONFIG_HOME", config.resolve("fcitx5").toString())
                    put("XDG_CONFIG_DIRS", "")
                    put("FCITX_CONFIG_DIRS", "")
                    put("XDG_DATA_HOME", data.toString())
                    put("FCITX_DATA_HOME", data.resolve("fcitx5").toString())
                    put("XDG_DATA_DIRS", prefix.resolve("share").toString())
                    put("FCITX_DATA_DIRS", prefix.resolve("share/fcitx5").toString())
                    put("FCITX_ADDON_DIRS", prefix.resolve("lib/fcitx5").toString())
                    put("LIBIME_MODEL_DIRS", prefix.resolve("lib/libime").toString())
                    put("XDG_CACHE_HOME", cache.toString())
                    put("XDG_RUNTIME_DIR", runtime.toString())
                }
                val key = Files.readAttributes(runtime, BasicFileAttributes::class.java, NOFOLLOW_LINKS).fileKey()
                return FcitxChildEnvironment(variables, runtime, key)
            } catch (error: Throwable) {
                Files.delete(runtime)
                throw error
            }
        }
    }
}
