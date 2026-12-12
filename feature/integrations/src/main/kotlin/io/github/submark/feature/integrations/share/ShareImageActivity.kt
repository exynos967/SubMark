package io.github.submark.feature.integrations.share

import io.github.submark.feature.integrations.data.catchingFailure
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import io.github.submark.core.model.newId
import io.github.submark.core.ui.navigation.AppLaunchIntents
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * UI-less share target for screenshots. Copies the shared image into `cacheDir/shared/`, then
 * hands off to MainActivity via [AppLaunchIntents.mainActivityIntent] and finishes.
 */
class ShareImageActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            finish()
            return
        }
        val uri: Uri? = if (intent?.action == Intent.ACTION_SEND) {
            val streamUri: Uri? = if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(Intent.EXTRA_STREAM)
            }
            streamUri
                ?: intent.data
                ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
        } else null
        if (uri?.scheme != "content" || intent.type?.startsWith("image/") != true) {
            finish()
            return
        }
        val appContext = applicationContext
        CoroutineScope(Dispatchers.Main).launch {
            val target = copyToCache(appContext, uri)
            if (target != null) {
                val launch = AppLaunchIntents.mainActivityIntent(
                    this@ShareImageActivity,
                    aiToken = target,
                )
                catchingFailure { startActivity(launch) }
            }
            finish()
        }
    }

    private suspend fun copyToCache(context: android.content.Context, uri: Uri): String? =
        withContext(Dispatchers.IO) {
            val dir = catchingFailure { SharedImages.directory(context.cacheDir) }.getOrNull() ?: return@withContext null
            val file = File(dir, "${newId()}.jpg")
            catchingFailure {
                context.contentResolver.openInputStream(uri)?.use { input ->
                    file.outputStream().use { input.copyTo(it) }
                } ?: return@catchingFailure null
                val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                android.graphics.BitmapFactory.decodeFile(file.path, bounds)
                require(bounds.outWidth > 0 && bounds.outHeight > 0)
                SharedImages.register(context.cacheDir, file)
            }.onFailure { file.delete() }.getOrNull()
        }
}
