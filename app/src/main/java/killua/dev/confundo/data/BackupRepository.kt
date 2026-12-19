package killua.dev.confundo.data

import android.content.Context
import android.net.Uri
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import dagger.hilt.android.qualifiers.ApplicationContext
import killua.dev.arsenal.data.settings.SettingDefinition
import killua.dev.arsenal.data.settings.SettingsStore
import killua.dev.confundo.ui.pages.home.FieldKeys
import killua.dev.arsenal.core.coroutine.DispatcherProvider
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class BackupRepository @Inject constructor(
    private val dispatchers: DispatcherProvider,
    @param:ApplicationContext private val context: Context,
    private val configRepository: ConfigRepository,
    private val settingsStore: SettingsStore,
    private val dataStore: DataStore<Preferences>,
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

        private const val KEY_INTERVAL_DAYS = "intervalDays"
        private const val KEY_DARK_MODE = "darkMode"
        private val booleans = with(ConfundoSettings) {
            mapOf(
                "autoRefreshEnabled" to autoRefreshEnabled,
                "spoofNewApps" to spoofNewApps,
                KEY_NATIVE_HOOK to nativeHookEnabled,
                "dynamicColor" to dynamicColor,
                "randomizeActivationTime" to randomizeActivationTime,
                "randomizeBootTime" to randomizeBootTime,
                "blockAlbumMetadataUser" to blockAlbumMetadataUser,
                "blockAlbumMetadataSystem" to blockAlbumMetadataSystem,
                "blockGravitySensorUser" to blockGravitySensorUser,
                "blockGravitySensorSystem" to blockGravitySensorSystem,
                "blockMagneticSensorUser" to blockMagneticSensorUser,
                "blockMagneticSensorSystem" to blockMagneticSensorSystem,
                "blockLightSensorUser" to blockLightSensorUser,
                "blockLightSensorSystem" to blockLightSensorSystem,
                "blockAudioStateUser" to blockAudioStateUser,
                "blockAudioStateSystem" to blockAudioStateSystem,
                "blockScreenCaptureUser" to blockScreenCaptureUser,
                "blockScreenCaptureSystem" to blockScreenCaptureSystem,
            )
        }
        private val exceptions = mapOf(
            "albumMetadataExceptions" to PrivacyFeature.ALBUM_METADATA,
            "gravitySensorExceptions" to PrivacyFeature.GRAVITY_SENSOR,
            "magneticSensorExceptions" to PrivacyFeature.MAGNETIC_SENSOR,
            "lightSensorExceptions" to PrivacyFeature.LIGHT_SENSOR,
            "audioStateExceptions" to PrivacyFeature.AUDIO_STATE,
            "screenCaptureExceptions" to PrivacyFeature.SCREEN_CAPTURE,
        )
        private val fieldKeys = FieldKeys.fieldEntries.map { it.first }.toSet()

        internal fun booleanJson(read: (SettingDefinition<Boolean>) -> Boolean) = JSONObject().apply {
            booleans.forEach { (key, setting) -> put(key, read(setting)) }
        }

        internal fun booleanUpdates(settings: JSONObject) = mutablePreferencesOf().apply {
            booleans.forEach { (key, setting) ->
                if (settings.has(key)) this[booleanPreferencesKey(setting.name)] = settings.getBoolean(key)
            }
        }

        internal fun appOptionsJson(cfg: ConfigRepository.AppConfig) = JSONObject().apply {
            put(KEY_ENABLED, cfg.enabled)
            put(KEY_AUTO_RESET, cfg.autoReset)
            put(KEY_NATIVE_HOOK, cfg.nativeHookEnabled)
            put(KEY_INJECT_MODE, cfg.injectMode.storage)
        }

        internal fun appOptions(obj: JSONObject) = buildMap<String, Any> {
            if (obj.has(KEY_ENABLED)) put(FieldKeys.ENABLED, obj.getBoolean(KEY_ENABLED))
            if (obj.has(KEY_AUTO_RESET)) put(FieldKeys.AUTO_RESET, obj.getBoolean(KEY_AUTO_RESET))
            if (obj.has(KEY_NATIVE_HOOK)) put(FieldKeys.NATIVE_HOOK_ENABLED, obj.getBoolean(KEY_NATIVE_HOOK))
            if (obj.has(KEY_INJECT_MODE)) {
                put(FieldKeys.INJECT_MODE, InjectMode.fromStorage(obj.getString(KEY_INJECT_MODE)).storage)
            }
        }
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
    suspend fun exportTo(uri: Uri) = withContext(dispatchers.io) {
        val json = buildBackupJson()
        val resolver = context.contentResolver
        val out = resolver.openOutputStream(uri, "wt")
            ?: throw IOException("无法打开导出文件")
        out.use { it.write(json.toByteArray(Charsets.UTF_8)) }
    }

    private suspend fun buildBackupJson(): String {
        settingsStore.awaitLoaded()
        val root = JSONObject()
        root.put(KEY_VERSION, BACKUP_VERSION)
        root.put(KEY_CREATED_AT, System.currentTimeMillis())
        root.put(KEY_APP_ID, context.packageName)

        // 应用级设置
        val settingsObj = booleanJson(settingsStore::get).apply {
            put(KEY_INTERVAL_DAYS, settingsStore.get(ConfundoSettings.refreshIntervalDays))
            put(KEY_DARK_MODE, settingsStore.get(ConfundoSettings.darkMode).toBackupInt())
            exceptions.forEach { (key, feature) ->
                put(key, disabledToJson(configRepository.getPrivacyExceptions(feature)))
            }
        }
        root.put(KEY_SETTINGS, settingsObj)

        // 每个 App 的配置
        val appsArr = JSONArray()
        configRepository.exportConfigs().forEach { (pkg, cfg) ->
            val obj = appOptionsJson(cfg)
            obj.put(KEY_PACKAGE, pkg)
            obj.put(KEY_FIELDS, JSONObject(cfg.fields))
            obj.put(KEY_DISABLED_FIELDS, disabledToJson(cfg.disabledFields))
            appsArr.put(obj)
        }
        root.put(KEY_APPS, appsArr)

        // 模版
        val templatesArr = JSONArray()
        configRepository.exportTemplates().forEach { tpl ->
            val obj = JSONObject()
            obj.put(KEY_TEMPLATE_ID, tpl.id)
            obj.put(KEY_TEMPLATE_NAME, tpl.name)
            obj.put(KEY_FIELDS, JSONObject(tpl.fields))
            obj.put(KEY_DISABLED_FIELDS, disabledToJson(tpl.disabledFields))
            templatesArr.put(obj)
        }
        root.put(KEY_TEMPLATES, templatesArr)

        return root.toString(2)
    }

    private fun disabledToJson(disabled: Set<String>) = JSONArray(disabled.sorted())

    // ---------------------------------------------------------------------
    // 恢复
    // ---------------------------------------------------------------------

    /** 从指定 Uri 读取并恢复备份。已卸载的应用会被跳过。 */
    suspend fun restoreFrom(uri: Uri): RestoreSummary = withContext(dispatchers.io) {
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

        val installed = configRepository.installedPackages()
        val settings = if (root.has(KEY_SETTINGS)) root.getJSONObject(KEY_SETTINGS) else JSONObject()
        val updates = booleanUpdates(settings)
        if (settings.has(KEY_INTERVAL_DAYS)) {
            updates[intPreferencesKey(ConfundoSettings.refreshIntervalDays.name)] = settings.getInt(KEY_INTERVAL_DAYS)
                .coerceIn(ConfundoSettings.MIN_INTERVAL_DAYS, ConfundoSettings.MAX_INTERVAL_DAYS)
        }
        if (settings.has(KEY_DARK_MODE)) {
            updates[stringPreferencesKey(ConfundoSettings.darkMode.name)] =
                DarkMode.fromBackupInt(settings.getInt(KEY_DARK_MODE)).name
        }
        val privacy = exceptions.filterKeys(settings::has).entries.associate { (key, feature) ->
            feature.exceptionsSpKey to settings.getJSONArray(key).encoded(installed)
        }
        var skippedApps = 0
        val apps = mutableMapOf<String, Map<String, Any?>>()
        root.records(KEY_APPS).forEach { obj ->
            val pkg = obj.get(KEY_PACKAGE) as String
            require(pkg.isNotBlank()) { "应用包名为空" }
            if (pkg !in installed) {
                skippedApps++
            } else {
                apps[pkg] = obj.fields().apply { putAll(appOptions(obj)) }
            }
        }
        val templates = root.records(KEY_TEMPLATES).associate { obj ->
            val id = obj.get(KEY_TEMPLATE_ID) as String
            require(id.isNotBlank()) { "模版 ID 为空" }
            id to obj.fields().apply {
                if (obj.has(KEY_TEMPLATE_NAME)) put(KEY_TEMPLATE_NAME, obj.getString(KEY_TEMPLATE_NAME))
            }
        }
        configRepository.restore(apps, templates, privacy) {
            if (root.has(KEY_SETTINGS)) dataStore.edit { it += updates }
        }
        return RestoreSummary(apps.size, skippedApps, templates.size, root.has(KEY_SETTINGS))
    }

    private fun JSONObject.records(key: String): List<JSONObject> {
        if (!has(key)) return emptyList()
        val array = getJSONArray(key)
        return List(array.length(), array::getJSONObject)
    }

    private fun JSONObject.fields(): MutableMap<String, Any?> {
        val result = mutableMapOf<String, Any?>()
        if (has(KEY_FIELDS)) {
            val fields = getJSONObject(KEY_FIELDS)
            fields.keys().forEach { key ->
                if (key in fieldKeys) result[key] = (fields.get(key) as String).ifBlank { null }
            }
        }
        if (has(KEY_DISABLED_FIELDS)) {
            result[FieldKeys.DISABLED_FIELDS] = getJSONArray(KEY_DISABLED_FIELDS).encoded(fieldKeys)
        }
        return result
    }

    private fun JSONArray.encoded(allowed: Set<String>): String? =
        DisabledFieldsCodec.encode(List(length()) { get(it) as String }.intersect(allowed)).ifEmpty { null }
}
