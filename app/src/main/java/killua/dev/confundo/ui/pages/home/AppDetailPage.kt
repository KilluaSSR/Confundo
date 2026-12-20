package killua.dev.confundo.ui.pages.home

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Deselect
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FloatingToolbarDefaults.vibrantFloatingToolbarColors
import androidx.compose.material3.HorizontalFloatingToolbar
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.contentColorFor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavBackStackEntry
import killua.dev.arsenal.core.transition.LocalSharedTransitionController
import killua.dev.arsenal.core.transition.SharedElementKey
import killua.dev.arsenal.core.transition.arsenalSharedTextBounds
import killua.dev.arsenal.material.ArsenalTokens
import killua.dev.arsenal.material.components.Highlight
import killua.dev.arsenal.material.components.HighlightTone
import killua.dev.arsenal.material.templates.basics.ArsenalRowGroup
import killua.dev.arsenal.material.templates.basics.LoadingView
import killua.dev.arsenal.material.templates.scaffolds.ArsenalDetailScaffold
import killua.dev.arsenal.material.templates.settings.SettingsItem
import killua.dev.arsenal.material.templates.settings.SettingsSwitch
import killua.dev.arsenal.navigation.annotation.NavDestination
import killua.dev.confundo.R
import killua.dev.confundo.data.FieldCatalog
import killua.dev.confundo.data.FieldSpec
import killua.dev.confundo.data.FieldState
import killua.dev.confundo.data.InjectMode
import killua.dev.confundo.data.SystemServerFields
import killua.dev.confundo.ui.components.FieldInputDialog
import killua.dev.confundo.ui.theme.Dimens

// 高风险应用：为其伪装指纹可能导致账号异常/封禁（见 README 特别提醒）。
private val HighRiskPackages = setOf(
    "com.tencent.mm",        // 微信
    "com.icbc",              // 工商银行
    "com.chinamworld.main",  // 中国银行
    "com.chinamworld.bocmbci", // 建设银行
    "cmb.pb",                // 招商银行
    "com.ecitic.bank.mobile", // 中信银行
    "com.android.bankabc",   // 农业银行
)

// Native Hook 风险应用：对其开启 Native Hook 可能导致闪退或功能异常。
private val NativeHookRiskPackages = setOf(
    "com.icbc",              // 工商银行
    "com.chinamworld.main",  // 中国银行
    "com.chinamworld.bocmbci", // 建设银行
    "cmb.pb",                // 招商银行
    "com.ecitic.bank.mobile", // 中信银行
    "com.android.bankabc",   // 农业银行
    "com.zhiliaoapp.musically", // TikTok
    "com.ss.android.ugc.trill", // TikTok
    "com.ss.android.ugc.aweme", // 抖音
)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@NavDestination(route = "app_detail/{pkg}")
@Composable
fun AppDetailPage(backStackEntry: NavBackStackEntry) {
    val viewModel: AppDetailViewModel = hiltViewModel()
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val pkg = backStackEntry.arguments?.getString("pkg") ?: ""
    val selecting = state.selectedKeys.isNotEmpty()

    LaunchedEffect(pkg) { viewModel.dispatch(AppDetailIntent.Load(pkg)) }
    BackHandler(selecting) { viewModel.dispatch(AppDetailIntent.ClearFieldSelection) }

    var editingSpec by remember { mutableStateOf<FieldSpec?>(null) }
    var editingTitle by remember { mutableStateOf("") }
    var editingValue by remember { mutableStateOf("") }

    val controller = LocalSharedTransitionController.current

    ArsenalDetailScaffold(
        backContentDescription = stringResource(R.string.cd_back),
        title = state.appName.ifEmpty { pkg },
        titleModifier = Modifier.arsenalSharedTextBounds(
            controller.keyFor(pkg, SharedElementKey.Part.Title),
        ),
        onBack = { viewModel.dispatch(AppDetailIntent.Back) },
        actions = {
            IconButton(
                onClick = { viewModel.dispatch(AppDetailIntent.OpenCopySource) },
                shapes = IconButtonDefaults.shapes(),
            ) {
                Icon(
                    Icons.Filled.ContentCopy,
                    contentDescription = stringResource(R.string.menu_copy_from_app),
                )
            }
            IconButton(
                onClick = { viewModel.dispatch(AppDetailIntent.RandomFill) },
                shapes = IconButtonDefaults.shapes(),
            ) {
                Icon(
                    Icons.Filled.Refresh,
                    contentDescription = stringResource(R.string.menu_random_fill),
                )
            }
        },
    ) { padding ->
        Box(
            Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            when (state.phase) {
                DetailPhase.Loading -> LoadingView()
                DetailPhase.Ready -> {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .widthIn(max = Dimens.ContentMaxWidth)
                            .windowInsetsPadding(
                                WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)
                            )
                            .padding(horizontal = ArsenalTokens.spacing.lg)
                            .align(Alignment.TopCenter)
                    ) {
                        Spacer(modifier = Modifier.height(8.dp))

                        if (pkg in HighRiskPackages) {
                            Highlight(
                                tone = HighlightTone.Warning,
                                icon = Icons.Filled.Warning,
                                title = stringResource(R.string.warning_high_risk_title),
                                text = stringResource(R.string.warning_high_risk_message),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                        }

                        ArsenalRowGroup(
                            rows = listOf(
                                { slot ->
                                    SettingsSwitch(
                                        title = stringResource(R.string.switch_enable),
                                        checked = state.enabled,
                                        onCheckedChange = {
                                            viewModel.dispatch(AppDetailIntent.SetEnabled(it))
                                        },
                                        shape = slot.shape,
                                        containerColor = slot.color,
                                    )
                                },
                                { slot ->
                                    SettingsSwitch(
                                        title = stringResource(R.string.switch_auto_reset),
                                        checked = state.autoReset,
                                        onCheckedChange = {
                                            viewModel.dispatch(AppDetailIntent.SetAutoReset(it))
                                        },
                                        enabled = state.enabled,
                                        shape = slot.shape,
                                        containerColor = slot.color,
                                    )
                                },
                            ),
                        )

                        Spacer(modifier = Modifier.height(8.dp))
                        InjectModeCard(
                            mode = state.injectMode,
                            enabled = state.enabled,
                            onModeChange = { viewModel.dispatch(AppDetailIntent.SetInjectMode(it)) },
                            modifier = Modifier.fillMaxWidth(),
                        )

                        AnimatedVisibility(
                            visible = state.nativeHookGlobalEnabled &&
                                state.enabled &&
                                state.injectMode == InjectMode.IN_APP,
                            enter = fadeIn() + expandVertically(),
                            exit = fadeOut() + shrinkVertically(),
                        ) {
                            Column {
                                Spacer(modifier = Modifier.height(8.dp))

                                if (pkg in NativeHookRiskPackages) {
                                    Highlight(
                                        tone = HighlightTone.Warning,
                                        icon = Icons.Filled.Warning,
                                        title = stringResource(R.string.warning_native_hook_risk_title),
                                        text = stringResource(R.string.warning_native_hook_risk_message),
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                    Spacer(modifier = Modifier.height(8.dp))
                                }

                                ArsenalRowGroup(
                                    rows = listOf(
                                        { slot ->
                                            SettingsSwitch(
                                                title = stringResource(R.string.switch_native_hook),
                                                checked = state.nativeHookEnabled,
                                                onCheckedChange = {
                                                    viewModel.dispatch(
                                                        AppDetailIntent.SetNativeHook(it)
                                                    )
                                                },
                                                shape = slot.shape,
                                                containerColor = slot.color,
                                            )
                                        },
                                    ),
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(8.dp))
                        AnimatedContent(
                            targetState = state.injectMode,
                            label = "inject-mode-fields",
                        ) { mode ->
                            Column {
                                FieldCatalog.grouped.forEach { (category, allSpecs) ->
                                    val specs = if (mode == InjectMode.SYSTEM_SERVER) {
                                        allSpecs.filter { SystemServerFields.supports(it.key) }
                                    } else {
                                        allSpecs
                                    }
                                    if (specs.isEmpty()) return@forEach

                                    ArsenalRowGroup(
                                        title = stringResource(category.titleRes),
                                        rows = specs.map { spec ->
                                            { slot ->
                                                SpoofFieldRow(
                                                    spec = spec,
                                                    fieldState = state.fieldStates[spec.key] ?: FieldState.Unset,
                                                    selecting = selecting,
                                                    selected = spec.key in state.selectedKeys,
                                                    enabled = state.enabled,
                                                    shape = slot.shape,
                                                    defaultContainerColor = slot.color,
                                                    onEdit = { s, title, initial ->
                                                        editingSpec = s
                                                        editingTitle = title
                                                        editingValue = initial
                                                    },
                                                    onToggleSelect = { key ->
                                                        viewModel.dispatch(AppDetailIntent.ToggleSelectField(key))
                                                    },
                                                )
                                            }
                                        },
                                    )
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(if (selecting) 96.dp else 16.dp))
                    }
                }
            }

            AnimatedVisibility(
                visible = selecting,
                enter = slideInVertically(
                    animationSpec = spring(
                        dampingRatio = Spring.DampingRatioMediumBouncy,
                        stiffness = Spring.StiffnessLow,
                    ),
                ) { it } + fadeIn(spring(stiffness = Spring.StiffnessMedium)),
                exit = slideOutVertically(
                    animationSpec = spring(
                        dampingRatio = Spring.DampingRatioNoBouncy,
                        stiffness = Spring.StiffnessMedium,
                    ),
                ) { it } + fadeOut(spring(stiffness = Spring.StiffnessMedium)),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding(),
            ) {
                FieldSelectionToolbar(
                    selectedCount = state.selectedKeys.size,
                    allSelected = state.allVisibleSelected,
                    onExit = { viewModel.dispatch(AppDetailIntent.ClearFieldSelection) },
                    onToggleSelectAll = { viewModel.dispatch(AppDetailIntent.ToggleSelectAllFields) },
                    onEnableSelected = {
                        viewModel.dispatch(AppDetailIntent.BatchSetFieldsDisabled(disabled = false))
                    },
                    onDisableSelected = {
                        viewModel.dispatch(AppDetailIntent.BatchSetFieldsDisabled(disabled = true))
                    },
                )
            }
        }
    }

    FieldInputDialog(
        spec = editingSpec,
        title = editingTitle,
        initialValue = editingValue,
        onConfirm = { value ->
            editingSpec?.let { viewModel.dispatch(AppDetailIntent.UpdateField(it.key, value)) }
            editingSpec = null
        },
        onDismiss = { editingSpec = null }
    )
}

@Composable
internal fun SpoofFieldRow(
    spec: FieldSpec,
    fieldState: FieldState,
    selecting: Boolean,
    selected: Boolean,
    enabled: Boolean,
    shape: Shape,
    defaultContainerColor: Color,
    onEdit: (FieldSpec, title: String, initialValue: String) -> Unit,
    onToggleSelect: (String) -> Unit,
) {
    val title = stringResource(spec.labelRes)
    val displayValue = when (fieldState) {
        is FieldState.Active -> fieldState.value
        FieldState.Unset -> stringResource(R.string.field_state_unset)
        FieldState.Disabled -> stringResource(R.string.field_state_disabled)
    }
    val isDisabledState = fieldState is FieldState.Disabled
    val rowContainerColor = if (selected) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        defaultContainerColor
    }
    SettingsItem(
        title = title,
        value = displayValue,
        onClick = {
            if (selecting) {
                onToggleSelect(spec.key)
            } else if (!isDisabledState) {
                val initial = (fieldState as? FieldState.Active)?.value.orEmpty()
                onEdit(spec, title, initial)
            }
        },
        onLongClick = { onToggleSelect(spec.key) },
        enabled = enabled,
        shape = shape,
        containerColor = rowContainerColor,
        contentColor = contentColorFor(rowContainerColor),
        modifier = if (isDisabledState && !selected) Modifier.alpha(0.55f) else Modifier,
    )
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun FieldSelectionToolbar(
    selectedCount: Int,
    allSelected: Boolean,
    onExit: () -> Unit,
    onToggleSelectAll: () -> Unit,
    onEnableSelected: () -> Unit,
    onDisableSelected: () -> Unit,
) {
    HorizontalFloatingToolbar(
        modifier = Modifier.padding(bottom = 16.dp),
        expanded = true,
        colors = vibrantFloatingToolbarColors(),
        content = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier
                    .wrapContentWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                FilledIconButton(
                    onClick = onExit,
                    shapes = IconButtonDefaults.shapes(),
                    colors = IconButtonDefaults.filledIconButtonColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                        contentColor = contentColorFor(MaterialTheme.colorScheme.surfaceContainerHighest),
                    ),
                ) {
                    Icon(Icons.Filled.Close, stringResource(R.string.toolbar_deselect_all))
                }
                FilledIconButton(
                    onClick = onToggleSelectAll,
                    shapes = IconButtonDefaults.shapes(),
                    colors = IconButtonDefaults.filledIconButtonColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = contentColorFor(MaterialTheme.colorScheme.primaryContainer),
                    ),
                ) {
                    Icon(
                        if (allSelected) Icons.Filled.Deselect else Icons.Filled.SelectAll,
                        stringResource(R.string.toolbar_select_all),
                    )
                }
                Text(
                    text = stringResource(R.string.toolbar_selected_count, selectedCount),
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.padding(horizontal = 2.dp),
                )
                FilledTonalButton(
                    onClick = onEnableSelected,
                    shapes = ButtonDefaults.shapes(),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                        contentColor = contentColorFor(MaterialTheme.colorScheme.tertiaryContainer),
                    ),
                ) {
                    Text(stringResource(R.string.field_action_enable))
                }
                FilledTonalButton(
                    onClick = onDisableSelected,
                    shapes = ButtonDefaults.shapes(),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = contentColorFor(MaterialTheme.colorScheme.secondaryContainer),
                    ),
                ) {
                    Text(stringResource(R.string.field_action_disable))
                }
            }
        },
    )
}

@Composable
private fun InjectModeCard(
    mode: InjectMode,
    enabled: Boolean,
    onModeChange: (InjectMode) -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        shape = MaterialTheme.shapes.large,
        color = ArsenalTokens.colors.surfaceBright,
    ) {
        Column(modifier = Modifier.padding(ArsenalTokens.spacing.lg)) {
            Text(
                text = stringResource(R.string.inject_mode_title),
                style = MaterialTheme.typography.titleMedium,
            )
            Spacer(Modifier.height(ArsenalTokens.spacing.sm))
            val modes = InjectMode.entries
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                modes.forEachIndexed { index, option ->
                    SegmentedButton(
                        selected = mode == option,
                        onClick = { onModeChange(option) },
                        enabled = enabled,
                        shape = SegmentedButtonDefaults.itemShape(index, modes.size),
                    ) {
                        Text(stringResource(option.labelRes))
                    }
                }
            }
            Spacer(Modifier.height(ArsenalTokens.spacing.sm))
            AnimatedContent(targetState = mode, label = "inject-mode-summary") { current ->
                Text(
                    text = stringResource(current.summaryRes),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
