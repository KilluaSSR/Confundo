package killua.dev.confundo.ui.pages.home

import killua.dev.arsenal.appmanager.AppListState
import killua.dev.arsenal.appmanager.AppQuery
import killua.dev.arsenal.appmanager.AppSort
import killua.dev.arsenal.appmanager.appTextMatches
import killua.dev.arsenal.appmanager.applyAppQuery

data class AppListItem(
    val packageName: String,
    val appName: String,
    val isSystemApp: Boolean,
    val isSpoofingEnabled: Boolean,
)

enum class AppStatusFilter { All, Enabled, Disabled }

enum class AppSortOrder { NameAsc, NameDesc, EnabledFirst }

internal data class FilterApps(
    val searchQuery: String,
    val showSystemApps: Boolean = true,
    val status: AppStatusFilter = AppStatusFilter.All,
    val sort: AppSortOrder = AppSortOrder.NameAsc,
) {
    operator fun invoke(apps: List<AppListItem>): AppListState<AppListItem> {
        val order = when (sort) {
            AppSortOrder.NameAsc -> AppSort.NameAsc
            AppSortOrder.NameDesc -> AppSort.NameDesc
            AppSortOrder.EnabledFirst -> AppSort.PriorityFirst
        }
        val query = AppQuery<AppListItem>(
            text = searchQuery,
            predicates = listOf(
                { showSystemApps || !it.isSystemApp },
                {
                    when (status) {
                        AppStatusFilter.All -> true
                        AppStatusFilter.Enabled -> it.isSpoofingEnabled
                        AppStatusFilter.Disabled -> !it.isSpoofingEnabled
                    }
                },
            ),
            comparator = order.comparator(compareBy<AppListItem> { it.appName.lowercase() }) {
                it.isSpoofingEnabled
            },
        )
        return AppListState(apps, apps.applyAppQuery(query) { app, text ->
            appTextMatches(text, app.appName, app.packageName)
        })
    }
}
