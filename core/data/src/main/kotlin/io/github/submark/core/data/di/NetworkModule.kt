package io.github.submark.core.data.di

import io.github.submark.core.data.network.HostRules
import okhttp3.Request
import java.io.IOException
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import io.github.submark.core.data.network.AppInfo
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object NetworkModule {
    /** Shared JSON configuration for HTTP payloads and exports. */
    @Provides
    @Singleton
    fun json(): Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    internal fun prepare(request: Request, userAgent: String): Request {
        if (HostRules.check(request.url, true) != HostRules.Verdict.Ok) throw IOException("Insecure endpoint")
        return if (request.header("User-Agent") == null) request.newBuilder().header("User-Agent", userAgent).build()
        else request
    }

    internal fun followUp(original: Request, next: Request, userAgent: String): Request {
        val request = prepare(next, userAgent)
        val from = original.url
        val to = request.url
        if (from.scheme == to.scheme && from.host == to.host && from.port == to.port) return request
        if (request.body != null) throw IOException("Cross-origin body redirect")
        val safe = request.newBuilder()
        for (name in request.headers.names()) {
            if (name.lowercase() !in setOf("host", "user-agent", "accept", "accept-encoding", "connection")) {
                safe.removeHeader(name)
            }
        }
        return safe.build()
    }

    @Provides
    @Singleton
    fun okHttpClient(appInfo: AppInfo): OkHttpClient = client("SubMark/${appInfo.versionName}")

    internal fun client(userAgent: String): OkHttpClient {
        return OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .addInterceptor { chain ->
                chain.proceed(prepare(chain.request(), userAgent))
            }
            .addNetworkInterceptor { chain ->
                // Check every follow-up before transmitting headers or a replayable request body.
                chain.proceed(followUp(chain.call().request(), chain.request(), userAgent))
            }
            .build()
    }
}
