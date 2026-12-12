package io.github.submark.feature.integrations.share

import io.github.submark.feature.integrations.data.catchingFailure
import java.io.File
import java.nio.file.Files
import java.util.UUID

/** A random private filename is the durable token registration. Rename consumes it atomically. */
object SharedImages {
    fun directory(cache: File): File = File(cache, "ai-share").apply {
        check(!Files.isSymbolicLink(toPath()))
        check(isDirectory || mkdirs())
    }

    fun register(cache: File, file: File): String {
        require(allowed(cache, file))
        val token = UUID.randomUUID().toString()
        check(file.renameTo(File(directory(cache), "$token.pending")))
        return token
    }

    fun consume(cache: File, token: String): File? = catchingFailure {
        require(UUID.fromString(token).toString() == token)
        val dir = directory(cache)
        val pending = File(dir, "$token.pending")
        require(!Files.isSymbolicLink(pending.toPath()))
        val image = File(dir, "${UUID.randomUUID()}.jpg")
        image.takeIf { pending.renameTo(it) && allowed(cache, it) }
    }.getOrNull()

    fun allowed(cache: File, file: File): Boolean = catchingFailure {
        val dir = directory(cache)
        file.parentFile == dir && file.extension == "jpg" && file.isFile &&
            !Files.isSymbolicLink(file.toPath()) && file.canonicalFile.parentFile == dir.canonicalFile
    }.getOrDefault(false)
}
