package io.github.submark.feature.subscriptions.data

import android.content.Context
import android.net.Uri
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.submark.core.data.backup.safePhotoFile
import io.github.submark.core.data.repository.SubscriptionExtrasRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** Subscription photo files in `filesDir/photos/`; database rows go through `SubscriptionExtrasRepository`. */
@Singleton
class PhotoStorage @Inject constructor(
    @ApplicationContext private val context: Context,
    private val extras: SubscriptionExtrasRepository,
) {

    private val dir: File get() = File(context.filesDir, PHOTO_DIR)

    fun file(fileName: String): File? = safePhotoFile(dir, fileName)

    /** Copies the picked image into private storage. Returns the new file name, or null when it could not be read. */
    suspend fun import(uri: Uri): String? = withContext(Dispatchers.IO) {
        val name = "${UUID.randomUUID()}.jpg"
        val target = safePhotoFile(dir.apply { mkdirs() }, name) ?: return@withContext null
        try {
            val input = context.contentResolver.openInputStream(uri) ?: return@withContext null
            input.use { source -> target.outputStream().use { source.copyTo(it) } }
            name
        } catch (e: IOException) {
            target.delete()
            null
        } catch (e: SecurityException) {
            target.delete()
            null
        }
    }

    suspend fun delete(fileNames: Collection<String>) = withContext(Dispatchers.IO) {
        extras.deleteUnreferencedPhotos(fileNames) { file(it)?.delete() }
    }

    companion object {
        const val PHOTO_DIR = "photos"
    }
}
