package io.github.submark.core.data.backup

import io.github.submark.core.data.result.InvalidReason
import io.github.submark.core.data.result.abort
import io.github.submark.core.model.RestoreMode
import io.github.submark.core.model.SubscriptionPhoto
import io.github.submark.core.model.newId
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/** One import only. Keep the undo log until Room has actually committed. */
internal class PhotoRestore(private val filesDir: File, private val bytes: Map<String, ByteArray>?) {
    private val dir = File(filesDir, "photos")
    private val stagingRoot = File(filesDir, RESTORE_STAGING_DIR)
    private var stage: File? = null
    private val pending = linkedMapOf<File, File>()
    private val published = linkedMapOf<File, File?>()

    private fun staging(): File {
        stage?.let { return it }
        if (!isPrivateDirectory(filesDir, stagingRoot)) throw IOException("unsafe restore staging")
        Files.createDirectories(stagingRoot.toPath())
        return Files.createTempDirectory(stagingRoot.toPath(), "import-").toFile().also { stage = it }
    }

    private fun target(name: String) = safePhotoFile(dir, name) ?: throw IOException("unsafe photo path")

    fun prepare(
        incoming: List<SubscriptionPhoto>,
        existing: List<SubscriptionPhoto>,
        mode: RestoreMode,
    ): List<SubscriptionPhoto> {
        val knownIds = existing.mapTo(mutableSetOf()) { it.id }
        val replaced = if (mode == RestoreMode.REPLACE_MATCHING) incoming.mapTo(mutableSetOf()) { it.id } else emptySet()
        val reserved = existing.asSequence().filterNot { it.id in replaced }.mapTo(mutableSetOf()) { it.fileName }
        return incoming.distinctBy { it.id }.mapNotNull { photo ->
            if (mode == RestoreMode.MERGE && photo.id in knownIds) return@mapNotNull null
            val name = photo.fileName
            // null denotes legacy JSON; even an empty ZIP photo map must satisfy every inserted row.
            if (bytes != null && bytes[name].let { it == null || it.isEmpty() }) abort(InvalidReason.MISSING_PHOTO)
            var file = target(name)
            if (name in reserved || (mode == RestoreMode.MERGE && file.exists())) {
                val ext = file.extension.takeIf { it.matches(Regex("[a-zA-Z0-9]{1,16}")) }
                do {
                    file = target(newId() + (ext?.let { ".$it" } ?: ""))
                } while (file.name in reserved || file.exists())
            }
            if (mode != RestoreMode.EXACT) reserved += file.name
            bytes?.get(name)?.let { data ->
                if (file !in pending) {
                    pending[file] = File(staging(), "new-${pending.size}").apply { writeBytes(data) }
                }
            }
            photo.copy(fileName = file.name)
        }
    }

    fun publish(mode: RestoreMode) {
        if (pending.isEmpty()) return
        if (!isPrivateDirectory(filesDir, dir)) throw IOException("unsafe photo root")
        Files.createDirectories(dir.toPath())
        for ((file, input) in pending) {
            target(file.name)
            val backup = if (mode != RestoreMode.MERGE && file.exists()) {
                if (!file.isFile) throw IOException("invalid photo target")
                file.copyTo(File(staging(), "old-${published.size}"))
            } else null
            if (backup == null) {
                // A late conflict must abort the DB insert rather than point it at someone else's file.
                Files.createLink(file.toPath(), input.toPath())
            } else {
                Files.move(input.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            }
            published[file] = backup
        }
    }

    fun finish(committed: Boolean) {
        var failure: Exception? = null
        if (!committed) {
            for ((file, backup) in published.entries.reversed()) {
                try {
                    target(file.name)
                    if (backup == null) Files.deleteIfExists(file.toPath())
                    else Files.move(backup.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                } catch (e: Exception) {
                    if (failure == null) failure = e else failure.addSuppressed(e)
                }
            }
        }
        // Keep recovery copies when rollback itself failed.
        failure?.let { throw it }
        if (stage?.deleteRecursively() == false) throw IOException("cannot remove restore staging")
    }
}
