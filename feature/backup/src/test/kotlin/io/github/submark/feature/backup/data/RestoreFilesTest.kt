package io.github.submark.feature.backup.data

import com.google.common.truth.Truth.assertThat
import io.github.submark.core.data.backup.safePhotoFile
import io.github.submark.core.data.result.DataError
import io.github.submark.core.data.result.DataResult
import io.github.submark.core.model.BackupJob
import io.github.submark.core.model.BackupJobKind
import io.github.submark.core.model.BackupJobPhase
import io.github.submark.core.model.ExportBundle
import io.github.submark.core.model.ImportResult
import io.github.submark.core.model.RestoreMode
import io.github.submark.core.model.SubscriptionPhoto
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.time.Instant

class RestoreFilesTest {
    @get:Rule val temp = TemporaryFolder()
    private val now = Instant.EPOCH
    private val success = DataResult.Success(ImportResult(emptyMap()))

    private fun document(vararg names: String): ExportImport.Outcome {
        val photos = names.map { SubscriptionPhoto(subscriptionId = "sub", fileName = it, createdAt = now) }
        return ExportImport.Outcome(
            ExportBundle(appVersion = "1", createdAt = now, subscriptionPhotos = photos),
            names.associateWith { "new".encodeToByteArray() },
        )
    }

    @Test fun failedDatabaseImportLeavesPhotosAloneAndCleansStage() = runTest {
        val dir = temp.newFolder("photos")
        val local = File(dir, "a").apply { writeText("original") }
        val failure = DataResult.Failure(DataError.Stale)
        val result = ExportImport.restore(document("a", "b"), RestoreMode.EXACT, dir) { _, _ ->
            assertThat(local.readText()).isEqualTo("original")
            assertThat(File(dir, "b").exists()).isFalse()
            failure
        }
        assertThat(result).isEqualTo(failure)
        assertThat(local.readText()).isEqualTo("original")
        assertThat(dir.list()!!.toList()).containsExactly("a")
        assertThat(temp.root.list()!!.toList()).containsExactly("photos")
    }

    @Test fun mergeKeepsExistingFilesAndReplacementPublishesOnlyAfterSuccess() = runTest {
        val dir = temp.newFolder("photos")
        val local = File(dir, "a").apply { writeText("original") }
        val doc = document("a", "b")
        assertThat(ExportImport.restore(doc, RestoreMode.MERGE, dir) { _, _ -> success }).isEqualTo(success)
        assertThat(local.readText()).isEqualTo("original")
        assertThat(File(dir, "b").readText()).isEqualTo("new")
        assertThat(ExportImport.restore(doc, RestoreMode.REPLACE_MATCHING, dir) { _, _ ->
            assertThat(local.readText()).isEqualTo("original")
            success
        }).isEqualTo(success)
        assertThat(local.readText()).isEqualTo("new")
    }

    @Test fun lateConflictRollsBackReplacementsAndNewFiles() = runTest {
        val dir = temp.newFolder("photos")
        val local = File(dir, "a").apply { writeText("original") }
        val result = ExportImport.restore(document("a", "b", "c"), RestoreMode.EXACT, dir) { _, _ ->
            File(dir, "c").mkdir()
            success
        }
        assertThat(result.errorOrNull()).isInstanceOf(DataError.Storage::class.java)
        assertThat(local.readText()).isEqualTo("original")
        assertThat(File(dir, "b").exists()).isFalse()
        assertThat(temp.root.list()!!.toList()).containsExactly("photos")
    }

    @Test fun unsafeTargetFailsBeforeDatabaseImport() = runTest {
        val dir = temp.newFolder("photos")
        val outside = temp.newFile("outside").apply { writeText("keep") }
        var called = false
        val result = ExportImport.restore(document("../outside"), RestoreMode.EXACT, dir) { _, _ ->
            called = true
            success
        }
        assertThat(called).isFalse()
        assertThat(result.isSuccess).isFalse()
        assertThat(outside.readText()).isEqualTo("keep")
        assertThat(safePhotoFile(dir, "../outside")).isNull()
    }

    @Test fun symlinkCannotExposeExternalPhoto() {
        val dir = temp.newFolder("photos")
        val outside = temp.newFile("private")
        try {
            Files.createSymbolicLink(File(dir, "photo").toPath(), outside.toPath())
        } catch (e: java.nio.file.FileSystemException) {
            org.junit.Assume.assumeNoException(e)
        }
        assertThat(safePhotoFile(dir, "photo")).isNull()
        assertThat(ExportImport.hasPhotos(document("photo").bundle, dir)).isFalse()
    }

    private fun job(file: File) = BackupJob(
        id = "test", profileId = "profile", kind = BackupJobKind.BACKUP, phase = BackupJobPhase.UPLOADING_PAYLOAD,
        startedAt = now, stagedPayloadPath = file.absolutePath,
    )

    @Test fun legacyResumePersistsPlainPathAndNeverReusesCiphertext() = runTest {
        val plain = temp.newFile("payload-test.bin").apply { writeText("plain") }
        val cipher = temp.newFile("payload-test.enc.bin").apply { writeText("cipher") }
        val saved = mutableListOf<BackupJob>()
        val resumed = migrateLegacyPayload(job(cipher), now) { saved += it }!!
        assertThat(saved.single()).isEqualTo(resumed)
        assertThat(File(resumed.stagedPayloadPath!!).readText()).isEqualTo("plain")
        assertThat(migrateLegacyPayload(resumed, now) { error("already migrated") }).isEqualTo(job(plain))
    }

    @Test fun missingPlaintextRetiresJobAndRequestsFreshExport() = runTest {
        val cipher = temp.newFile("payload-test.enc.bin")
        val saved = mutableListOf<BackupJob>()
        assertThat(migrateLegacyPayload(job(cipher), now) { saved += it }).isNull()
        assertThat(saved.single().phase).isEqualTo(BackupJobPhase.FAILED)
        assertThat(saved.single().stagedPayloadPath).isNull()
        assertThat(cipher.exists()).isFalse()
    }
}
