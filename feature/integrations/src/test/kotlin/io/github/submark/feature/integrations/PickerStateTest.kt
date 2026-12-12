package io.github.submark.feature.integrations

import com.google.common.truth.Truth.assertThat
import io.github.submark.feature.integrations.data.ai.AiRecognitionService
import io.github.submark.feature.integrations.data.ai.RecognitionResult
import io.github.submark.feature.integrations.data.icons.IconPackIcon
import io.github.submark.feature.integrations.data.icons.IconPreview
import io.github.submark.feature.integrations.data.icons.matchingIcons
import io.github.submark.feature.integrations.ui.ai.AiRecognitionUiState
import io.github.submark.feature.integrations.ui.iconpicker.SearchRequest
import kotlinx.coroutines.Job
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PickerStateTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun newImageClearsOldSelectionEvenWhenImportOrRecognitionFails() {
        val old = AiRecognitionUiState(imagePath = "A", results = listOf(RecognitionResult("old")), selected = setOf(0), consumed = 1)
        val next = old.nextImage("B")
        assertThat(next.results).isEmpty()
        assertThat(next.selected).isEmpty()
        assertThat(next.consumed).isEqualTo(0)
        val failed = next.finish(next.requestId, Result.failure(IllegalStateException()))
        assertThat(failed.error).isNotNull()
        assertThat(failed.finish(old.requestId, Result.success(old.results))).isEqualTo(failed)
        assertThat(failed.remaining).isEmpty()
    }

    @Test fun emptyArraysAreSuccessfulButMalformedPayloadsFail() {
        assertThat(AiRecognitionService.parsePayload("[]")).isEmpty()
        assertThat(AiRecognitionService.parsePayload("""{"items":[]}""")).isEmpty()
        assertThat(AiRecognitionService.parsePayload("not json")).isNull()
        assertThat(AiRecognitionService.parsePayload("[{}]")).isNull()
        val state = AiRecognitionUiState().finish(0, Result.success(emptyList()))
        assertThat(state.analyzed).isTrue()
        assertThat(state.error).isNull()
    }

    @Test fun aliasesAreSearchableButGridKeysAreUnique() {
        val icons = listOf(IconPackIcon("App", "a"), IconPackIcon("Alias", "a"), IconPackIcon("Other", "b"))
        assertThat(icons.matchingIcons("").map { it.url }).containsExactly("a", "b")
        assertThat(icons.matchingIcons("alias").single().url).isEqualTo("a")
    }

    @Test fun searchRejectsLateResponsesEvenAfterReturningToSameRegion() {
        val request = SearchRequest()
        val first = request.begin("a", "US")
        val job = Job()
        request.job = job
        assertThat(request.matches(first, "a", "CN")).isFalse()
        assertThat(request.matches(first, "b", "US")).isFalse()
        val latest = request.begin("a", "US")
        assertThat(job.isCancelled).isTrue()
        assertThat(request.matches(first, "a", "US")).isFalse()
        assertThat(request.matches(latest, "a", "US")).isTrue()
    }

    @Test fun cancelledPhotoLeavesNoPngAndConfirmationMovesOnlyOnce() {
        val cache = folder.newFolder("cache")
        val files = folder.newFolder("files")
        val preview = IconPreview(cache, files)
        preview.file.parentFile!!.mkdirs()
        preview.file.writeText("temporary")
        preview.discard()
        assertThat(preview.file.exists()).isFalse()
        assertThat(files.listFiles()).isEmpty()
        preview.file.writeText("chosen")
        assertThat(preview.persist()).isTrue()
        assertThat(preview.file.exists()).isFalse()
        assertThat(files.listFiles()!!.single().readText()).isEqualTo("chosen")
    }
}
