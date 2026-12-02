package killua.dev.confundo.ui.pages.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavBackStackEntry
import killua.dev.arsenal.material.ArsenalTokens
import killua.dev.arsenal.material.components.application.ArsenalSearchBar
import killua.dev.arsenal.material.components.application.SearchExpansionMode
import killua.dev.arsenal.material.components.application.appListItems
import killua.dev.arsenal.material.templates.basics.EmptyView
import killua.dev.arsenal.material.templates.basics.LoadingView
import killua.dev.arsenal.material.templates.scaffolds.ArsenalDetailScaffold
import killua.dev.arsenal.navigation.annotation.NavDestination
import killua.dev.confundo.R

@OptIn(ExperimentalMaterial3Api::class)
@NavDestination(route = "copy_source/{pkg}")
@Composable
fun CopySourcePage(backStackEntry: NavBackStackEntry) {
    val viewModel: CopySourceViewModel = hiltViewModel()
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val targetPkg = backStackEntry.arguments?.getString("pkg").orEmpty()

    LaunchedEffect(targetPkg) { viewModel.dispatch(CopySourceIntent.Load(targetPkg)) }

    AppSelectScaffold(
        title = stringResource(R.string.template_pick_title),
        phase = state.phase,
        searchQuery = state.searchQuery,
        onSearchQueryChange = { viewModel.dispatch(CopySourceIntent.SetSearchQuery(it)) },
        items = state.visibleSources,
        emptyTitle = stringResource(R.string.template_pick_empty),
        onBack = { viewModel.dispatch(CopySourceIntent.Back) },
        onItemClick = { viewModel.dispatch(CopySourceIntent.Apply(it.packageName)) },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppSelectScaffold(
    title: String,
    phase: HomePhase,
    searchQuery: String,
    onSearchQueryChange: (String) -> Unit,
    items: List<AppListItem>,
    emptyTitle: String,
    onBack: () -> Unit,
    onItemClick: (AppListItem) -> Unit,
    selected: (AppListItem) -> Boolean = { false },
    trailing: @Composable RowScope.(AppListItem) -> Unit = {},
    actions: @Composable RowScope.() -> Unit = {},
    floatingActionButton: @Composable () -> Unit = {},
    listBottomPadding: Dp = ArsenalTokens.spacing.lg,
) {
    ArsenalDetailScaffold(
        backContentDescription = stringResource(R.string.cd_back),
        title = title,
        onBack = onBack,
        actions = actions,
        floatingActionButton = floatingActionButton,
    ) { padding ->
        when (phase) {
            HomePhase.Loading -> LoadingView(modifier = Modifier.padding(padding))
            HomePhase.Ready -> {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(padding),
                ) {
                    ArsenalSearchBar(
                        query = searchQuery,
                        onQueryChange = onSearchQueryChange,
                        placeholder = stringResource(R.string.search_hint),
                        expansionMode = SearchExpansionMode.Inline,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (items.isEmpty()) {
                        EmptyView(
                            icon = Icons.Rounded.Apps,
                            title = emptyTitle,
                        )
                    } else {
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(
                                start = ArsenalTokens.spacing.md,
                                end = ArsenalTokens.spacing.md,
                                top = ArsenalTokens.spacing.sm,
                                bottom = listBottomPadding.coerceAtLeast(16.dp),
                            ),
                            verticalArrangement = Arrangement.spacedBy(ArsenalTokens.spacing.xs),
                        ) {
                            appListItems(
                                items = items,
                                key = { it.packageName },
                                packageName = { it.packageName },
                                label = { it.appName },
                                selected = selected,
                                onClick = onItemClick,
                                trailing = trailing,
                            )
                        }
                    }
                }
            }
        }
    }
}
