package io.github.submark.feature.widget

import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import io.github.submark.core.data.change.AppStartListener
import io.github.submark.core.data.change.SubscriptionChangeListener
import javax.inject.Inject

/** Updates all widgets after subscription mutations. */
class WidgetChangeListener @Inject constructor(
    @param:ApplicationContext private val context: Context,
) : SubscriptionChangeListener {
    override suspend fun onSubscriptionsChanged(ids: Set<String>?) {
        WidgetRefresher.updateAll(context)
    }
}

/** On every launch: refresh widgets and keep the periodic rollover worker scheduled. */
class WidgetAppStartListener @Inject constructor(
    private val settings: io.github.submark.core.data.settings.SettingsRepository,
    @param:ApplicationContext private val context: Context,
) : AppStartListener {
    override suspend fun onAppStart() {
        runCatching { WidgetRefreshWorker.schedule(context) }
        settings.settings.map { it.security.hasPasscode }.distinctUntilChanged().collect {
            WidgetRefresher.updateAll(context)
        }
    }
}

@Module
@InstallIn(SingletonComponent::class)
object WidgetModule {
    @Provides
    @IntoSet
    fun provideChangeListener(listener: WidgetChangeListener): SubscriptionChangeListener = listener

    @Provides
    @IntoSet
    fun provideAppStartListener(listener: WidgetAppStartListener): AppStartListener = listener
}
