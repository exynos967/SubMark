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
fun safePhotoFile(dir: File, name: String): File? =
    if (dir.name == "photos") safePrivateFile(dir, name) else null

private fun safePrivateFile(dir: File, name: String): File? {
    if (!isSafeFileName(name)) return null
    val file = File(dir, name)
    return try {
        val filesDir = dir.parentFile ?: return null
        file.takeIf {
            isPrivateDirectory(filesDir, dir) &&
                !Files.isSymbolicLink(it.toPath()) && it.canonicalFile.parentFile == dir.canonicalFile
        }
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }
}

/** Staged edits live outside the backup directory until their Room rows are committed. */
class PhotoStaging(private val cacheDir: File, filesDir: File) {
    private val stage = File(cacheDir, "photo-staging")
    private val photos = File(filesDir, "photos")

    fun file(name: String): File? = safePrivateFile(stage, name)

    fun create(name: String): File? {
        stage.mkdirs()
        return file(name)?.takeIf { it.createNewFile() }
    }

    fun ready(names: Collection<String>): Boolean {
        if (names.isEmpty()) return true
        photos.mkdirs()
        return photos.isDirectory && names.all { file(it)?.isFile == true && safePhotoFile(photos, it)?.exists() == false }
    }

    fun discard(names: Collection<String>) {
        names.forEach { name -> file(name)?.takeIf { it.isFile }?.let { Files.deleteIfExists(it.toPath()) } }
    }

    internal fun pending(): List<String> =
        if (stage.isDirectory && isPrivateDirectory(cacheDir, stage)) stage.list().orEmpty().toList() else emptyList()

    internal fun finish(names: Collection<String>, referenced: Set<String>) {
        for (name in names) {
            val source = file(name)?.takeIf { it.isFile } ?: continue
            if (name !in referenced) {
                Files.deleteIfExists(source.toPath())
                continue
            }
            photos.mkdirs()
            val target = safePhotoFile(photos, name) ?: throw IOException("Invalid photo destination")
            Files.move(source.toPath(), target.toPath())
        }
    }
}
