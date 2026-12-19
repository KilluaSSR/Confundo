package killua.dev.confundo.ui.pages.home

import android.content.Context
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import killua.dev.arsenal.appmanager.AppListState
import killua.dev.arsenal.appmanager.SelectionState
import killua.dev.arsenal.core.coroutine.DispatcherProvider
import killua.dev.arsenal.core.mvvm.BaseViewModel
import killua.dev.arsenal.core.mvvm.UiEffect
import killua.dev.arsenal.core.mvvm.UiIntent
import killua.dev.arsenal.core.mvvm.UiState
import killua.dev.arsenal.core.overlay.OverlayController
import killua.dev.arsenal.navigation.Navigator
import killua.dev.arsenal.navigation.generated.GeneratedRoutes
import killua.dev.confundo.R
import killua.dev.confundo.data.ConfigRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.runningFold

enum class HomePhase { Loading, Ready }

data class HomeUiState(
    val phase: HomePhase = HomePhase.Loading,
    val appList: AppListState<AppListItem> = AppListState(),
    val showSystemApps: Boolean = false,
    val isRefreshing: Boolean = false,
    val searchQuery: String = "",
    val statusFilter: AppStatusFilter = AppStatusFilter.All,
    val sortOrder: AppSortOrder = AppSortOrder.NameAsc,
    val selection: SelectionState<String> = SelectionState(),
) : UiState {
    val visibleApps get() = appList.visibleApps
    val visiblePackages get() = visibleApps.map { it.packageName }
    val allVisibleSelected get() = selection.active && selection.allVisibleSelected(visiblePackages)
    internal val filter get() = FilterApps(searchQuery, showSystemApps, statusFilter, sortOrder)
}

private sealed interface CatalogChange {
    data class Installed(val apps: List<AppListItem>) : CatalogChange
    data class Enabled(val values: Map<String, Boolean>) : CatalogChange
}

sealed interface HomeIntent : UiIntent {
    data object Refresh : HomeIntent
    data object ToggleSystemApps : HomeIntent
    data object ApplyToAll : HomeIntent
    data class ToggleSelect(val pkg: String) : HomeIntent
    data object ClearSelection : HomeIntent
    data object ToggleSelectAllVisible : HomeIntent
    data class BatchSetEnabled(val enabled: Boolean) : HomeIntent
    data class BatchSetNativeHook(val enabled: Boolean) : HomeIntent
    data class BatchSetAutoReset(val autoReset: Boolean) : HomeIntent
    data class ApplyTemplate(val templateId: String) : HomeIntent
    data class SetSearchQuery(val query: String) : HomeIntent
    data class SetStatusFilter(val filter: AppStatusFilter) : HomeIntent
    data class SetSortOrder(val order: AppSortOrder) : HomeIntent
    data class OpenAppDetail(val pkg: String) : HomeIntent
    data object OpenTemplateManage : HomeIntent
}

sealed interface HomeEffect : UiEffect

@HiltViewModel
class HomeViewModel @Inject constructor(
    private val catalog: ConfundoAppCatalog,
    dispatchers: DispatcherProvider,
    private val repository: ConfigRepository,
    private val navigator: Navigator,
    private val overlay: OverlayController,
    @param:ApplicationContext private val context: Context,
) : BaseViewModel<HomeUiState, HomeIntent, HomeEffect>(HomeUiState()) {

    init {
        catalog.loadFailures.launchInScope { notify(context.getString(R.string.home_load_failed)) }
        // Serialize full scans and partial invalidations so a slow scan cannot overwrite a newer edit.
        val changes: Flow<CatalogChange> = merge(
            catalog.apps.map { CatalogChange.Installed(it) },
            repository.enabledChanges().map { CatalogChange.Enabled(it) },
        )
        val apps = changes.runningFold<CatalogChange, List<AppListItem>?>(null) { previous, change ->
            when (change) {
                is CatalogChange.Installed -> {
                    val enabled = repository.enabledStates(change.apps.map { it.packageName })
                    setState { if (isRefreshing) copy(isRefreshing = false) else this }
                    change.apps.map { it.copy(isSpoofingEnabled = enabled[it.packageName] == true) }
                }
                is CatalogChange.Enabled -> previous?.map { app ->
                    val enabled = change.values[app.packageName]
                    if (enabled == null) app else app.copy(isSpoofingEnabled = enabled)
                }
            }
        }.filterNotNull()
        combine(apps, uiState.map { it.filter }.distinctUntilChanged()) { items, filter ->
            filter to filter(items)
        }.flowOn(dispatchers.default).launchInScope { (filter, list) ->
            setState {
                if (this.filter != filter) this else copy(
                    phase = HomePhase.Ready,
                    appList = list,
                    selection = list.reconcile(selection, appList) { it.packageName },
                )
            }
        }
    }

    override suspend fun handleIntent(intent: HomeIntent) {
        when (intent) {
            HomeIntent.Refresh -> {
                setState { copy(isRefreshing = true) }
                catalog.refresh()
            }
            HomeIntent.ToggleSystemApps -> toggleSystemApps()
            HomeIntent.ApplyToAll -> applyToAll()
            is HomeIntent.ToggleSelect -> setState { copy(selection = selection.toggle(intent.pkg)) }
            HomeIntent.ClearSelection -> setState { copy(selection = selection.clear()) }
            HomeIntent.ToggleSelectAllVisible -> setState {
                copy(selection = selection.toggleAllVisible(visiblePackages))
            }
            is HomeIntent.BatchSetEnabled -> batchSetEnabled(intent.enabled)
            is HomeIntent.BatchSetNativeHook -> batchSetNativeHook(intent.enabled)
            is HomeIntent.BatchSetAutoReset -> batchSetAutoReset(intent.autoReset)
            is HomeIntent.ApplyTemplate -> applyTemplate(intent.templateId)
            is HomeIntent.SetSearchQuery -> setState { copy(searchQuery = intent.query) }
            is HomeIntent.SetStatusFilter -> setState { copy(statusFilter = intent.filter) }
            is HomeIntent.SetSortOrder -> setState { copy(sortOrder = intent.order) }
            is HomeIntent.OpenAppDetail -> navigator.navigate(GeneratedRoutes.appDetailPage(intent.pkg))
            HomeIntent.OpenTemplateManage -> navigator.navigate(GeneratedRoutes.TEMPLATE_MANAGE_PAGE)
        }
    }

    private fun notify(message: String) {
        overlay.snackbar(message)
    }

    private fun toggleSystemApps() {
        setState { copy(showSystemApps = !showSystemApps) }
    }

    private suspend fun applyToAll() {
        val current = currentState
        val scopeApps = current.appList.apps.filter { app ->
            !app.isSystemApp || current.showSystemApps
        }
        repository.batch {
            scopeApps.forEach { app ->
                if (!app.isSpoofingEnabled) {
                    repository.applyRandom(app.packageName, autoReset = false)
                } else {
                    repository.fillUnsetFields(app.packageName)
                }
            }
        }
        notify(context.getString(R.string.apply_all_done))
    }

    private suspend fun batchSetEnabled(enabled: Boolean) {
        val pkgs = currentState.selection.snapshot()
        setState { copy(selection = selection.clear()) }
        repository.batch { pkgs.forEach { repository.setEnabled(it, enabled) } }
        val res = if (enabled) R.string.feedback_enabled_done else R.string.feedback_disabled_done
        notify(context.getString(res, pkgs.size))
    }

    private suspend fun batchSetNativeHook(enabled: Boolean) {
        val pkgs = currentState.selection.snapshot()
        setState { copy(selection = selection.clear()) }
        repository.batch {
            pkgs.forEach { pkg ->
                if (enabled) repository.setEnabled(pkg, true)
                repository.setAppNativeHook(pkg, enabled)
            }
        }
        val res = if (enabled) R.string.feedback_native_on_done else R.string.feedback_native_off_done
        notify(context.getString(res, pkgs.size))
    }

    private suspend fun batchSetAutoReset(autoReset: Boolean) {
        val pkgs = currentState.selection.snapshot()
        setState { copy(selection = selection.clear()) }
        repository.batch { pkgs.forEach { repository.setAutoReset(it, autoReset) } }
        val res = if (autoReset) R.string.feedback_reset_on_done else R.string.feedback_reset_off_done
        notify(context.getString(res, pkgs.size))
    }

    private suspend fun applyTemplate(templateId: String) {
        val pkgs = currentState.selection.snapshot()
        setState { copy(selection = selection.clear()) }
        repository.batch { pkgs.forEach { repository.applyTemplate(it, templateId) } }
        notify(context.getString(R.string.feedback_apply_template_done, pkgs.size))
    }

    suspend fun loadTemplates(): List<TemplateItem> =
        repository.getTemplates().map { TemplateItem(it.id, it.name) }
}
