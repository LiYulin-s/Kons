package uk.yurin.kons.shell.runtime

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The supervisor owns this private directory; readiness is published only after all services start. */
internal suspend fun writeSessionReady(socketName: String, destination: String) = withContext(Dispatchers.IO) {
    require(socketName.matches(Regex("[A-Za-z0-9_.-]+")) && socketName != "." && socketName != "..") { "Invalid Wayland socket name" }
    val target = Path.of(destination)
    require(target.isAbsolute) { "Session readiness path must be absolute" }
    val parent = requireNotNull(target.parent)
    require(Files.isDirectory(parent, NOFOLLOW_LINKS)) { "Session readiness directory must exist and must not be a symlink" }
    val permissions = Files.getPosixFilePermissions(parent, NOFOLLOW_LINKS)
    require(permissions.none { it in PublicPermissions }) { "Session readiness directory must be private" }
    require(!Files.exists(target, NOFOLLOW_LINKS)) { "Session readiness target already exists" }
    val temporary = Files.createTempFile(parent, ".kons-ready-", ".tmp", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
    try {
        Files.writeString(temporary, "$socketName\n")
        Files.move(temporary, target, ATOMIC_MOVE)
    } finally {
        Files.deleteIfExists(temporary)
    }
}

private val PublicPermissions = setOf(
    PosixFilePermission.GROUP_READ, PosixFilePermission.GROUP_WRITE, PosixFilePermission.GROUP_EXECUTE,
    PosixFilePermission.OTHERS_READ, PosixFilePermission.OTHERS_WRITE, PosixFilePermission.OTHERS_EXECUTE,
)
