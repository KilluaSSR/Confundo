package killua.dev.confundo.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.colorResource
import killua.dev.arsenal.material.colors.ArsenalTheme
import killua.dev.arsenal.material.colors.ArsenalThemeMode
import killua.dev.confundo.R
import killua.dev.confundo.data.DarkMode

@Composable
fun ConfundoTheme(
    themeMode: DarkMode,
    dynamicColor: Boolean,
    transparentBackground: Boolean = false,
    content: @Composable () -> Unit,
) {
    ArsenalTheme(
        seed = colorResource(R.color.brand_seed),
        themeMode = when (themeMode) {
            DarkMode.System -> ArsenalThemeMode.System
            DarkMode.Light -> ArsenalThemeMode.Light
            DarkMode.Dark -> ArsenalThemeMode.Dark
        },
        dynamicColor = dynamicColor,
        transparentBackground = transparentBackground,
        content = content,
    )
}
