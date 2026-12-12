package io.github.submark

import android.content.Context
import coil.ImageLoader
import coil.ImageLoaderFactory
import okhttp3.OkHttpClient
import android.app.Application
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import dagger.hilt.android.HiltAndroidApp
import io.github.submark.startup.AppStartup
import javax.inject.Inject

@HiltAndroidApp
class SubMarkApplication : Application(), Configuration.Provider, ImageLoaderFactory {
    @Inject lateinit var imageClient: OkHttpClient

    override fun newImageLoader(): ImageLoader = protectedImageLoader(this, imageClient)

    @Inject lateinit var workerFactory: HiltWorkerFactory
    @Inject lateinit var appStartup: AppStartup

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().setWorkerFactory(workerFactory).build()

    override fun onCreate() {
        super.onCreate()
        appStartup.start()
    }
}

internal fun protectedImageLoader(context: Context, client: OkHttpClient): ImageLoader =
    ImageLoader.Builder(context).okHttpClient(client).build()
