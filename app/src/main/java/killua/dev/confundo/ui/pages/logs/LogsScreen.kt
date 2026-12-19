package killua.dev.confundo.ui.pages.logs

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavHostController
import killua.dev.arsenal.material.templates.logger.ArsenalLogViewer
import killua.dev.arsenal.material.templates.logger.rememberLogViewerStrings
import killua.dev.arsenal.navigation.annotation.NavDestination
import killua.dev.confundo.R

@NavDestination(route = "logs")
@Composable
fun LogsScreen(navController: NavHostController, backStackEntry: NavBackStackEntry) {
    ArsenalLogViewer(
        strings = rememberLogViewerStrings(
            extraSourceLabels = mapOf("yuki" to stringResource(R.string.logs_source_yuki)),
        ),
        onBack = { navController.navigateUp() },
    )
}
