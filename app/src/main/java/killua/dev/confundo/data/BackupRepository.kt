package killua.dev.confundo.data

import android.content.Context
import android.net.Uri
import dagger.hilt.android.qualifiers.ApplicationContext
import killua.dev.arsenal.data.settings.SettingsStore
import killua.dev.confundo.ui.pages.home.FieldKeys
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class BackupRepository @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val configRepository: ConfigRepository,
    private val settingsStore: SettingsStore,
) {

    companion object {
        /** 备份格式版本，向后不兼容时递增。 */
        const val BACKUP_VERSION = 1

        private const val KEY_VERSION = "version"
        private const val KEY_CREATED_AT = "createdAt"
        private const val KEY_APP_ID = "appId"
        private const val KEY_SETTINGS = "settings"
        private const val KEY_APPS = "apps"
        private const val KEY_TEMPLATES = "templates"

        private const val KEY_PACKAGE = "packageName"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_AUTO_RESET = "autoReset"
        private const val KEY_NATIVE_HOOK = "nativeHookEnabled"
        private const val KEY_INJECT_MODE = "injectMode"
        private const val KEY_FIELDS = "fields"
        private const val KEY_DISABLED_FIELDS = "disabledFields"

        private const val KEY_TEMPLATE_ID = "id"
        private const val KEY_TEMPLATE_NAME = "name"

        private const val KEY_AUTO_REFRESH = "autoRefreshEnabled"
        private const val KEY_INTERVAL_DAYS = "intervalDays"
        private const val KEY_DARK_MODE = "darkMode"
        private const val KEY_DYNAMIC_COLOR = "dynamicColor"
        private const val KEY_RANDOMIZE_ACTIVATION = "randomizeActivationTime"
        private const val KEY_RANDOMIZE_BOOT = "randomizeBootTime"
        private const val KEY_BLOCK_ALBUM_METADATA_USER = "blockAlbumMetadataUser"
        private const val KEY_BLOCK_ALBUM_METADATA_SYSTEM = "blockAlbumMetadataSystem"
        private const val KEY_BLOCK_GRAVITY_SENSOR_USER = "blockGravitySensorUser"
        private const val KEY_BLOCK_GRAVITY_SENSOR_SYSTEM = "blockGravitySensorSystem"
        private const val KEY_BLOCK_MAGNETIC_SENSOR_USER = "blockMagneticSensorUser"
        private const val KEY_BLOCK_MAGNETIC_SENSOR_SYSTEM = "blockMagneticSensorSystem"
        private const val KEY_BLOCK_LIGHT_SENSOR_USER = "blockLightSensorUser"
        private const val KEY_BLOCK_LIGHT_SENSOR_SYSTEM = "blockLightSensorSystem"
        private const val KEY_BLOCK_AUDIO_STATE_USER = "blockAudioStateUser"
        private const val KEY_BLOCK_AUDIO_STATE_SYSTEM = "blockAudioStateSystem"
        private const val KEY_ALBUM_METADATA_EXCEPTIONS = "albumMetadataExceptions"
        private const val KEY_GRAVITY_SENSOR_EXCEPTIONS = "gravitySensorExceptions"
        private const val KEY_MAGNETIC_SENSOR_EXCEPTIONS = "magneticSensorExceptions"
        private const val KEY_LIGHT_SENSOR_EXCEPTIONS = "lightSensorExceptions"
        private const val KEY_AUDIO_STATE_EXCEPTIONS = "audioStateExceptions"
    }

    /** 恢复结果，用于向用户反馈。 */
    data class RestoreSummary(
        val restoredApps: Int,
        val skippedApps: Int,
        val restoredTemplates: Int,
        val settingsRestored: Boolean,
    )

    // ---------------------------------------------------------------------
    // 导出
    // ---------------------------------------------------------------------

    /** 将备份写入指定 Uri（由调用方通过 SAF 选择）。 */
    suspend fun exportTo(uri: Uri) = withContext(Dispatchers.IO) {
        val json = buildBackupJson()
        val resolver = context.contentResolver
        val out = resolver.openOutputStream(uri, "wt")
            ?: throw IOException("无法打开导出文件")
        out.use { it.write(json.toByteArray(Charsets.UTF_8)) }
    }

    private suspend fun buildBackupJson(): String {
        val root = JSONObject()
        root.put(KEY_VERSION, BACKUP_VERSION)
        root.put(KEY_CREATED_AT, System.currentTimeMillis())
        root.put(KEY_APP_ID, context.packageName)

        // 应用级设置
        val settingsObj = JSONObject().apply {
            put(KEY_AUTO_REFRESH, settingsStore.get(ConfundoSettings.autoRefreshEnabled))
            put(KEY_INTERVAL_DAYS, settingsStore.get(ConfundoSettings.refreshIntervalDays))
            put(KEY_DARK_MODE, settingsStore.get(ConfundoSettings.darkMode).toBackupInt())
            put(KEY_DYNAMIC_COLOR, settingsStore.get(ConfundoSettings.dynamicColor))
            put(KEY_RANDOMIZE_ACTIVATION, settingsStore.get(ConfundoSettings.randomizeActivationTime))
            put(KEY_RANDOMIZE_BOOT, settingsStore.get(ConfundoSettings.randomizeBootTime))
            put(KEY_BLOCK_ALBUM_METADATA_USER, settingsStore.get(ConfundoSettings.blockAlbumMetadataUser))
            put(KEY_BLOCK_ALBUM_METADATA_SYSTEM, settingsStore.get(ConfundoSettings.blockAlbumMetadataSystem))
            put(KEY_BLOCK_GRAVITY_SENSOR_USER, settingsStore.get(ConfundoSettings.blockGravitySensorUser))
            put(KEY_BLOCK_GRAVITY_SENSOR_SYSTEM, settingsStore.get(ConfundoSettings.blockGravitySensorSystem))
            put(KEY_BLOCK_MAGNETIC_SENSOR_USER, settingsStore.get(ConfundoSettings.blockMagneticSensorUser))
            put(KEY_BLOCK_MAGNETIC_SENSOR_SYSTEM, settingsStore.get(ConfundoSettings.blockMagneticSensorSystem))
            put(KEY_BLOCK_LIGHT_SENSOR_USER, settingsStore.get(ConfundoSettings.blockLightSensorUser))
            put(KEY_BLOCK_LIGHT_SENSOR_SYSTEM, settingsStore.get(ConfundoSettings.blockLightSensorSystem))
            put(KEY_BLOCK_AUDIO_STATE_USER, settingsStore.get(ConfundoSettings.blockAudioStateUser))
            put(KEY_BLOCK_AUDIO_STATE_SYSTEM, settingsStore.get(ConfundoSettings.blockAudioStateSystem))
            put(
                KEY_ALBUM_METADATA_EXCEPTIONS,
                disabledToJson(configRepository.getPrivacyExceptions(PrivacyFeature.ALBUM_METADATA)),
            )
            put(
                KEY_GRAVITY_SENSOR_EXCEPTIONS,
                disabledToJson(configRepository.getPrivacyExceptions(PrivacyFeature.GRAVITY_SENSOR)),
            )
            put(
                KEY_MAGNETIC_SENSOR_EXCEPTIONS,
                disabledToJson(configRepository.getPrivacyExceptions(PrivacyFeature.MAGNETIC_SENSOR)),
            )
            put(
                KEY_LIGHT_SENSOR_EXCEPTIONS,
                disabledToJson(configRepository.getPrivacyExceptions(PrivacyFeature.LIGHT_SENSOR)),
            )
            put(
                KEY_AUDIO_STATE_EXCEPTIONS,
                disabledToJson(configRepository.getPrivacyExceptions(PrivacyFeature.AUDIO_STATE)),
            )
        }
        root.put(KEY_SETTINGS, settingsObj)

        // 每个 App 的配置
        val appsArr = org.json.JSONArray()
        configRepository.exportConfigs().forEach { (pkg, cfg) ->
            val obj = JSONObject()
            obj.put(KEY_PACKAGE, pkg)
            obj.put(KEY_ENABLED, cfg.enabled)
            obj.put(KEY_AUTO_RESET, cfg.autoReset)
            obj.put(KEY_NATIVE_HOOK, cfg.nativeHookEnabled)
            obj.put(KEY_INJECT_MODE, cfg.injectMode.storage)
            obj.put(KEY_FIELDS, fieldsToJson(cfg.fields))
            if (cfg.disabledFields.isNotEmpty()) {
                obj.put(KEY_DISABLED_FIELDS, disabledToJson(cfg.disabledFields))
            }
            appsArr.put(obj)
        }
        root.put(KEY_APPS, appsArr)

        // 模版
        val templatesArr = org.json.JSONArray()
        configRepository.exportTemplates().forEach { tpl ->
            val obj = JSONObject()
            obj.put(KEY_TEMPLATE_ID, tpl.id)
            obj.put(KEY_TEMPLATE_NAME, tpl.name)
            obj.put(KEY_FIELDS, fieldsToJson(tpl.fields))
            if (tpl.disabledFields.isNotEmpty()) {
                obj.put(KEY_DISABLED_FIELDS, disabledToJson(tpl.disabledFields))
            }
            templatesArr.put(obj)
        }
        root.put(KEY_TEMPLATES, templatesArr)

        return root.toString(2)
    }

    private fun fieldsToJson(fields: Map<String, String>): JSONObject {
        val obj = JSONObject()
        // 仅导出非空字段，减小体积。
        fields.forEach { (k, v) -> if (v.isNotBlank()) obj.put(k, v) }
        return obj
    }

    private fun disabledToJson(disabled: Set<String>): org.json.JSONArray {
        val arr = org.json.JSONArray()
        disabled.sorted().forEach { arr.put(it) }
        return arr
    }

    // ---------------------------------------------------------------------
    // 恢复
    // ---------------------------------------------------------------------

    /** 从指定 Uri 读取并恢复备份。已卸载的应用会被跳过。 */
    suspend fun restoreFrom(uri: Uri): RestoreSummary = withContext(Dispatchers.IO) {
        val raw = context.contentResolver.openInputStream(uri)
            ?.use { it.readBytes().toString(Charsets.UTF_8) }
            ?: throw IOException("无法读取备份文件")
        restoreFromJson(raw)
    }

    private suspend fun restoreFromJson(raw: String): RestoreSummary {
        val root = try {
            JSONObject(raw)
        } catch (e: JSONException) {
            throw IllegalArgumentException("备份文件格式无效，无法解析", e)
        }

        val version = root.optInt(KEY_VERSION, -1)
        if (version <= 0) {
            throw IllegalArgumentException("这不是有效的 Confundo 备份文件")
        }
        if (version > BACKUP_VERSION) {
            throw IllegalArgumentException("备份文件版本 ($version) 高于当前应用支持的版本，请升级应用后重试")
        }

        // 恢复应用级设置
        var settingsRestored = false
        root.optJSONObject(KEY_SETTINGS)?.let { obj ->
            settingsStore.set(ConfundoSettings.autoRefreshEnabled, obj.optBoolean(KEY_AUTO_REFRESH, false))
            settingsStore.set(
                ConfundoSettings.refreshIntervalDays,
                obj.optInt(KEY_INTERVAL_DAYS, ConfundoSettings.DEFAULT_INTERVAL_DAYS)
                    .coerceIn(ConfundoSettings.MIN_INTERVAL_DAYS, ConfundoSettings.MAX_INTERVAL_DAYS),
            )
            settingsStore.set(ConfundoSettings.darkMode, DarkMode.fromBackupInt(obj.optInt(KEY_DARK_MODE, 0)))
            settingsStore.set(ConfundoSettings.dynamicColor, obj.optBoolean(KEY_DYNAMIC_COLOR, true))
            settingsStore.set(ConfundoSettings.randomizeActivationTime, obj.optBoolean(KEY_RANDOMIZE_ACTIVATION, false))
            settingsStore.set(ConfundoSettings.randomizeBootTime, obj.optBoolean(KEY_RANDOMIZE_BOOT, false))
            settingsRestored = true
        }

        // 恢复每个 App 的配置，跳过已卸载的应用
        val installed = configRepository.installedPackages()
        root.optJSONObject(KEY_SETTINGS)?.let { obj ->
            settingsStore.set(ConfundoSettings.blockAlbumMetadataUser, obj.optBoolean(KEY_BLOCK_ALBUM_METADATA_USER, false))
            settingsStore.set(ConfundoSettings.blockAlbumMetadataSystem, obj.optBoolean(KEY_BLOCK_ALBUM_METADATA_SYSTEM, false))
            settingsStore.set(ConfundoSettings.blockGravitySensorUser, obj.optBoolean(KEY_BLOCK_GRAVITY_SENSOR_USER, false))
            settingsStore.set(ConfundoSettings.blockGravitySensorSystem, obj.optBoolean(KEY_BLOCK_GRAVITY_SENSOR_SYSTEM, false))
            settingsStore.set(ConfundoSettings.blockMagneticSensorUser, obj.optBoolean(KEY_BLOCK_MAGNETIC_SENSOR_USER, false))
            settingsStore.set(ConfundoSettings.blockMagneticSensorSystem, obj.optBoolean(KEY_BLOCK_MAGNETIC_SENSOR_SYSTEM, false))
            settingsStore.set(ConfundoSettings.blockLightSensorUser, obj.optBoolean(KEY_BLOCK_LIGHT_SENSOR_USER, false))
            settingsStore.set(ConfundoSettings.blockLightSensorSystem, obj.optBoolean(KEY_BLOCK_LIGHT_SENSOR_SYSTEM, false))
            settingsStore.set(ConfundoSettings.blockAudioStateUser, obj.optBoolean(KEY_BLOCK_AUDIO_STATE_USER, false))
            settingsStore.set(ConfundoSettings.blockAudioStateSystem, obj.optBoolean(KEY_BLOCK_AUDIO_STATE_SYSTEM, false))
            obj.optJSONArray(KEY_ALBUM_METADATA_EXCEPTIONS)?.let { arr ->
                val pkgs = (0 until arr.length()).mapNotNull { arr.optString(it, "").takeIf(String::isNotBlank) }
                    .filter { it in installed }.toSet()
                configRepository.setPrivacyExceptions(PrivacyFeature.ALBUM_METADATA, pkgs)
            }
            obj.optJSONArray(KEY_GRAVITY_SENSOR_EXCEPTIONS)?.let { arr ->
                val pkgs = (0 until arr.length()).mapNotNull { arr.optString(it, "").takeIf(String::isNotBlank) }
                    .filter { it in installed }.toSet()
                configRepository.setPrivacyExceptions(PrivacyFeature.GRAVITY_SENSOR, pkgs)
            }
            obj.optJSONArray(KEY_MAGNETIC_SENSOR_EXCEPTIONS)?.let { arr ->
                val pkgs = (0 until arr.length()).mapNotNull { arr.optString(it, "").takeIf(String::isNotBlank) }
                    .filter { it in installed }.toSet()
                configRepository.setPrivacyExceptions(PrivacyFeature.MAGNETIC_SENSOR, pkgs)
            }
            obj.optJSONArray(KEY_LIGHT_SENSOR_EXCEPTIONS)?.let { arr ->
                val pkgs = (0 until arr.length()).mapNotNull { arr.optString(it, "").takeIf(String::isNotBlank) }
                    .filter { it in installed }.toSet()
                configRepository.setPrivacyExceptions(PrivacyFeature.LIGHT_SENSOR, pkgs)
            }
            obj.optJSONArray(KEY_AUDIO_STATE_EXCEPTIONS)?.let { arr ->
                val pkgs = (0 until arr.length()).mapNotNull { arr.optString(it, "").takeIf(String::isNotBlank) }
                    .filter { it in installed }.toSet()
                configRepository.setPrivacyExceptions(PrivacyFeature.AUDIO_STATE, pkgs)
            }
        }
        var restoredApps = 0
        var skippedApps = 0
        root.optJSONArray(KEY_APPS)?.let { arr ->
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val pkg = obj.optString(KEY_PACKAGE, "").takeIf { it.isNotBlank() } ?: continue
                if (pkg !in installed) {
                    skippedApps++
                    continue
                }
                val config = ConfigRepository.AppConfig(
                    enabled = obj.optBoolean(KEY_ENABLED, false),
                    autoReset = obj.optBoolean(KEY_AUTO_RESET, false),
                    nativeHookEnabled = obj.optBoolean(KEY_NATIVE_HOOK, false),
                    injectMode = InjectMode.fromStorage(obj.optString(KEY_INJECT_MODE, "")),
                    fields = jsonToFields(obj.optJSONObject(KEY_FIELDS)),
                    disabledFields = jsonToDisabledFields(obj.optJSONArray(KEY_DISABLED_FIELDS)),
                )
                runCatching { configRepository.writeAppConfig(pkg, config) }
                    .onSuccess { restoredApps++ }
                    .onFailure { skippedApps++ }
            }
        }

        // 恢复模版
        var restoredTemplates = 0
        root.optJSONArray(KEY_TEMPLATES)?.let { arr ->
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString(KEY_TEMPLATE_ID, "").takeIf { it.isNotBlank() } ?: continue
                val detail = ConfigRepository.TemplateDetail(
                    id = id,
                    name = obj.optString(KEY_TEMPLATE_NAME, ""),
                    fields = jsonToFields(obj.optJSONObject(KEY_FIELDS)),
                    disabledFields = jsonToDisabledFields(obj.optJSONArray(KEY_DISABLED_FIELDS)),
                )
                runCatching { configRepository.importTemplate(detail) }
                    .onSuccess { restoredTemplates++ }
            }
        }

        return RestoreSummary(
            restoredApps = restoredApps,
            skippedApps = skippedApps,
            restoredTemplates = restoredTemplates,
            settingsRestored = settingsRestored,
        )
    }

    /** 只保留已知字段键，忽略未知/无效项，保证向后兼容。 */
    private fun jsonToFields(obj: JSONObject?): Map<String, String> {
        if (obj == null) return emptyMap()
        val validKeys = FieldKeys.fieldEntries.map { it.first }.toSet()
        val result = LinkedHashMap<String, String>()
        obj.keys().forEach { key ->
            if (key in validKeys) {
                val value = obj.optString(key, "")
                if (value.isNotBlank()) result[key] = value
            }
        }
        return result
    }

    private fun jsonToDisabledFields(arr: org.json.JSONArray?): Set<String> {
        if (arr == null) return emptySet()
        val validKeys = FieldKeys.fieldEntries.map { it.first }.toSet()
        val result = LinkedHashSet<String>()
        for (i in 0 until arr.length()) {
            val key = arr.optString(i, "")
            if (key in validKeys) result.add(key)
        }
        return result
    }
}
