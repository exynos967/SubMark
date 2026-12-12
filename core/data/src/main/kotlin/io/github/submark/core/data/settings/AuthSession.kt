package io.github.submark.core.data.settings

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

@Singleton
class AuthSession @Inject constructor() {
    private val locked = MutableStateFlow(true)
    val state = locked.asStateFlow()
    val unlocked get() = !locked.value

    private val epoch = MutableStateFlow(0L)
    val generations = epoch.asStateFlow()
    val generation get() = epoch.value

    @Synchronized fun lock() {
        locked.value = true
        epoch.value++
    }

    @Synchronized fun unlock(expectedGeneration: Long): Boolean {
        if (generation != expectedGeneration || unlocked) return false
        locked.value = false
        return true
    }
}
