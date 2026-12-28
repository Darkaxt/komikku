package tachiyomi.presentation.widget

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import androidx.glance.appwidget.updateAll
import androidx.lifecycle.LifecycleCoroutineScope
import eu.kanade.tachiyomi.core.security.SecurityPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.updates.interactor.GetUpdates

class WidgetManager(
    private val getUpdates: GetUpdates,
    private val securityPreferences: SecurityPreferences,
) {

    fun Context.init(scope: LifecycleCoroutineScope) {
        // KMK -->
        hasWidgets
            .onStart { checkForWidgets(this@init) }
            .flatMapLatest { hasWidgets -> if (hasWidgets) widgetData() else emptyFlow() }
            // KMK <--
            .onEach {
                try {
                    UpdatesGridGlanceWidget().updateAll(this)
                    UpdatesGridCoverScreenGlanceWidget().updateAll(this)
                } catch (e: Exception) {
                    logcat(LogPriority.ERROR, e) { "Failed to update widget" }
                }
            }
            .flowOn(Dispatchers.Default)
            .launchIn(scope)
    }

    // KMK -->
    private fun widgetData() = combine(
        getUpdates.subscribe(read = false, after = BaseUpdatesGridGlanceWidget.DateLimit.toEpochMilli()),
        securityPreferences.useAuthenticator().changes(),
        transform = { a, b -> a to b },
    )
        .distinctUntilChanged { old, new ->
            old.second == new.second &&
                old.first.map { it.chapterId }.toSet() == new.first.map { it.chapterId }.toSet()
        }

    companion object {
        private val hasWidgets = MutableStateFlow(false)

        /** Looks whether there is a widget on the home screen, as there's nothing to keep up to date otherwise. */
        internal fun checkForWidgets(context: Context) {
            val appWidgetManager: AppWidgetManager? = AppWidgetManager.getInstance(context)
            hasWidgets.value = listOf(UpdatesGridGlanceReceiver::class, UpdatesGridCoverScreenGlanceReceiver::class)
                .any { appWidgetManager?.getAppWidgetIds(ComponentName(context, it.java))?.isNotEmpty() == true }
        }
    }
    // KMK <--
}
