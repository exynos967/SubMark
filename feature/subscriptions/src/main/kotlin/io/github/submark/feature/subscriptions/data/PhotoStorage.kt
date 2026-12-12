package io.github.submark.feature.subscriptions.data

import android.content.Context
import android.net.Uri
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.submark.core.data.backup.PhotoStaging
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

    private val staging = PhotoStaging(context.cacheDir, context.filesDir)
    private val dir: File get() = File(context.filesDir, PHOTO_DIR)

    fun file(fileName: String): File? = safePhotoFile(dir, fileName)

    /** Keep unsaved images out of permanent storage and backups. */
    suspend fun import(uri: Uri): String? = withContext(Dispatchers.IO) {
        val name = "${UUID.randomUUID()}.jpg"
        try {
            val input = context.contentResolver.openInputStream(uri) ?: return@withContext null
            input.use { source ->
                val target = staging.create(name) ?: return@withContext null
                target.outputStream().use { source.copyTo(it) }
            }
            name
        } catch (e: IOException) {
            staging.file(name)?.delete()
            null
        } catch (e: SecurityException) {
            staging.file(name)?.delete()
            null
        }
    }

    suspend fun ready(names: Collection<String>) = withContext(Dispatchers.IO) { staging.ready(names) }

    suspend fun discard(names: Collection<String>) = withContext(Dispatchers.IO) { staging.discard(names) }

    suspend fun finish(names: Collection<String>? = null) = withContext(Dispatchers.IO) {
        extras.finishStagedPhotos(staging, names)
    }

    suspend fun delete(fileNames: Collection<String>) = withContext(Dispatchers.IO) {
        extras.deleteUnreferencedPhotos(fileNames) { file(it)?.delete() }
    }

    companion object {
        const val PHOTO_DIR = "photos"
    }
}
