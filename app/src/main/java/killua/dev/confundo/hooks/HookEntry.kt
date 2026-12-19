package killua.dev.confundo.hooks

import com.highcapable.yukihookapi.annotation.xposed.InjectYukiHookWithXposed
import com.highcapable.yukihookapi.hook.factory.encase
import com.highcapable.yukihookapi.hook.log.YLog
import com.highcapable.yukihookapi.hook.xposed.proxy.IYukiHookXposedInit
import killua.dev.confundo.BuildConfig
import killua.dev.confundo.data.InjectMode
import killua.dev.confundo.hooks.delegates.ActivationTimeHooks
import killua.dev.confundo.hooks.delegates.AlbumMetadataHooks
import killua.dev.confundo.hooks.delegates.BatteryHooks
import killua.dev.confundo.hooks.delegates.BuildHooks
import killua.dev.confundo.hooks.delegates.CameraHooks
import killua.dev.confundo.hooks.delegates.DisplayHooks
import killua.dev.confundo.hooks.delegates.EnvironmentHooks
import killua.dev.confundo.hooks.delegates.GoogleHooks
import killua.dev.confundo.hooks.delegates.GravityPrivacyHooks
import killua.dev.confundo.hooks.delegates.HardwareHooks
import killua.dev.confundo.hooks.delegates.LocaleHooks
import killua.dev.confundo.hooks.delegates.MediaDrmHooks
import killua.dev.confundo.hooks.delegates.NativeHooks
import killua.dev.confundo.hooks.delegates.NetworkHooks
import killua.dev.confundo.hooks.delegates.OaidHooks
import killua.dev.confundo.hooks.delegates.OpenGLHooks
import killua.dev.confundo.hooks.delegates.PhoneProcessHooks
import killua.dev.confundo.hooks.delegates.ScreenCapturePrivacyHooks
import killua.dev.confundo.hooks.delegates.SensorHooks
import killua.dev.confundo.hooks.delegates.SettingsHooks
import killua.dev.confundo.hooks.delegates.SystemHooks
import killua.dev.confundo.hooks.delegates.SystemPropertiesHooks
import killua.dev.confundo.hooks.delegates.SystemServerHooks
import killua.dev.confundo.hooks.delegates.TelephonyHooks
import killua.dev.confundo.hooks.delegates.VpnHooks
import killua.dev.confundo.hooks.delegates.WirelessAndPeripheralHooks
import killua.dev.confundo.ui.pages.home.FieldKeys

@InjectYukiHookWithXposed(modulePackageName = BuildConfig.APPLICATION_ID)
object HookEntry : IYukiHookXposedInit {

    private const val PHONE_PACKAGE = "com.android.phone"

    override fun onHook() = encase {
        loadSystem {
            runCatching {
                with(SystemServerHooks) { apply(emptyMap()) }
            }.onFailure { YLog.error("SystemServerHooks failed", it) }
        }

        loadApp(isExcludeSelf = true) {
            val pkg = packageName

            if (pkg == PHONE_PACKAGE) {
                runCatching {
                    with(PhoneProcessHooks) { apply(emptyMap()) }
                }.onFailure { YLog.error("PhoneProcessHooks failed", it) }
                return@loadApp
            }

            if (pkg in AlbumMetadataHooks.MEDIA_PROVIDER_PACKAGES) {
                runCatching {
                    with(AlbumMetadataHooks) { applyMediaProvider() }
                }.onFailure { YLog.error("AlbumMetadataHooks MediaProvider failed", it) }
                return@loadApp
            }

            if (pkg in AlbumMetadataHooks.SAF_STORAGE_PACKAGES) {
                runCatching {
                    with(AlbumMetadataHooks) { applySafDocumentsProvider() }
                }.onFailure { YLog.error("AlbumMetadataHooks SAF failed", it) }
                return@loadApp
            }

            // 其他隐私保护（若目标应用也在作用域内则同步挂载应用层兜底，实时按全局开关与例外名单判定）
            runCatching {
                with(GravityPrivacyHooks) { applyInApp(pkg) }
                with(AlbumMetadataHooks) { applyInApp(pkg) }
                with(WirelessAndPeripheralHooks) { applyAudioStateInApp(pkg) }
                with(ScreenCapturePrivacyHooks) { applyInApp(pkg) }
            }.onFailure { YLog.error("Privacy in-app fallback failed", it) }

            val enabled = runCatching {
                prefs(pkg).getBoolean(FieldKeys.ENABLED, false)
            }.getOrDefault(false)
            if (!enabled) return@loadApp

            val injectMode = InjectMode.fromStorage(
                runCatching { prefs(pkg).getString(FieldKeys.INJECT_MODE, "") }.getOrDefault("")
            )
            if (injectMode == InjectMode.SYSTEM_SERVER) return@loadApp

            val fields = readEffectiveFields(pkg)
            val normalizedFields = normalizeSdkFloor(fields)

            // 全空则整体放行真实值。
            if (normalizedFields.values.all { it.isEmpty() }) return@loadApp

            val nativeGlobal = runCatching {
                prefs(FieldKeys.GLOBAL_PREFS).getBoolean(FieldKeys.NATIVE_HOOK_ENABLED, false)
            }.getOrDefault(false)
            val nativePerApp = runCatching {
                prefs(pkg).getBoolean(FieldKeys.NATIVE_HOOK_ENABLED, false)
            }.getOrDefault(false)
            val nativeEnabled = nativeGlobal && nativePerApp

            val activeDelegates =
                if (nativeEnabled) delegates else delegates.filterNot { it === NativeHooks }

            activeDelegates.forEach { delegate ->
                runCatching {
                    with(delegate) { apply(normalizedFields) }
                }.onFailure { YLog.error("Delegate ${delegate.javaClass.simpleName} failed", it) }
            }
        }
    }

    private fun normalizeSdkFloor(fields: Map<String, String>): Map<String, String> {
        val requestedRaw = fields[FieldKeys.SDK_INT]?.trim().orEmpty()
        if (requestedRaw.isEmpty()) return fields

        val effectiveSdk = requestedRaw
            .toIntOrNull()
            ?.coerceAtLeast(android.os.Build.VERSION.SDK_INT)
        val normalizedSdk = effectiveSdk?.toString().orEmpty()
        if (normalizedSdk == requestedRaw) return fields

        return fields.toMutableMap().apply {
            put(FieldKeys.SDK_INT, normalizedSdk)
        }
    }

    private val delegates = listOf(
        NativeHooks,
        EnvironmentHooks,
        VpnHooks,
        BuildHooks,
        SystemPropertiesHooks,
        SystemHooks,
        TelephonyHooks,
        SettingsHooks,
        OaidHooks,
        GoogleHooks,
        MediaDrmHooks,
        NetworkHooks,
        WirelessAndPeripheralHooks,
        CameraHooks,
        LocaleHooks,
        DisplayHooks,
        BatteryHooks,
        HardwareHooks,
        ActivationTimeHooks,
        OpenGLHooks,
        SensorHooks,
    )
}
