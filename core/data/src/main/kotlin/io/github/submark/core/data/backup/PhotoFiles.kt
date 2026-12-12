package io.github.submark.core.data.backup

import java.io.File
import java.io.IOException
import java.nio.file.Files

fun isSafeFileName(name: String): Boolean =
    name.isNotBlank() && name != "." && name != ".." &&
        name.none { it == '/' || it == '\\' || it == ':' || it.isISOControl() }

const val RESTORE_STAGING_DIR = "restore-staging"

internal fun isPrivateDirectory(filesDir: File, dir: File): Boolean =
    !Files.isSymbolicLink(dir.toPath()) && dir.canonicalFile.parentFile == filesDir.canonicalFile

/** Also reject dangling links, which canonicalFile may leave unresolved. */
fun safePhotoFile(dir: File, name: String): File? {
    if (!isSafeFileName(name)) return null
    val file = File(dir, name)
    return try {
        val filesDir = dir.parentFile ?: return null
        file.takeIf {
            dir.name == "photos" && isPrivateDirectory(filesDir, dir) &&
                !Files.isSymbolicLink(it.toPath()) && it.canonicalFile.parentFile == dir.canonicalFile
        }
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }
}
