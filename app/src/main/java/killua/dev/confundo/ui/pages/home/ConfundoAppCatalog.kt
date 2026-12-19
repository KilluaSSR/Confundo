package killua.dev.confundo.ui.pages.home

import android.content.Context
import android.content.pm.ApplicationInfo
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import killua.dev.arsenal.core.coroutine.DispatcherProvider
import killua.dev.arsenal.core.di.ApplicationScope
import killua.dev.arsenal.utils.packages.AppCatalog
import killua.dev.arsenal.utils.packages.PackageManagerAppCatalog
import killua.dev.arsenal.utils.packages.isSystem
import killua.dev.arsenal.utils.packages.queryInstalledApplications
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/** Share a single package receiver and scan across home and both privacy screens. */
@Singleton
class ConfundoAppCatalog @Inject constructor(
    @ApplicationContext context: Context,
    @ApplicationScope scope: CoroutineScope,
    dispatchers: DispatcherProvider,
) : AppCatalog<AppListItem> {
    private val failures = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val loadFailures = failures.asSharedFlow()

    // Only accessed by the catalog's serialized query. A failed refresh must not erase selection.
    private var lastScan: List<ApplicationInfo> = emptyList()
    private val catalog = PackageManagerAppCatalog(
        context = context,
        scope = scope,
        dispatcher = dispatchers.io,
        query = { pm ->
            try {
                queryInstalledApplications(pm).also { lastScan = it }
            } catch (_: RuntimeException) {
                failures.tryEmit(Unit)
                lastScan
            }
        },
        // Deliberately include low UIDs; do not use isUserVisibleApp here.
        include = { info -> info.packageName != context.packageName },
        transform = { info, pm ->
            AppListItem(
                packageName = info.packageName,
                appName = runCatching { pm.getApplicationLabel(info).toString() }.getOrDefault(info.packageName),
                isSystemApp = info.isSystem(),
                isSpoofingEnabled = false,
            )
        },
    )

    override val apps = catalog.apps
    override suspend fun refresh() = catalog.refresh()
}
