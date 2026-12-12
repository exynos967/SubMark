package io.github.submark.feature.backup.data

import io.github.submark.core.data.backup.ExportService
import io.github.submark.core.data.backup.safePhotoFile
import io.github.submark.core.data.result.DataError
import io.github.submark.core.data.result.DataResult
import io.github.submark.core.data.result.InvalidReason
import io.github.submark.core.model.ExportBundle
import io.github.submark.core.model.ImportResult
import io.github.submark.core.model.RestoreMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Export document = `data.json` (the ExportBundle) optionally wrapped in a ZIP with
 * `photos/<fileName>` entries copied from `filesDir/photos`.
 *
 * Pure file IO — instantiate with the app's photo directory. Hilt provides [PhotoArchive] through
 * the constructor with `@ApplicationContext`; ViewModels hand SAF streams to it.
 */
object ExportImport {
    const val DATA_ENTRY = "data.json"
    const val PHOTOS_PREFIX = "photos/"

    data class Document(
        val bundleJson: String,
        /** photo file name → bytes (already read). */
        val photos: Map<String, ByteArray>,
    )

    data class Outcome(
        val bundle: ExportBundle,
        /** photo file name → bytes to restore under the photos directory. */
        val photos: Map<String, ByteArray>,
    )

    fun isSafeFileName(name: String): Boolean = io.github.submark.core.data.backup.isSafeFileName(name)

    /** Decides JSON vs ZIP by whether any referenced photo actually exists on disk. */
    fun hasPhotos(bundle: ExportBundle, photosDir: File): Boolean =
        bundle.subscriptionPhotos.any { safePhotoFile(photosDir, it.fileName)?.isFile == true }

    /** Writes [bundle] plus the referenced photos as ZIP (photos present) or plain JSON. */
    fun write(service: ExportService, bundle: ExportBundle, photosDir: File, out: OutputStream) {
        val files = bundle.subscriptionPhotos.map { photo ->
            safePhotoFile(photosDir, photo.fileName) ?: throw IOException("unsafe photo path")
        }.distinct()
        val text = service.encode(bundle)
        if (files.none { it.isFile }) {
            out.use { it.write(text.toByteArray(Charsets.UTF_8)) }
            return
        }
        ZipOutputStream(out.buffered()).use { zip ->
            zip.putNextEntry(ZipEntry(DATA_ENTRY))
            zip.write(text.toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            files.forEach { file ->
                if (file.isFile) {
                    zip.putNextEntry(ZipEntry(PHOTOS_PREFIX + file.name))
                    file.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
            }
        }
    }

    /** Reads a JSON or ZIP document. JSON = whole input; ZIP = data.json + photo entries under `photos/`. */
    suspend fun read(service: ExportService, input: InputStream): DataResult<Outcome> = withContext(Dispatchers.IO) {
        val bytes = input.use { it.readBytes() }
        val isZip = bytes.size >= 2 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte()
        if (!isZip) return@withContext decodeJson(service, bytes, emptyMap())

        var jsonText: String? = null
        val photos = mutableMapOf<String, ByteArray>()
        try {
            ZipInputStream(bytes.inputStream()).use { zip ->
                var entry = zip.nextEntry
                while (entry != null) {
                    val name = entry.name.removePrefix("./")
                    when {
                        name == DATA_ENTRY -> jsonText = zip.readBytes().toString(Charsets.UTF_8)
                        name.startsWith(PHOTOS_PREFIX) && !entry.isDirectory -> {
                            val file = name.removePrefix(PHOTOS_PREFIX)
                            if (isSafeFileName(file)) photos[file] = zip.readBytes()
                        }
                    }
                    zip.closeEntry()
                    entry = zip.nextEntry
                }
            }
        } catch (e: Exception) {
            return@withContext DataResult.Failure(DataError.Invalid(InvalidReason.MALFORMED_EXPORT, e.message))
        }
        val text = jsonText
            ?: return@withContext DataResult.Failure(DataError.Invalid(InvalidReason.MALFORMED_EXPORT, "missing $DATA_ENTRY"))
        decodeJson(service, text.toByteArray(Charsets.UTF_8), photos)
    }

    private fun decodeJson(service: ExportService, bytes: ByteArray, photos: Map<String, ByteArray>): DataResult<Outcome> =
        when (val decoded = service.decode(bytes.toString(Charsets.UTF_8))) {
            is DataResult.Failure -> decoded
            is DataResult.Success -> DataResult.Success(Outcome(decoded.value, photos))
        }

    /** Stage and back up on the same filesystem; no live photo changes before the DB commits. */
    internal suspend fun restore(
        doc: Outcome,
        mode: RestoreMode,
        dir: File,
        importData: suspend (ExportBundle, RestoreMode) -> DataResult<ImportResult>,
    ): DataResult<ImportResult> = withContext(Dispatchers.IO) {
        try {
            if (doc.photos.isEmpty()) return@withContext importData(doc.bundle, mode)
            val stage = Files.createTempDirectory(dir.parentFile!!.toPath(), "restore-").toFile()
            var keepBackups = false
            try {
                val files = mutableListOf<StagedPhoto>()
                val referenced = doc.bundle.subscriptionPhotos.mapTo(mutableSetOf()) { it.fileName }
                for ((name, bytes) in doc.photos) {
                    if (name !in referenced) continue
                    val target = safePhotoFile(dir, name) ?: throw IOException("unsafe photo path")
                    val backup = if (target.exists()) {
                        if (!target.isFile) throw IOException("invalid photo target")
                        if (mode == RestoreMode.MERGE) continue
                        target.copyTo(File(stage, "old-${files.size}"))
                    } else null
                    val input = File(stage, "new-${files.size}").apply { writeBytes(bytes) }
                    files += StagedPhoto(input, target, backup)
                }
                val result = importData(doc.bundle, mode)
                if (result is DataResult.Failure) return@withContext result
                val committed = mutableListOf<StagedPhoto>()
                try {
                    Files.createDirectories(dir.toPath())
                    for (photo in files) {
                        if (safePhotoFile(dir, photo.target.name) == null) throw IOException("unsafe photo path")
                        if (photo.backup == null) {
                            // Atomic create-if-absent: an atomic rename alone may replace a racing writer.
                            try {
                                Files.createLink(photo.target.toPath(), photo.input.toPath())
                            } catch (e: FileAlreadyExistsException) {
                                if (mode == RestoreMode.MERGE) continue else throw e
                            }
                        } else {
                            Files.move(photo.input.toPath(), photo.target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                        }
                        committed += photo
                    }
                } catch (failure: Exception) {
                    for (photo in committed.asReversed()) {
                        try {
                            if (photo.backup == null) Files.deleteIfExists(photo.target.toPath())
                            else Files.move(photo.backup.toPath(), photo.target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                        } catch (rollback: Exception) {
                            keepBackups = true
                            failure.addSuppressed(rollback)
                        }
                    }
                    throw failure
                }
                result
            } finally {
                if (!keepBackups && !stage.deleteRecursively()) throw IOException("cannot remove photo staging")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            DataResult.Failure(DataError.Storage(e.message))
        }
    }

    private data class StagedPhoto(val input: File, val target: File, val backup: File?)
}
