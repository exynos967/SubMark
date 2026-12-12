package io.github.submark.feature.backup.data

import com.google.common.truth.Truth.assertThat
import io.github.submark.core.data.backup.ExportService
import io.github.submark.core.data.result.DataError
import io.github.submark.core.data.result.InvalidReason
import io.github.submark.core.model.BackupJob
import io.github.submark.core.model.BackupJobKind
import io.github.submark.core.model.BackupJobPhase
import io.github.submark.core.model.ExportBundle
import io.github.submark.core.model.SubscriptionPhoto
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.time.Instant
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class BackupSafetyTest {
    @get:Rule val temp = TemporaryFolder()

    private val manifest = BackupManifest(
        manifestVersion = 2, createdAt = Instant.EPOCH.toString(), appVersion = "1", device = "test",
        payloadFileName = "backup.bin", sizeBytes = 20, sha256 = "ab".repeat(32), encrypted = true,
        kdfName = BackupCrypto.KDF_NAME, kdfIterations = 10_000, kdfSaltHex = "ab".repeat(16), nonceHex = "12".repeat(12),
    )

    @Test fun invalidKdfAndDowngradeAreRejectedBeforeDownload() {
        for (invalid in listOf(
            manifest.copy(kdfName = "unknown"), manifest.copy(kdfIterations = 9999),
            manifest.copy(kdfIterations = Int.MAX_VALUE), manifest.copy(kdfIterations = null),
            manifest.copy(kdfSaltHex = "a".repeat(31)), manifest.copy(kdfSaltHex = "+1".repeat(16)),
            manifest.copy(nonceHex = "zz".repeat(12)), manifest.copy(nonceHex = "ab".repeat(13)),
        )) assertThat(invalid.validationFailure(true)).isEqualTo(BackupRunner.RestoreFailure.InvalidManifest)
        val plain = manifest.copy(encrypted = false)
        assertThat(plain.validationFailure(true)).isEqualTo(BackupRunner.RestoreFailure.EncryptionRequired)
        assertThat(plain.validationFailure(false)).isNull()
    }

    @Test fun v2AuthenticatesMetadataWhileLegacyDecryptsWithoutAad() {
        val password = "test password".toCharArray()
        val data = "test".encodeToByteArray()
        val params = manifest.params()
        val encrypted = BackupCrypto.encrypt(data, password, params, manifest.aad())
        assertThat(BackupCrypto.decrypt(encrypted, password, params, manifest.aad())).isEqualTo(data)
        for (changed in listOf(manifest.copy(createdAt = "later"), manifest.copy(payloadFileName = "other.bin"),
            manifest.copy(exportVersion = 99), manifest.copy(manifestVersion = 1))) {
            assertThrows(BackupCrypto.WrongPasswordException::class.java) {
                BackupCrypto.decrypt(encrypted, password, params, changed.aad())
            }
        }
        val legacy = manifest.copy(manifestVersion = 1)
        val decoded = Json.decodeFromString(BackupManifest.serializer(), Json.encodeToString(BackupManifest.serializer(), legacy))
        val old = BackupCrypto.encrypt(data, password, params, null)
        assertThat(BackupCrypto.decrypt(old, password, decoded.params(), decoded.aad())).isEqualTo(data)
    }

    @Test fun firstWriteFailureAndCancellationReleaseFlight() = runTest {
        val flight = Mutex()
        val job = BackupJob(id = "restore", profileId = "profile", kind = BackupJobKind.RESTORE,
            phase = BackupJobPhase.DOWNLOADING, startedAt = Instant.EPOCH)
        val failure = flight.restoreFlight(job, { error("upsert failed") }) { throw AssertionError() }
        assertThat(failure).isInstanceOf(BackupRunner.RestoreOutcome.Failed::class.java)
        val canceled = runCatching { flight.restoreFlight(job, { throw CancellationException() }) { throw AssertionError() } }
        assertThat(canceled.exceptionOrNull()).isInstanceOf(CancellationException::class.java)
        assertThat(flight.tryLock()).isTrue()
    }

    @Test fun remoteDocumentIncludesPhotosAndAlsoAcceptsLegacyJson() {
        val dir = temp.newFolder("photos")
        val photo = SubscriptionPhoto(subscriptionId = "sub", fileName = "picture.png", createdAt = Instant.EPOCH)
        val bundle = ExportBundle(appVersion = "1", createdAt = Instant.EPOCH, subscriptionPhotos = listOf(photo))
        val json = Json.encodeToString(ExportBundle.serializer(), bundle)
        val bytes = byteArrayOf(1, 2, 3)
        File(dir, photo.fileName).writeBytes(bytes)
        val out = ByteArrayOutputStream()
        ExportImport.writeDocument(json, bundle, dir, out)
        val doc = ExportImport.readDocument(out.toByteArray().inputStream())
        assertThat(doc.bundleJson).isEqualTo(json)
        assertThat(doc.photos?.get(photo.fileName)).isEqualTo(bytes)
        assertThat(ExportImport.readDocument(json.byteInputStream())).isEqualTo(ExportImport.Document(json, null))
    }

    private fun zipped(text: String): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry("data.json"))
            zip.write(text.encodeToByteArray())
        }
        return out.toByteArray()
    }

    private fun decode(bytes: ByteArray) =
        ExportImport.decode(bytes.inputStream()) { ExportService.decode(Json, it) }

    @Test fun extremeAmountsFailInBothFormatsAndEmptyZipPhotosKeepTheirIdentity() {
        fun json(amount: String) = """{"appVersion":"1","createdAt":"1970-01-01T00:00:00Z","currencies":[{"code":"USD","name":"Dollar","symbol":"USD","usdRate":"$amount"}]}"""
        assertThat(decode(zipped(json("1"))).getOrNull()!!.photos).isEmpty()
        assertThat(decode(json("1").encodeToByteArray()).getOrNull()!!.photos).isNull()
        for (price in listOf("1e100000", "1e-100000", "1e80", "1e-79", "-1e79", "0".repeat(81))) {
            for (bytes in listOf(zipped(json(price)), json(price).encodeToByteArray())) {
                assertThat((decode(bytes).errorOrNull() as DataError.Invalid).reason).isEqualTo(InvalidReason.MALFORMED_EXPORT)
            }
        }
    }

    @Test fun exportRefusesMissingPhotosAndCountsCompressedHeaders() {
        val dir = temp.newFolder("photos")
        val photo = SubscriptionPhoto(subscriptionId = "sub", fileName = "picture.png", createdAt = Instant.EPOCH)
        val bundle = ExportBundle(appVersion = "1", createdAt = Instant.EPOCH, subscriptionPhotos = listOf(photo))
        val out = ByteArrayOutputStream()
        assertThrows(MissingPhotoException::class.java) { ExportImport.writeDocument("{}", bundle, dir, out) }
        assertThat(out.size()).isEqualTo(0)
        File(dir, photo.fileName).writeBytes(byteArrayOf(1))
        assertThrows(PayloadTooLargeException::class.java) {
            ExportImport.writeDocument("{}", bundle, dir, out, maxArchiveBytes = 128)
        }
        assertThat(out.size()).isAtMost(128)
    }

    @Test fun limitsApplyToUnknownZipEntriesAndChunkedInput() {
        val stream = ByteArray(100).inputStream()
        assertThrows(IOException::class.java) { LimitedInput(stream, 8).readBytes() }
        assertThat(stream.available()).isEqualTo(91)
        fun archive(count: Int, chunks: Int): ByteArray {
            val out = ByteArrayOutputStream()
            ZipOutputStream(out).use { zip ->
                zip.putNextEntry(ZipEntry("data.json"))
                zip.write("{}".encodeToByteArray())
                val zeros = ByteArray(1024)
                repeat(count) { index ->
                    zip.putNextEntry(ZipEntry("unknown$index"))
                    repeat(chunks) { zip.write(zeros) }
                }
            }
            return out.toByteArray()
        }
        for (bytes in listOf(archive(500, 0), archive(1, 10241), archive(7, 9600))) {
            assertThat((decode(bytes).errorOrNull() as DataError.Invalid).reason).isEqualTo(InvalidReason.PAYLOAD_TOO_LARGE)
        }
    }
}
