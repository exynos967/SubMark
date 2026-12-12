package io.github.submark.core.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import io.github.submark.core.data.backup.PhotoStaging
import io.github.submark.core.data.backup.RESTORE_STAGING_DIR
import io.github.submark.core.data.result.DataError
import io.github.submark.core.model.ExportBundle
import io.github.submark.core.model.RestoreMode
import io.github.submark.core.model.SubscriptionPhoto
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.io.IOException
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
class PhotoRestoreTest {
    private lateinit var h: TestHarness
    private val files = ApplicationProvider.getApplicationContext<Context>().filesDir
    private val dir = File(files, "photos")
    private val original = File(dir, "image.jpg")
    private val staged = File(files, RESTORE_STAGING_DIR)
    private lateinit var local: SubscriptionPhoto

    @Before fun setUp() = runTest {
        h = TestHarness()
        h.seeder.seed()
        val sub = h.subscription()
        h.db.subscriptionDao().upsert(sub)
        dir.mkdirs()
        original.writeText("local")
        local = h.extras.addPhoto(sub.id, original.name).orFail()
    }

    @After fun close() = h.close()

    private fun incoming(vararg names: String): ExportBundle {
        val sub = h.subscription()
        return ExportBundle(
            appVersion = "1", createdAt = Instant.EPOCH, subscriptions = listOf(sub),
            subscriptionPhotos = names.map { local.copy(id = "new-$it", subscriptionId = sub.id, fileName = it) },
        )
    }

    @Test fun zipRequiresPhotoBytesExceptForSkippedMergeRows() = runTest {
        val doc = incoming("absent.png")
        for (mode in RestoreMode.entries) {
            val error = h.export.import(doc, mode, emptyMap()).errorOrNull() as DataError.Invalid
            assertThat(error.reason).isEqualTo(io.github.submark.core.data.result.InvalidReason.MISSING_PHOTO)
            assertThat(h.db.subscriptionDao().get(doc.subscriptions.single().id)).isNull()
        }
        h.export.import(h.export.export(), RestoreMode.MERGE, emptyMap()).orFail()
        assertThat(original.readText()).isEqualTo("local")
        h.export.import(doc, RestoreMode.MERGE).orFail()
    }

    @Test fun exactAndMergeRollbackRoomAndPublishedFilesOnLateFailure() = runTest {
        for (mode in listOf(RestoreMode.EXACT, RestoreMode.MERGE)) {
            val doc = incoming(original.name, "new.png")
            val bytes = doc.subscriptionPhotos.associate { it.fileName to "incoming".encodeToByteArray() }
            var reachedCommit = false
            val result = h.export.import(doc, mode, bytes) {
                reachedCommit = true
                assertThat(h.db.subscriptionDao().get(doc.subscriptions.single().id)).isNotNull()
                assertThat(File(dir, "new.png").readText()).isEqualTo("incoming")
                assertThat(original.readText()).isEqualTo(if (mode == RestoreMode.EXACT) "incoming" else "local")
                throw IOException("late failure")
            }
            assertThat(reachedCommit).isTrue()
            assertThat(result.errorOrNull()).isEqualTo(DataError.Storage("late failure"))
            assertThat(h.db.subscriptionDao().getAll().single().id).isEqualTo(local.subscriptionId)
            assertThat(h.db.subscriptionExtrasDao().getAllPhotos()).containsExactly(local)
            assertThat(original.readText()).isEqualTo("local")
            assertThat(dir.list()!!.toList()).containsExactly(original.name)
            assertThat(staged.list()!!.toList()).isEmpty()
        }
    }

    @Test fun publicationFailureAfterFirstReplacementRestoresFileAndDatabase() = runTest {
        File(dir, "invalid").mkdir()
        val doc = incoming(original.name, "invalid")
        val bytes = doc.subscriptionPhotos.associate { it.fileName to "incoming".encodeToByteArray() }
        val result = h.export.import(doc, RestoreMode.EXACT, bytes)
        assertThat(result.errorOrNull()).isInstanceOf(DataError.Storage::class.java)
        assertThat(original.readText()).isEqualTo("local")
        assertThat(h.db.subscriptionExtrasDao().getAllPhotos()).containsExactly(local)
        assertThat(h.db.subscriptionDao().get(doc.subscriptions.single().id)).isNull()
    }

    @Test fun mergeRenamesConflictsAndDeletingNewRowCannotDeleteOriginal() = runTest {
        val doc = incoming(original.name)
        repeat(2) {
            h.export.import(doc, RestoreMode.MERGE, mapOf(original.name to "incoming".encodeToByteArray())).orFail()
        }
        val added = h.db.subscriptionExtrasDao().getAllPhotos().single { it.id != local.id }
        val image = File(dir, added.fileName)
        assertThat(image.extension).isEqualTo("jpg")
        assertThat(image.readText()).isEqualTo("incoming")
        assertThat(original.readText()).isEqualTo("local")
        assertThat(dir.list()!!.size).isEqualTo(2)
        h.extras.deletePhoto(added).orFail()
        h.extras.deleteUnreferencedPhotos(listOf(added.fileName, original.name)) { File(dir, it).delete() }
        assertThat(image.exists()).isFalse()
        assertThat(original.readText()).isEqualTo("local")
    }

    @Test fun replaceMatchingPreservesPhotoOfUnrelatedRowButCanReplaceItsOwnFile() = runTest {
        val doc = incoming(original.name)
        h.export.import(doc, RestoreMode.REPLACE_MATCHING, mapOf(original.name to "new".encodeToByteArray())).orFail()
        val dao = h.db.subscriptionExtrasDao()
        val imported = dao.getAllPhotos().single { it.id != local.id }
        val separate = File(dir, imported.fileName)
        assertThat(separate.name).isNotEqualTo(original.name)
        assertThat(separate.extension).isEqualTo("jpg")
        assertThat(separate.readText()).isEqualTo("new")
        assertThat(original.readText()).isEqualTo("local")

        val update = doc.copy(subscriptionPhotos = listOf(imported))
        h.export.import(update, RestoreMode.REPLACE_MATCHING, mapOf(separate.name to "updated".encodeToByteArray())).orFail()
        assertThat(dao.getAllPhotos()).containsExactly(local, imported)
        assertThat(separate.readText()).isEqualTo("updated")
        assertThat(original.readText()).isEqualTo("local")
    }

    @Test fun nextImportWaitsForFailedPublicationToRollBackAndCleanItsStage() = runTest {
        val published = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val first = async {
            h.export.import(incoming(original.name), RestoreMode.EXACT, mapOf(original.name to "first".encodeToByteArray())) {
                published.complete(Unit)
                release.await()
                throw IOException("rollback")
            }
        }
        published.await()
        val second = async(start = CoroutineStart.UNDISPATCHED) {
            h.export.import(incoming(original.name), RestoreMode.EXACT, mapOf(original.name to "second".encodeToByteArray())) {
                assertThat(staged.list()!!.size).isEqualTo(1)
                assertThat(original.readText()).isEqualTo("second")
            }
        }
        assertThat(original.readText()).isEqualTo("first")
        release.complete(Unit)
        assertThat(first.await().errorOrNull()).isEqualTo(DataError.Storage("rollback"))
        second.await().orFail()
        assertThat(original.readText()).isEqualTo("second")
        assertThat(staged.list()!!.toList()).isEmpty()
    }

    @Test fun legacySharedFileSurvivesUntilLastReferenceIsRemoved() = runTest {
        val other = h.extras.addPhoto(local.subscriptionId, original.name).orFail()
        for (row in listOf(other, local)) {
            h.extras.deletePhoto(row).orFail()
            h.extras.deleteUnreferencedPhotos(listOf(row.fileName)) { File(dir, it).delete() }
            assertThat(original.exists()).isEqualTo(row == other)
        }
    }

    @Test fun cancellationPropagatesAndUndoesPublication() = runTest {
        val failure = runCatching {
            h.export.import(incoming(original.name), RestoreMode.EXACT, mapOf(original.name to byteArrayOf(1))) {
                throw CancellationException("cancel")
            }
        }.exceptionOrNull()
        assertThat(failure).isInstanceOf(CancellationException::class.java)
        assertThat(original.readText()).isEqualTo("local")
        assertThat(h.db.subscriptionExtrasDao().getAllPhotos()).containsExactly(local)
    }

    @Test fun editStagingPublishesOnlyCommittedFilesAndRecoversInterruptedSave() = runTest {
        val cache = ApplicationProvider.getApplicationContext<Context>().cacheDir
        val staging = PhotoStaging(cache, files)
        val pending = staging.create("pending.jpg")!!
        pending.writeText("new")
        assertThat(pending.parentFile).isEqualTo(File(cache, "photo-staging"))
        assertThat(File(dir, pending.name).exists()).isFalse()
        assertThat(staging.ready(listOf(pending.name))).isTrue()
        assertThat(staging.ready(listOf(original.name))).isFalse()
        assertThat(staging.file("../image.jpg")).isNull()
        val discarded = staging.create("discard.jpg")!!
        staging.discard(listOf(discarded.name))
        assertThat(discarded.exists()).isFalse()
        val abandoned = staging.create("abandoned.jpg")!!
        h.extras.addPhoto(local.subscriptionId, pending.name).orFail()
        h.extras.finishStagedPhotos(staging, listOf(pending.name))
        assertThat(File(dir, pending.name).readText()).isEqualTo("new")
        assertThat(pending.exists()).isFalse()
        assertThat(abandoned.exists()).isTrue()
        val late = staging.create("late.jpg")!!
        late.writeText("recovered")
        h.extras.addPhoto(local.subscriptionId, late.name).orFail()
        h.extras.finishStagedPhotos(PhotoStaging(cache, files))
        assertThat(File(dir, late.name).readText()).isEqualTo("recovered")
        assertThat(abandoned.exists()).isFalse()
        assertThat(original.readText()).isEqualTo("local")
    }
}
