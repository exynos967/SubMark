package io.github.submark.core.ui.component

import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.window.SecureFlagPolicy

val LocalAppLocked = compositionLocalOf { false }
val LocalSecurePolicy = compositionLocalOf { SecureFlagPolicy.Inherit }
val LocalHapticsEnabled = compositionLocalOf { true }

@Composable
fun appHaptics() = LocalHapticFeedback.current.whenEnabled(LocalHapticsEnabled.current)

internal fun HapticFeedback.whenEnabled(enabled: Boolean) = takeIf { enabled }
