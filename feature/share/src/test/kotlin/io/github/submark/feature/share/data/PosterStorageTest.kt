package io.github.submark.feature.share.data

import android.content.Context
import androidx.core.content.FileProvider
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.graphics.Bitmap
import android.net.Uri
import android.provider.MediaStore
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowContentResolver
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PosterStorageTest {
    private val context = RuntimeEnvironment.getApplication()
    private val storage = PosterStorage(context)
    private val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)

    @Test fun failedWriteCleansPendingRowAndInsertFailureIsHandled() = runBlocking {
        var deleted: Uri? = null
        var deny = false
        val row = Uri.parse("content://media/external_primary/images/media/123")
        val provider = object : ContentProvider() {
            override fun onCreate() = true
            override fun getType(uri: Uri): String? = null
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
            override fun insert(uri: Uri, values: ContentValues?): Uri {
                if (deny) throw SecurityException()
                assertThat(values?.getAsInteger(MediaStore.Images.Media.IS_PENDING)).isEqualTo(1)
                return row
            }
            override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
            override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int {
                deleted = uri
                return 1
            }
        }
        provider.attachInfo(context, null)
        ShadowContentResolver.registerProviderInternal("media", provider)
        assertThat(storage.saveToGallery(bitmap, "report") {}).isEqualTo(PosterSaveResult.Failed)
        assertThat(deleted).isEqualTo(row)
        deny = true
        assertThat(storage.saveToGallery(bitmap, "report") {}).isEqualTo(PosterSaveResult.Failed)
    }

    // FileProvider expects Android path separators. Keep real file IO, shadow only URI mapping on Windows.
    @Implements(FileProvider::class)
    class ShareProvider {
        companion object {
            @JvmStatic @Implementation
            fun getUriForFile(context: Context, authority: String, file: File): Uri {
                check(authority == "${context.packageName}.share.fileprovider")
                check(file.parentFile == File(context.cacheDir, "share"))
                return Uri.Builder().scheme("content").authority(authority).appendPath(file.name).build()
            }
        }
    }

    @Config(shadows = [ShareProvider::class])
    @Test fun consecutiveSharesRetainFreshFilesAndExpireOnlyOldOnes() = runBlocking {
        val dir = File(context.cacheDir, "share").apply { mkdirs() }
        val expired = File(dir, "expired.png").apply { writeText("old"); setLastModified(1L) }
        val first = requireNotNull(storage.shareableUri(bitmap, "report"))
        val second = requireNotNull(storage.shareableUri(bitmap, "report"))
        assertThat(first).isNotEqualTo(second)
        assertThat(expired.exists()).isFalse()
        assertThat(File(dir, first.lastPathSegment!!).isFile).isTrue()
        assertThat(File(dir, second.lastPathSegment!!).isFile).isTrue()
    }
}
