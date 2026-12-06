package killua.dev.confundo.ui.pages.settings

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckBox
import androidx.compose.material.icons.rounded.CheckBoxOutlineBlank
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Explore
import androidx.compose.material.icons.rounded.FilterList
import androidx.compose.material.icons.rounded.HideImage
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.ScreenRotation
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavHostController
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import killua.dev.arsenal.core.mvvm.BaseViewModel
import killua.dev.arsenal.core.mvvm.UiEffect
import killua.dev.arsenal.core.mvvm.UiIntent
import killua.dev.arsenal.core.mvvm.UiState
import killua.dev.arsenal.core.overlay.SimpleMenuItem
import killua.dev.arsenal.core.overlay.SimpleMenuMode
import killua.dev.arsenal.data.settings.di.SettingsEntryPoint
import killua.dev.arsenal.material.ArsenalTokens
import killua.dev.arsenal.material.components.menu.rememberSimpleMenuLauncher
import killua.dev.arsenal.material.templates.scaffolds.ArsenalDetailScaffold
import killua.dev.arsenal.material.templates.scaffolds.plus
import killua.dev.arsenal.material.templates.settings.ArsenalSettingsScreen
import killua.dev.arsenal.material.templates.settings.SettingsAccent
import killua.dev.arsenal.material.templates.settings.SettingsEntry
import killua.dev.arsenal.material.templates.settings.SettingsItemModel
import killua.dev.arsenal.navigation.Navigator
import killua.dev.arsenal.navigation.annotation.NavDestination
import killua.dev.arsenal.navigation.generated.GeneratedRoutes
import killua.dev.arsenal.spi.annotation.SpiImpl
import killua.dev.confundo.R
import killua.dev.confundo.data.ConfigRepository
import killua.dev.confundo.data.ConfundoSettings
import killua.dev.confundo.data.PrivacyFeature
import killua.dev.confundo.ui.pages.home.AppListItem
import killua.dev.confundo.ui.pages.home.AppSelectScaffold
import killua.dev.confundo.ui.pages.home.HomePhase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal const val OTHER_PRIVACY_SCREEN = "other_privacy"

@NavDestination(route = "other_privacy")
@Composable
fun OtherPrivacyPage(navController: NavHostController) {
    val context = LocalContext.current
    val store = remember {
        EntryPointAccessors.fromApplication(
            context.applicationContext,
            SettingsEntryPoint::class.java,
        ).settingsStore()
    }
    ArsenalDetailScaffold(
        backContentDescription = stringResource(R.string.cd_back),
        title = stringResource(R.string.settings_other_privacy_title),
        onBack = { navController.navigateUp() },
    ) { padding ->
        ArsenalSettingsScreen(
            screen = OTHER_PRIVACY_SCREEN,
            store = store,
            contentPadding = padding + PaddingValues(
                start = ArsenalTokens.spacing.md,
                end = ArsenalTokens.spacing.md,
                bottom = ArsenalTokens.spacing.lg,
            ),
            itemContainerColor = ArsenalTokens.colors.surfaceBright,
        )
    }
}

@SpiImpl
class AlbumMetadataUserSwitchEntry @Inject constructor(
    @ApplicationContext private val context: Context,
) : SettingsEntry {
    override val screen = OTHER_PRIVACY_SCREEN
    override val group: String = context.getString(R.string.privacy_album_metadata_title)
    override val order = 0
    override fun model() = SettingsItemModel.Switch(
        definition = ConfundoSettings.blockAlbumMetadataUser,
        title = context.getString(R.string.privacy_block_album_metadata_user),
        icon = Icons.Rounded.HideImage,
        accent = SettingsAccent.Primary,
    )
}

@SpiImpl
class AlbumMetadataSystemSwitchEntry @Inject constructor(
    @ApplicationContext private val context: Context,
) : SettingsEntry {
    override val screen = OTHER_PRIVACY_SCREEN
    override val group: String = context.getString(R.string.privacy_album_metadata_title)
    override val order = 1
    override fun model() = SettingsItemModel.Switch(
        definition = ConfundoSettings.blockAlbumMetadataSystem,
        title = context.getString(R.string.privacy_block_album_metadata_system),
        icon = Icons.Rounded.HideImage,
        accent = SettingsAccent.Tertiary,
    )
}

@SpiImpl
class AlbumMetadataExceptionsEntry @Inject constructor(
    @ApplicationContext private val context: Context,
    private val navigator: Navigator,
) : SettingsEntry {
    override val screen = OTHER_PRIVACY_SCREEN
    override val group: String = context.getString(R.string.privacy_album_metadata_title)
    override val order = 2
    override fun model() = SettingsItemModel.Navigation(
        title = context.getString(R.string.privacy_exceptions_title),
        icon = Icons.Rounded.Apps,
        accent = SettingsAccent.Secondary,
        onClick = {
            navigator.navigate(
                GeneratedRoutes.privacyExceptionsPage(PrivacyFeature.ALBUM_METADATA.id),
            )
        },
    )
}

@SpiImpl
class GravitySensorUserSwitchEntry @Inject constructor(
    @ApplicationContext private val context: Context,
) : SettingsEntry {
    override val screen = OTHER_PRIVACY_SCREEN
    override val group: String = context.getString(R.string.privacy_gravity_sensor_title)
    override val order = 10
    override fun model() = SettingsItemModel.Switch(
        definition = ConfundoSettings.blockGravitySensorUser,
        title = context.getString(R.string.privacy_block_gravity_sensor_user),
        icon = Icons.Rounded.ScreenRotation,
        accent = SettingsAccent.Primary,
    )
}

@SpiImpl
class GravitySensorSystemSwitchEntry @Inject constructor(
    @ApplicationContext private val context: Context,
) : SettingsEntry {
    override val screen = OTHER_PRIVACY_SCREEN
    override val group: String = context.getString(R.string.privacy_gravity_sensor_title)
    override val order = 11
    override fun model() = SettingsItemModel.Switch(
        definition = ConfundoSettings.blockGravitySensorSystem,
        title = context.getString(R.string.privacy_block_gravity_sensor_system),
        icon = Icons.Rounded.ScreenRotation,
        accent = SettingsAccent.Tertiary,
    )
}

@SpiImpl
class GravitySensorExceptionsEntry @Inject constructor(
    @ApplicationContext private val context: Context,
    private val navigator: Navigator,
) : SettingsEntry {
    override val screen = OTHER_PRIVACY_SCREEN
    override val group: String = context.getString(R.string.privacy_gravity_sensor_title)
    override val order = 12
    override fun model() = SettingsItemModel.Navigation(
        title = context.getString(R.string.privacy_exceptions_title),
        icon = Icons.Rounded.Apps,
        accent = SettingsAccent.Secondary,
        onClick = {
            navigator.navigate(
                GeneratedRoutes.privacyExceptionsPage(PrivacyFeature.GRAVITY_SENSOR.id),
            )
        },
    )
}

@SpiImpl
class MagneticSensorUserSwitchEntry @Inject constructor(
    @ApplicationContext private val context: Context,
) : SettingsEntry {
    override val screen = OTHER_PRIVACY_SCREEN
    override val group: String = context.getString(R.string.privacy_magnetic_sensor_title)
    override val order = 20
    override fun model() = SettingsItemModel.Switch(
        definition = ConfundoSettings.blockMagneticSensorUser,
        title = context.getString(R.string.privacy_block_magnetic_sensor_user),
        icon = Icons.Rounded.Explore,
        accent = SettingsAccent.Primary,
    )
}

@SpiImpl
class MagneticSensorSystemSwitchEntry @Inject constructor(
    @ApplicationContext private val context: Context,
) : SettingsEntry {
    override val screen = OTHER_PRIVACY_SCREEN
    override val group: String = context.getString(R.string.privacy_magnetic_sensor_title)
    override val order = 21
    override fun model() = SettingsItemModel.Switch(
        definition = ConfundoSettings.blockMagneticSensorSystem,
        title = context.getString(R.string.privacy_block_magnetic_sensor_system),
        icon = Icons.Rounded.Explore,
        accent = SettingsAccent.Tertiary,
    )
}

@SpiImpl
class MagneticSensorExceptionsEntry @Inject constructor(
    @ApplicationContext private val context: Context,
    private val navigator: Navigator,
) : SettingsEntry {
    override val screen = OTHER_PRIVACY_SCREEN
    override val group: String = context.getString(R.string.privacy_magnetic_sensor_title)
    override val order = 22
    override fun model() = SettingsItemModel.Navigation(
        title = context.getString(R.string.privacy_exceptions_title),
        icon = Icons.Rounded.Apps,
        accent = SettingsAccent.Secondary,
        onClick = {
            navigator.navigate(
                GeneratedRoutes.privacyExceptionsPage(PrivacyFeature.MAGNETIC_SENSOR.id),
            )
        },
    )
}

@SpiImpl
class LightSensorUserSwitchEntry @Inject constructor(
    @ApplicationContext private val context: Context,
) : SettingsEntry {
    override val screen = OTHER_PRIVACY_SCREEN
    override val group: String = context.getString(R.string.privacy_light_sensor_title)
    override val order = 30
    override fun model() = SettingsItemModel.Switch(
        definition = ConfundoSettings.blockLightSensorUser,
        title = context.getString(R.string.privacy_block_light_sensor_user),
        icon = Icons.Rounded.LightMode,
        accent = SettingsAccent.Primary,
    )
}

@SpiImpl
class LightSensorSystemSwitchEntry @Inject constructor(
    @ApplicationContext private val context: Context,
) : SettingsEntry {
    override val screen = OTHER_PRIVACY_SCREEN
    override val group: String = context.getString(R.string.privacy_light_sensor_title)
    override val order = 31
    override fun model() = SettingsItemModel.Switch(
        definition = ConfundoSettings.blockLightSensorSystem,
        title = context.getString(R.string.privacy_block_light_sensor_system),
        icon = Icons.Rounded.LightMode,
        accent = SettingsAccent.Tertiary,
    )
}

@SpiImpl
class LightSensorExceptionsEntry @Inject constructor(
    @ApplicationContext private val context: Context,
    private val navigator: Navigator,
) : SettingsEntry {
    override val screen = OTHER_PRIVACY_SCREEN
    override val group: String = context.getString(R.string.privacy_light_sensor_title)
    override val order = 32
    override fun model() = SettingsItemModel.Navigation(
        title = context.getString(R.string.privacy_exceptions_title),
        icon = Icons.Rounded.Apps,
        accent = SettingsAccent.Secondary,
        onClick = {
            navigator.navigate(
                GeneratedRoutes.privacyExceptionsPage(PrivacyFeature.LIGHT_SENSOR.id),
            )
        },
    )
}

@SpiImpl
class AudioStateUserSwitchEntry @Inject constructor(
    @ApplicationContext private val context: Context,
) : SettingsEntry {
    override val screen = OTHER_PRIVACY_SCREEN
    override val group: String = context.getString(R.string.privacy_audio_state_title)
    override val order = 40
    override fun model() = SettingsItemModel.Switch(
        definition = ConfundoSettings.blockAudioStateUser,
        title = context.getString(R.string.privacy_block_audio_state_user),
        icon = Icons.Rounded.MicOff,
        accent = SettingsAccent.Primary,
    )
}

@SpiImpl
class AudioStateSystemSwitchEntry @Inject constructor(
    @ApplicationContext private val context: Context,
) : SettingsEntry {
    override val screen = OTHER_PRIVACY_SCREEN
    override val group: String = context.getString(R.string.privacy_audio_state_title)
    override val order = 41
    override fun model() = SettingsItemModel.Switch(
        definition = ConfundoSettings.blockAudioStateSystem,
        title = context.getString(R.string.privacy_block_audio_state_system),
        icon = Icons.Rounded.MicOff,
        accent = SettingsAccent.Tertiary,
    )
}

@SpiImpl
class AudioStateExceptionsEntry @Inject constructor(
    @ApplicationContext private val context: Context,
    private val navigator: Navigator,
) : SettingsEntry {
    override val screen = OTHER_PRIVACY_SCREEN
    override val group: String = context.getString(R.string.privacy_audio_state_title)
    override val order = 42
    override fun model() = SettingsItemModel.Navigation(
        title = context.getString(R.string.privacy_exceptions_title),
        icon = Icons.Rounded.Apps,
        accent = SettingsAccent.Secondary,
        onClick = {
            navigator.navigate(
                GeneratedRoutes.privacyExceptionsPage(PrivacyFeature.AUDIO_STATE.id),
            )
        },
    )
}

// region Exception App List Page

data class PrivacyExceptionsUiState(
    val phase: HomePhase = HomePhase.Loading,
    val feature: PrivacyFeature = PrivacyFeature.ALBUM_METADATA,
    val apps: List<AppListItem> = emptyList(),
    val searchQuery: String = "",
) : UiState {
    val visibleApps: List<AppListItem>
        get() {
            val q = searchQuery.trim()
            if (q.isEmpty()) return apps
            return apps.filter {
                it.appName.contains(q, ignoreCase = true) ||
                    it.packageName.contains(q, ignoreCase = true)
            }
        }
}

sealed interface PrivacyExceptionsIntent : UiIntent {
    data class Load(val featureId: String) : PrivacyExceptionsIntent
    data class SetSearchQuery(val query: String) : PrivacyExceptionsIntent
    data class Remove(val pkg: String) : PrivacyExceptionsIntent
    data object OpenPicker : PrivacyExceptionsIntent
    data object Back : PrivacyExceptionsIntent
}

sealed interface PrivacyExceptionsEffect : UiEffect

@HiltViewModel
class PrivacyExceptionsViewModel @Inject constructor(
    private val repository: ConfigRepository,
    private val navigator: Navigator,
    @param:ApplicationContext private val context: Context,
) : BaseViewModel<PrivacyExceptionsUiState, PrivacyExceptionsIntent, PrivacyExceptionsEffect>(
    PrivacyExceptionsUiState(),
) {
    private var observeJob: Job? = null

    override suspend fun handleIntent(intent: PrivacyExceptionsIntent) {
        when (intent) {
            is PrivacyExceptionsIntent.Load -> observeFeature(PrivacyFeature.fromId(intent.featureId))
            is PrivacyExceptionsIntent.SetSearchQuery -> setState { copy(searchQuery = intent.query) }
            is PrivacyExceptionsIntent.Remove ->
                repository.removePrivacyException(currentState.feature, intent.pkg)
            PrivacyExceptionsIntent.OpenPicker ->
                navigator.navigate(GeneratedRoutes.privacyAppPickerPage(currentState.feature.id))
            PrivacyExceptionsIntent.Back -> navigator.navigateUp()
        }
    }

    private fun observeFeature(feature: PrivacyFeature) {
        if (observeJob != null && currentState.feature == feature) return
        observeJob?.cancel()
        setState { copy(phase = HomePhase.Loading, feature = feature) }
        observeJob = viewModelScope.launch {
            repository.privacyExceptionsFlow(feature).collectLatest { pkgs ->
                val items = withContext(Dispatchers.IO) {
                    val pm = context.packageManager
                    pkgs.map { pkg -> pm.toAppListItem(pkg) }
                        .sortedBy { it.appName.lowercase() }
                }
                setState { copy(phase = HomePhase.Ready, apps = items) }
            }
        }
    }
}

@NavDestination(route = "privacy_exceptions/{feature}")
@Composable
fun PrivacyExceptionsPage(backStackEntry: NavBackStackEntry) {
    val viewModel: PrivacyExceptionsViewModel = hiltViewModel()
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val featureId = backStackEntry.arguments?.getString("feature").orEmpty()

    LaunchedEffect(featureId) { viewModel.dispatch(PrivacyExceptionsIntent.Load(featureId)) }

    AppSelectScaffold(
        title = stringResource(R.string.privacy_exceptions_title),
        phase = state.phase,
        searchQuery = state.searchQuery,
        onSearchQueryChange = { viewModel.dispatch(PrivacyExceptionsIntent.SetSearchQuery(it)) },
        items = state.visibleApps,
        emptyTitle = stringResource(
            if (state.apps.isEmpty()) R.string.privacy_exceptions_empty else R.string.search_empty,
        ),
        onBack = { viewModel.dispatch(PrivacyExceptionsIntent.Back) },
        onItemClick = {},
        trailing = { app ->
            IconButton(onClick = { viewModel.dispatch(PrivacyExceptionsIntent.Remove(app.packageName)) }) {
                Icon(
                    Icons.Rounded.Close,
                    contentDescription = stringResource(R.string.cd_remove_exception),
                )
            }
        },
        floatingActionButton = {
            FloatingActionButton(
                onClick = { viewModel.dispatch(PrivacyExceptionsIntent.OpenPicker) },
            ) {
                Icon(
                    Icons.Rounded.Add,
                    contentDescription = stringResource(R.string.privacy_add_apps_title),
                )
            }
        },
        listBottomPadding = 96.dp,
    )
}

// endregion

// region Add Exception Apps Picker (Multi-select reusing AppSelectScaffold)

data class PrivacyAppPickerUiState(
    val phase: HomePhase = HomePhase.Loading,
    val feature: PrivacyFeature = PrivacyFeature.ALBUM_METADATA,
    val apps: List<AppListItem> = emptyList(),
    val showSystemApps: Boolean = false,
    val searchQuery: String = "",
    val selectedPkgs: Set<String> = emptySet(),
) : UiState {
    val visibleApps: List<AppListItem>
        get() {
            val q = searchQuery.trim()
            return apps.asSequence()
                .filter { !it.isSystemApp || showSystemApps }
                .filter {
                    q.isEmpty() ||
                        it.appName.contains(q, ignoreCase = true) ||
                        it.packageName.contains(q, ignoreCase = true)
                }
                .toList()
        }
}

sealed interface PrivacyAppPickerIntent : UiIntent {
    data class Load(val featureId: String) : PrivacyAppPickerIntent
    data class SetSearchQuery(val query: String) : PrivacyAppPickerIntent
    data object ToggleSystemApps : PrivacyAppPickerIntent
    data class ToggleSelect(val pkg: String) : PrivacyAppPickerIntent
    data object Confirm : PrivacyAppPickerIntent
    data object Back : PrivacyAppPickerIntent
}

sealed interface PrivacyAppPickerEffect : UiEffect

@HiltViewModel
class PrivacyAppPickerViewModel @Inject constructor(
    private val repository: ConfigRepository,
    private val navigator: Navigator,
    @param:ApplicationContext private val context: Context,
) : BaseViewModel<PrivacyAppPickerUiState, PrivacyAppPickerIntent, PrivacyAppPickerEffect>(
    PrivacyAppPickerUiState(),
) {
    override suspend fun handleIntent(intent: PrivacyAppPickerIntent) {
        when (intent) {
            is PrivacyAppPickerIntent.Load -> load(PrivacyFeature.fromId(intent.featureId))
            is PrivacyAppPickerIntent.SetSearchQuery -> setState { copy(searchQuery = intent.query) }
            PrivacyAppPickerIntent.ToggleSystemApps -> setState { copy(showSystemApps = !showSystemApps) }
            is PrivacyAppPickerIntent.ToggleSelect -> setState {
                copy(
                    selectedPkgs = if (intent.pkg in selectedPkgs) {
                        selectedPkgs - intent.pkg
                    } else {
                        selectedPkgs + intent.pkg
                    },
                )
            }
            PrivacyAppPickerIntent.Confirm -> {
                repository.addPrivacyExceptions(currentState.feature, currentState.selectedPkgs)
                navigator.navigateUp()
            }
            PrivacyAppPickerIntent.Back -> navigator.navigateUp()
        }
    }

    private suspend fun load(feature: PrivacyFeature) {
        if (currentState.feature == feature && currentState.apps.isNotEmpty()) return
        setState { copy(phase = HomePhase.Loading, feature = feature) }
        val candidates = withContext(Dispatchers.IO) {
            val existing = repository.getPrivacyExceptions(feature)
            val pm = context.packageManager
            pm.getInstalledApplications(PackageManager.GET_META_DATA)
                .asSequence()
                .filter { it.packageName != context.packageName && it.packageName !in existing }
                .map { info -> pm.toAppListItem(info) }
                .sortedBy { it.appName.lowercase() }
                .toList()
        }
        setState { copy(phase = HomePhase.Ready, apps = candidates) }
    }
}

@NavDestination(route = "privacy_app_picker/{feature}")
@Composable
fun PrivacyAppPickerPage(backStackEntry: NavBackStackEntry) {
    val viewModel: PrivacyAppPickerViewModel = hiltViewModel()
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val featureId = backStackEntry.arguments?.getString("feature").orEmpty()

    LaunchedEffect(featureId) { viewModel.dispatch(PrivacyAppPickerIntent.Load(featureId)) }

    AppSelectScaffold(
        title = stringResource(R.string.privacy_add_apps_title),
        phase = state.phase,
        searchQuery = state.searchQuery,
        onSearchQueryChange = { viewModel.dispatch(PrivacyAppPickerIntent.SetSearchQuery(it)) },
        items = state.visibleApps,
        emptyTitle = stringResource(
            if (state.apps.isEmpty()) R.string.privacy_picker_empty else R.string.search_empty,
        ),
        onBack = { viewModel.dispatch(PrivacyAppPickerIntent.Back) },
        selected = { it.packageName in state.selectedPkgs },
        onItemClick = { viewModel.dispatch(PrivacyAppPickerIntent.ToggleSelect(it.packageName)) },
        actions = {
            SystemAppsFilterAction(
                showSystemApps = state.showSystemApps,
                onToggle = { viewModel.dispatch(PrivacyAppPickerIntent.ToggleSystemApps) },
            )
        },
        floatingActionButton = {
            FloatingActionButton(
                onClick = { viewModel.dispatch(PrivacyAppPickerIntent.Confirm) },
            ) {
                Icon(
                    Icons.Rounded.Check,
                    contentDescription = stringResource(R.string.cd_confirm_selection),
                )
            }
        },
        listBottomPadding = 96.dp,
    )
}

@Composable
private fun SystemAppsFilterAction(
    showSystemApps: Boolean,
    onToggle: () -> Unit,
) {
    val launcher = rememberSimpleMenuLauncher()
    var anchor by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val systemAppsLabel = stringResource(R.string.menu_show_system_apps)
    IconButton(
        onClick = {
            anchor?.let { coordinates ->
                launcher.show(
                    items = listOf(
                        SimpleMenuItem(
                            id = "show_system_apps",
                            label = systemAppsLabel,
                            trailingIcon = if (showSystemApps) {
                                Icons.Rounded.CheckBox
                            } else {
                                Icons.Rounded.CheckBoxOutlineBlank
                            },
                        ),
                    ),
                    anchor = coordinates,
                    mode = SimpleMenuMode.Navigation,
                    onItemClick = { onToggle() },
                )
            }
        },
        modifier = Modifier.onGloballyPositioned { anchor = it },
    ) {
        Icon(
            Icons.Rounded.FilterList,
            contentDescription = stringResource(R.string.cd_more_options),
        )
    }
}

private fun PackageManager.toAppListItem(info: ApplicationInfo): AppListItem = AppListItem(
    packageName = info.packageName,
    appName = runCatching { getApplicationLabel(info).toString() }.getOrDefault(info.packageName),
    isSystemApp = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0 ||
        (info.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0,
    isSpoofingEnabled = false,
)

private fun PackageManager.toAppListItem(pkg: String): AppListItem =
    runCatching { toAppListItem(getApplicationInfo(pkg, 0)) }.getOrElse {
        AppListItem(
            packageName = pkg,
            appName = pkg,
            isSystemApp = false,
            isSpoofingEnabled = false,
        )
    }

// endregion
