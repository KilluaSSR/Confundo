package killua.dev.confundo.hooks

import com.highcapable.yukihookapi.hook.param.PackageParam
import killua.dev.confundo.data.DisabledFieldsCodec
import killua.dev.confundo.data.isFieldDisabled
import killua.dev.confundo.ui.pages.home.FieldKeys

interface HookDelegate {
    fun PackageParam.apply(fields: Map<String, String>)
}

/**
 * 空字段熔断器：返回非空的字段值，否则返回 null。
 *
 * "为空则放行真实系统值" 的统一实现——配合 `?.let { ... }` 使用，
 * 任何处于 Disabled 或 Unset 的字段都会映射为 ""，从而暴露真实值。
 */
fun Map<String, String>.spoof(key: String): String? =
    this[key]?.takeIf { it.isNotBlank() }

/**
 * 读取指定应用在 Hook 侧的有效字段表：
 * 被单应用设为 Disabled，或被全局时间开关锁为不生效的字段统一返回 ""。
 */
fun PackageParam.readEffectiveFields(pkg: String): Map<String, String> {
    val appPrefs = prefs(pkg)
    val globalPrefs = prefs(FieldKeys.GLOBAL_PREFS)
    val allowActivation = runCatching {
        globalPrefs.getBoolean(FieldKeys.RANDOMIZE_ACTIVATION_TIME, false)
    }.getOrDefault(false)
    val allowBoot = runCatching {
        globalPrefs.getBoolean(FieldKeys.RANDOMIZE_BOOT_TIME, false)
    }.getOrDefault(false)
    val disabled = DisabledFieldsCodec.decode(
        runCatching { appPrefs.getString(FieldKeys.DISABLED_FIELDS, "") }.getOrDefault("")
    )

    return FieldKeys.fieldEntries.associate { (key, _) ->
        val value = if (isFieldDisabled(key, disabled, allowActivation, allowBoot)) {
            ""
        } else {
            runCatching { appPrefs.getString(key, "") }.getOrDefault("")
        }
        key to value
    }
}
