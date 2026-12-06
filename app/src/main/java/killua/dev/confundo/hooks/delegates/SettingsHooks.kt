package killua.dev.confundo.hooks.delegates

import com.highcapable.yukihookapi.hook.param.PackageParam
import killua.dev.confundo.data.SettingsKey
import killua.dev.confundo.data.SettingsNamespace
import killua.dev.confundo.hooks.HookDelegate

/**
 * Settings.Secure/System/Global Hook。
 */
object SettingsHooks : HookDelegate {

    override fun PackageParam.apply(fields: Map<String, String>) {
        SettingsNamespace.entries.forEach { ns ->
            hookSettings(ns, SettingsKey.forNamespace(ns), fields)
        }
    }

    private fun PackageParam.hookSettings(
        ns: SettingsNamespace,
        keys: Map<String, String>,
        fields: Map<String, String>,
    ) {
        if (keys.isEmpty()) return
        val clazz = ns.className.toClassOrNull() ?: return

        clazz.hook {
            try {
                injectMember {
                    method { name = "getString"; paramCount = 2 }
                    beforeHook {
                        val settingName = args().last().string()
                        val fieldKey = keys[settingName] ?: return@beforeHook
                        resolveStringValue(settingName, fieldKey, fields)?.let { result = it }
                    }
                }
            } catch (_: NoSuchMethodError) {}

            runCatching {
                injectMember {
                    method { name = "getStringForUser" }.all()
                    beforeHook {
                        val settingName = args.getOrNull(1) as? String ?: return@beforeHook
                        val fieldKey = keys[settingName] ?: return@beforeHook
                        resolveStringValue(settingName, fieldKey, fields)?.let { result = it }
                    }
                }
            }

            listOf(2, 3).forEach { count ->
                try {
                    injectMember {
                        method { name = "getInt"; paramCount = count }
                        beforeHook {
                            val settingName = args[1] as? String ?: return@beforeHook
                            val fieldKey = keys[settingName] ?: return@beforeHook
                            resolveIntValue(settingName, fieldKey, fields)?.let { result = it }
                        }
                    }
                } catch (_: NoSuchMethodError) {}
            }

            runCatching {
                injectMember {
                    method { name = "getIntForUser" }.all()
                    beforeHook {
                        val settingName = args.getOrNull(1) as? String ?: return@beforeHook
                        val fieldKey = keys[settingName] ?: return@beforeHook
                        resolveIntValue(settingName, fieldKey, fields)?.let { result = it }
                    }
                }
            }
        }
    }

    private fun resolveStringValue(
        settingName: String,
        fieldKey: String,
        fields: Map<String, String>,
    ): String? {
        val raw = fields[fieldKey]?.takeIf { it.isNotEmpty() } ?: return null
        return when (settingName) {
            "enabled_accessibility_services" -> {
                val count = raw.toIntOrNull()?.coerceAtLeast(0) ?: return null
                if (count == 0) "" else List(count) { index -> "confundo/.SpoofService$index" }.joinToString(":")
            }

            "master_mono",
            "touch_exploration_enabled",
            "high_text_contrast_enabled",
            "accessibility_display_inversion_enabled",
            "accessibility_display_daltonizer_enabled",
            "accessibility_enabled",
            "captions_enabled",
            "development_settings_enabled",
            "adb_enabled",
            "adb_wifi_enabled" -> boolToIntString(raw)

            "mock_location" -> if (raw.toBooleanStrictOrNull() == true) "0" else null
            "mock_location_app" -> if (raw.toBooleanStrictOrNull() == true) "" else null
            "http_proxy",
            "global_http_proxy_host",
            "global_http_proxy_port" -> if (raw.toBooleanStrictOrNull() == true) "" else null

            "pps_track_limit" -> "false"
            "oaid_limit_state" -> "0"
            "incall_power_button_behavior" -> powerEndsCallBehavior(raw)?.toString()
            else -> raw
        }
    }

    fun resolveAnySettingString(settingName: String, fields: Map<String, String>): String? {
        val entry = SettingsKey.entries.firstOrNull { it.settingName == settingName } ?: return null
        return resolveStringValue(settingName, entry.fieldKey, fields)
    }

    private fun resolveIntValue(
        settingName: String,
        fieldKey: String,
        fields: Map<String, String>,
    ): Int? {
        val raw = fields[fieldKey]?.takeIf { it.isNotEmpty() } ?: return null
        return when (settingName) {
            "enabled_accessibility_services" -> raw.toIntOrNull()?.coerceAtLeast(0)
            "master_mono",
            "touch_exploration_enabled",
            "high_text_contrast_enabled",
            "accessibility_display_inversion_enabled",
            "accessibility_display_daltonizer_enabled",
            "accessibility_enabled",
            "captions_enabled",
            "development_settings_enabled",
            "adb_enabled",
            "adb_wifi_enabled" -> boolToInt(raw)

            "mock_location" -> if (raw.toBooleanStrictOrNull() == true) 0 else null
            "oaid_limit_state" -> 0
            "incall_power_button_behavior" -> powerEndsCallBehavior(raw)
            else -> raw.toIntOrNull()
        }
    }

    private fun boolToInt(raw: String): Int? = raw.toBooleanStrictOrNull()?.let { if (it) 1 else 0 }

    private fun boolToIntString(raw: String): String? = boolToInt(raw)?.toString()

    private fun powerEndsCallBehavior(raw: String): Int? {
        return when {
            raw.toBooleanStrictOrNull() == true -> 2
            raw.toBooleanStrictOrNull() == false -> 1
            else -> raw.toIntOrNull()?.takeIf { it in 1..2 }
        }
    }
}
