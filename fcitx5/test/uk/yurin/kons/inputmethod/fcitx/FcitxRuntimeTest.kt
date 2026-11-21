// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.inputmethod.fcitx

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class FcitxRuntimeTest {
    @TempDir lateinit var directory: Path

    @Test
    fun explicitDevelopmentPrefixIsCanonicalAndNeverFallsBackToPathOrAnInstalledJar() {
        val runtime = resourceLayout(directory.resolve("stage"))
        val linked = Files.createSymbolicLink(directory.resolve("linked"), runtime)
        assertEquals(runtime.toRealPath(), FcitxRuntime.locate(linked.toString(), null).prefix)
        val distribution = directory.resolve("distribution")
        resourceLayout(distribution.resolve("libexec/kons-fcitx5"))
        val jar = createFile(distribution.resolve("lib/kons-lib.jar"))
        assertFailsWith<IOException> { FcitxRuntime.locate(directory.resolve("missing").toString(), jar.toUri()) }
        assertFailsWith<IOException> { FcitxRuntime.locate("", jar.toUri()) }
        assertFailsWith<IOException> { FcitxRuntime.locate(null, directory.toUri()) }
        assertFailsWith<IOException> { FcitxRuntime.locate(null, null) }
    }

    @Test
    fun distributionLookupFollowsTheJarAfterRelocationWithoutACompiledAbsolutePrefix() {
        for (name in listOf("first-install", "relocated-install")) {
            val install = directory.resolve(name)
            val prefix = resourceLayout(install.resolve("libexec/kons-fcitx5"))
            val jar = createFile(install.resolve("lib/kons-lib.jar"))
            assertEquals(prefix.toRealPath(), FcitxRuntime.locate(null, jar.toUri()).prefix)
        }
    }

    @Test
    fun missingModelsDataAndAddonLibrariesAreRealStartupErrors() {
        val resources = listOf(
            "lib/libime/zh_CN.lm", "lib/libime/zh_CN.lm.predict", "share/libime/sc.dict", "share/libime/extb.dict",
            "share/fcitx5/table/wbx.main.dict", "share/fcitx5/spell/en_dict.fscd", "lib/fcitx5/libpinyinhelper.so",
            "share/fcitx5/inputmethod/shuangpin.conf", "share/fcitx5/addon/androidfrontend.conf",
        )
        for ((index, missing) in resources.withIndex()) {
            val prefix = resourceLayout(directory.resolve(index.toString()))
            Files.delete(prefix.resolve(missing))
            assertTrue(assertFailsWith<IOException> { FcitxRuntime.locate(prefix.toString(), null) }.message!!.contains(missing))
        }
        val prefix = resourceLayout(directory.resolve("empty"))
        Files.write(prefix.resolve("share/libime/sc.dict"), ByteArray(0))
        assertFailsWith<IOException> { FcitxRuntime.locate(prefix.toString(), null) }
        val noExecute = resourceLayout(directory.resolve("not-executable"))
        Files.setPosixFilePermissions(noExecute.resolve("bin/kons-fcitx5"), PosixFilePermissions.fromString("rw-------"))
        assertFailsWith<IOException> { FcitxRuntime.locate(noExecute.toString(), null) }
    }

    @Test
    fun childEnvironmentIsExactPrivateAndDoesNotMutateHomeOrTheParentRuntime() {
        val prefix = directory.resolve("native").toAbsolutePath()
        val inherited = privateTestEnvironment(directory).toMutableMap().apply {
            put("FCITX_CONFIG_DIRS", "/host/config")
            put("FCITX_DATA_DIRS", "/host/data")
            put("FCITX_ADDON_DIRS", "/host/addons")
            put("SKIP_FCITX_SYSTEM_PATH", "1")
            put("SKIP_FCITX_USER_PATH", "1")
        }
        val original = inherited.toMap()
        val parentRuntime = Path.of(inherited.getValue("XDG_RUNTIME_DIR"))
        val sentinel = createFile(parentRuntime.resolve("parent-owned"))
        val first = FcitxChildEnvironment.create(prefix, inherited)
        val second = FcitxChildEnvironment.create(prefix, inherited)
        try {
            val config = Path.of(inherited.getValue("XDG_CONFIG_HOME"), "kons/input-method")
            val data = Path.of(inherited.getValue("XDG_DATA_HOME"), "kons/input-method")
            val cache = Path.of(inherited.getValue("XDG_CACHE_HOME"), "kons/input-method")
            val expected = mapOf(
                "HOME" to inherited.getValue("HOME"),
                "SKIP_FCITX_PATH" to "1", "SKIP_FCITX_SYSTEM_PATH" to "0", "SKIP_FCITX_USER_PATH" to "0",
                "XDG_CONFIG_HOME" to config.toString(), "FCITX_CONFIG_HOME" to config.resolve("fcitx5").toString(),
                "XDG_CONFIG_DIRS" to "", "FCITX_CONFIG_DIRS" to "",
                "XDG_DATA_HOME" to data.toString(), "FCITX_DATA_HOME" to data.resolve("fcitx5").toString(),
                "XDG_DATA_DIRS" to prefix.resolve("share").toString(), "FCITX_DATA_DIRS" to prefix.resolve("share/fcitx5").toString(),
                "FCITX_ADDON_DIRS" to prefix.resolve("lib/fcitx5").toString(), "LIBIME_MODEL_DIRS" to prefix.resolve("lib/libime").toString(),
                "XDG_CACHE_HOME" to cache.toString(), "XDG_RUNTIME_DIR" to first.runtimeDirectory.toString(),
            )
            expected.forEach { (key, value) -> assertEquals(value, first.variables[key], key) }
            assertEquals(original, inherited)
            assertNotEquals(first.runtimeDirectory, second.runtimeDirectory)
            assertEquals(parentRuntime, first.runtimeDirectory.parent)
            assertTrue(first.runtimeDirectory.fileName.toString().startsWith("kons-ime-"))
            listOf(config, data, cache, config.resolve("fcitx5"), data.resolve("fcitx5"), first.runtimeDirectory).forEach {
                assertEquals(PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(it))
            }
            val persisted = createFile(config.resolve("fcitx5/profile"))
            Files.createSymbolicLink(first.runtimeDirectory.resolve("outside-link"), sentinel)
            Files.createDirectories(first.runtimeDirectory.resolve("child/nested"))
            createFile(first.runtimeDirectory.resolve("child/nested/socket-marker"))
            first.close()
            first.close()
            assertFalse(Files.exists(first.runtimeDirectory))
            assertTrue(Files.exists(second.runtimeDirectory))
            assertTrue(Files.exists(sentinel))
            assertTrue(Files.exists(persisted))
        } finally {
            first.close()
            second.close()
        }
        assertTrue(Files.exists(parentRuntime))
    }

    @Test
    fun unsetEmptyAndRelativeXdgHomesUseTheStandardHomeDefaults() {
        val inherited = privateTestEnvironment(directory).toMutableMap().apply {
            remove("XDG_CONFIG_HOME")
            put("XDG_DATA_HOME", "")
            put("XDG_CACHE_HOME", "relative-is-invalid")
        }
        FcitxChildEnvironment.create(directory.resolve("native"), inherited).use { environment ->
            val home = Path.of(inherited.getValue("HOME"))
            assertEquals(home.resolve(".config/kons/input-method").toString(), environment.variables["XDG_CONFIG_HOME"])
            assertEquals(home.resolve(".local/share/kons/input-method").toString(), environment.variables["XDG_DATA_HOME"])
            assertEquals(home.resolve(".cache/kons/input-method").toString(), environment.variables["XDG_CACHE_HOME"])
        }
        assertFailsWith<IOException> { FcitxChildEnvironment.create(directory.resolve("native"), inherited - "XDG_RUNTIME_DIR") }
    }

    @Test
    fun cleanupRefusesADirectoryThatReplacedTheOwnedRuntime() {
        val environment = FcitxChildEnvironment.create(directory.resolve("native"), privateTestEnvironment(directory))
        val original = environment.runtimeDirectory
        val moved = original.resolveSibling("retained-original")
        Files.move(original, moved)
        Files.createDirectory(original)
        assertFailsWith<IOException> { environment.close() }
        assertTrue(Files.isDirectory(original))
        assertTrue(Files.isDirectory(moved))
    }

    private fun resourceLayout(prefix: Path): Path {
        val files = listOf("bin/kons-fcitx5") + FcitxRuntime.requiredFiles +
            FcitxRuntime.addonIds.flatMap { listOf("share/fcitx5/addon/$it.conf", "lib/fcitx5/lib$it.so") } +
            FcitxRuntime.inputMethodIds.map { "share/fcitx5/inputmethod/$it.conf" } +
            FcitxRuntime.tableDictionaries.map { "share/fcitx5/table/$it.main.dict" } +
            listOf("share/opencc/s2t.json", "share/locale/zh_CN/LC_MESSAGES/fcitx5.mo")
        files.forEach { createFile(prefix.resolve(it)) }
        Files.setPosixFilePermissions(prefix.resolve("bin/kons-fcitx5"), PosixFilePermissions.fromString("rwx------"))
        return prefix
    }
}

internal fun privateTestEnvironment(root: Path): Map<String, String> = System.getenv().toMutableMap().apply {
    for ((key, relative) in listOf("HOME" to "home", "XDG_CONFIG_HOME" to "config", "XDG_DATA_HOME" to "data", "XDG_CACHE_HOME" to "cache", "XDG_RUNTIME_DIR" to "runtime")) {
        put(key, Files.createDirectories(root.resolve(relative)).toAbsolutePath().toString())
    }
}

private fun createFile(path: Path): Path {
    Files.createDirectories(path.parent)
    Files.writeString(path, "resource")
    return path
}
