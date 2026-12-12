package io.github.submark.core.ui.component

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import io.github.submark.core.ui.R

@Composable
fun RateNotice(unconvertedCount: Int, estimatedCount: Int) {
    if (unconvertedCount > 0) Text(
        stringResource(R.string.ui_unconverted_count, unconvertedCount),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.error,
    )
    if (estimatedCount > 0) Text(
        stringResource(R.string.ui_estimated_count, estimatedCount),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
