package io.github.submark.feature.backup.data

import io.github.submark.core.data.backup.ExportService
import io.github.submark.core.data.backup.safePhotoFile
import io.github.submark.core.data.result.DataError
import io.github.submark.core.data.result.DataResult
import io.github.submark.core.data.result.InvalidReason
import io.github.submark.core.model.ExportBundle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Export document = `data.json` (the ExportBundle) optionally wrapped in a ZIP with
 * `photos/<fileName>` entries copied from `filesDir/photos`.
 */
object ExportImport {
    const val MAX_ARCHIVE = 64 * 1024 * 1024
    const val MAX_TEXT = 1024 * 1024
    private const val MAX_JSON = 16 * 1024 * 1024
    private const val MAX_PHOTO = 10 * 1024 * 1024
    private const val MAX_ENTRIES = 500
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
    fun write(service: ExportService, bundle: ExportBundle, photosDir: File, out: OutputStream) =
        writeDocument(service.encode(bundle), bundle, photosDir, out)

    internal fun writeDocument(text: String, bundle: ExportBundle, photosDir: File, out: OutputStream) {
        val files = bundle.subscriptionPhotos.map { photo ->
            safePhotoFile(photosDir, photo.fileName) ?: throw IOException("unsafe photo path")
        }.distinct()
        val data = text.encodeToByteArray()
        if (data.size > MAX_JSON || files.count { it.isFile } >= MAX_ENTRIES) throw IOException("Backup too large")
        var remaining = MAX_ARCHIVE - data.size
        if (files.none { it.isFile }) {
            out.use { it.write(data) }
            return
        }
        ZipOutputStream(out.buffered()).use { zip ->
            zip.putNextEntry(ZipEntry(DATA_ENTRY))
            zip.write(data)
            zip.closeEntry()
            files.forEach { file ->
                if (file.isFile) {
                    zip.putNextEntry(ZipEntry(PHOTOS_PREFIX + file.name))
                    file.inputStream().use {
                        remaining -= LimitedInput(it, minOf(MAX_PHOTO, remaining)).copyTo(zip).toInt()
                    }
                    zip.closeEntry()
                }
            }
        }
    }

    /** Reads a JSON or ZIP document. JSON = whole input; ZIP = data.json + photo entries under `photos/`. */
    suspend fun read(service: ExportService, input: InputStream): DataResult<Outcome> = withContext(Dispatchers.IO) {
        input.use { decode(service, it) }
    }

    internal fun decode(service: ExportService, input: InputStream): DataResult<Outcome> {
        val document = try {
            readDocument(input)
        } catch (e: IOException) {
            return DataResult.Failure(DataError.Invalid(InvalidReason.MALFORMED_EXPORT, e.message))
        } catch (e: IllegalArgumentException) {
            return DataResult.Failure(DataError.Invalid(InvalidReason.MALFORMED_EXPORT, e.message))
        }
        return when (val decoded = service.decode(document.bundleJson)) {
            is DataResult.Failure -> decoded
            is DataResult.Success -> DataResult.Success(Outcome(decoded.value, document.photos))
        }
    }

    internal fun readDocument(input: InputStream): Document {
        val raw = LimitedInput(input, MAX_ARCHIVE).buffered()
        raw.mark(2)
        val isZip = raw.read() == 'P'.code && raw.read() == 'K'.code
        raw.reset()
        if (!isZip) return Document(LimitedInput(raw, MAX_JSON).readBytes().decodeToString(), emptyMap())

        var jsonText: String? = null
        val photos = mutableMapOf<String, ByteArray>()
        var remaining = MAX_ARCHIVE
        var count = 0
        ZipInputStream(raw).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (++count > MAX_ENTRIES) throw IOException("Too many entries")
                val name = entry.name.removePrefix("./")
                val limit = if (name == DATA_ENTRY) MAX_JSON else MAX_PHOTO
                val bytes = LimitedInput(zip, minOf(limit, remaining)).readBytes()
                remaining -= bytes.size
                when {
                    name == DATA_ENTRY -> {
                        if (jsonText != null) throw IOException("Duplicate $DATA_ENTRY")
                        jsonText = bytes.decodeToString()
                    }
                    name.startsWith(PHOTOS_PREFIX) && !entry.isDirectory -> {
                        val file = name.removePrefix(PHOTOS_PREFIX)
                        if (!isSafeFileName(file) || photos.put(file, bytes) != null) throw IOException("Invalid photo")
                    }
                }
            }
            // ZipInputStream stops at the central directory; count the remaining input too.
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (raw.read(buffer) != -1) Unit
        }
        return Document(jsonText ?: throw IOException("Missing $DATA_ENTRY"), photos)
    }
}

/** Read at most one byte beyond the limit, including on chunked or compressed streams. */
internal class LimitedInput(private val source: InputStream, private var remaining: Int) : InputStream() {
    override fun read(): Int = source.read().also { if (it >= 0) consume(1) }

    override fun read(b: ByteArray, off: Int, len: Int): Int =
        source.read(b, off, minOf(len, remaining + 1)).also { if (it > 0) consume(it) }

    private fun consume(count: Int) {
        remaining -= count
        if (remaining < 0) throw IOException("Backup size limit exceeded")
    }

    override fun close() = source.close()
}
