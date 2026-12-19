package killua.dev.confundo.data

import android.content.Context
import killua.dev.arsenal.utils.packages.queryInstalledApplications
import com.highcapable.yukihookapi.hook.factory.prefs
import dagger.hilt.android.qualifiers.ApplicationContext
import killua.dev.arsenal.appmanager.auto.SkipReason
import killua.dev.arsenal.appmanager.auto.skipNewApp
import killua.dev.arsenal.data.settings.SettingsStore
import killua.dev.confundo.ui.pages.home.FieldKeys
import killua.dev.arsenal.core.coroutine.DispatcherProvider
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

@Singleton
class ConfigRepository @Inject constructor(
    private val dispatchers: DispatcherProvider,
    @param:ApplicationContext private val context: Context,
    private val settingsStore: SettingsStore,
) {

    companion object {
        private const val TEMPLATES_PREFS = "_templates"
        private const val IDS_KEY = "ids"
        private const val TEMPLATE_PREFIX = "_template_"
        private const val TEMPLATE_NAME_KEY = "name"
        private const val PKG_GMS = "com.google.android.gms"
        private const val PKG_VENDING = "com.android.vending"

        private fun templatePrefs(id: String) = "$TEMPLATE_PREFIX$id"
    }

    data class BatchFieldToggleResult(
        val affectedCount: Int,
        val blockedByGlobalTime: Boolean,
    )

    private fun installedVersionName(pkg: String): String? = runCatching {
        @Suppress("DEPRECATION")
        context.packageManager.getPackageInfo(pkg, 0).versionName
    }.getOrNull()

    private fun randomFields(includeActivationTime: Boolean, includeBootTime: Boolean): Map<String, String> =
        RandomEngine.generate(
            includeActivationTime = includeActivationTime,
            includeBootTime = includeBootTime,
            installedGmsVersion = installedVersionName(PKG_GMS),
            installedPlayVersion = installedVersionName(PKG_VENDING),
        )

    private fun globalTimeFlags(): Pair<Boolean, Boolean> =
        settingsStore.get(ConfundoSettings.randomizeActivationTime) to
            settingsStore.get(ConfundoSettings.randomizeBootTime)

    private val validFieldKeys: Set<String> by lazy {
        FieldKeys.fieldEntries.mapTo(LinkedHashSet()) { it.first }
    }

    /** 失效总线。 */
    private val invalidations = MutableSharedFlow<Set<String>>(
        replay = 0,
        extraBufferCapacity = 128,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    private val writeMutex = Mutex()

    private class Batch : CoroutineContext.Element {
        companion object Key : CoroutineContext.Key<Batch>
        override val key = Key
        val names = linkedSetOf<String>()
    }

    suspend fun batch(block: suspend () -> Unit) {
        val batch = Batch()
        try {
            withContext(dispatchers.io + batch) { block() }
        } finally {
            if (batch.names.isNotEmpty()) invalidations.emit(batch.names)
        }
    }

    private suspend fun notifyChanged(name: String) {
        val batch = coroutineContext[Batch]
        if (batch == null) invalidations.emit(setOf(name)) else batch.names.add(name)
    }

    // 每个 App 的配置
    data class AppConfig(
        val enabled: Boolean = false,
        val autoReset: Boolean = false,
        val nativeHookEnabled: Boolean = false,
        val injectMode: InjectMode = InjectMode.IN_APP,
        val fields: Map<String, String> = emptyMap(),
        val disabledFields: Set<String> = emptySet(),
        val fieldStates: Map<String, FieldState> = emptyMap(),
    )

    private fun readDisabledSet(prefsName: String): Set<String> {
        val raw = runCatching {
            context.prefs(prefsName).getString(FieldKeys.DISABLED_FIELDS, "")
        }.getOrDefault("")
        return DisabledFieldsCodec.decode(raw).intersect(validFieldKeys)
    }

    fun emptyFieldStates(): Map<String, FieldState> = computeStates(emptyMap(), emptySet())

    private fun computeStates(
        rawFields: Map<String, String>,
        disabledFields: Set<String>,
    ): Map<String, FieldState> {
        val (allowActivation, allowBoot) = globalTimeFlags()
        return FieldKeys.fieldEntries.associate { (key, _) ->
            key to resolveFieldState(
                key = key,
                rawValue = rawFields[key],
                disabledKeys = disabledFields,
                allowActivationTime = allowActivation,
                allowBootTime = allowBoot,
            )
        }
    }

    private fun readAppConfig(pkg: String): AppConfig {
        val p = context.prefs(pkg)
        val fields = FieldKeys.fieldEntries.associate { (key, _) ->
            key to runCatching { p.getString(key, "") }.getOrDefault("")
        }
        val disabledFields = readDisabledSet(pkg)
        return AppConfig(
            enabled = runCatching { p.getBoolean(FieldKeys.ENABLED, false) }.getOrDefault(false),
            autoReset = runCatching { p.getBoolean(FieldKeys.AUTO_RESET, false) }.getOrDefault(false),
            nativeHookEnabled = runCatching { p.getBoolean(FieldKeys.NATIVE_HOOK_ENABLED, false) }.getOrDefault(false),
            injectMode = InjectMode.fromStorage(
                runCatching { p.getString(FieldKeys.INJECT_MODE, "") }.getOrDefault("")
            ),
            fields = fields,
            disabledFields = disabledFields,
            fieldStates = computeStates(fields, disabledFields),
        )
    }

    fun appConfigFlow(pkg: String): Flow<AppConfig> =
        invalidations
            .onSubscription { emit(setOf(pkg)) }
            .mapNotNull { changed ->
                if (pkg in changed || FieldKeys.GLOBAL_PREFS in changed) readAppConfig(pkg) else null
            }
            .flowOn(dispatchers.io)

    suspend fun getAppConfig(pkg: String): AppConfig =
        withContext(dispatchers.io) { readAppConfig(pkg) }

    suspend fun isEnabled(pkg: String): Boolean = withContext(dispatchers.io) {
        runCatching { context.prefs(pkg).getBoolean(FieldKeys.ENABLED, false) }.getOrDefault(false)
    }

    fun enabledChanges(): Flow<Map<String, Boolean>> =
        invalidations.mapNotNull { changed ->
            val packages = changed.filterNot {
                it == TEMPLATES_PREFS || it == FieldKeys.GLOBAL_PREFS || it.startsWith(TEMPLATE_PREFIX)
            }
            if (packages.isEmpty()) null else enabledStates(packages)
        }.flowOn(dispatchers.io)

    suspend fun enabledStates(pkgs: List<String>): Map<String, Boolean> =
        withContext(dispatchers.io) {
            pkgs.associateWith { pkg ->
                runCatching { context.prefs(pkg).getBoolean(FieldKeys.ENABLED, false) }
                    .getOrDefault(false)
            }
        }

    suspend fun setEnabled(pkg: String, enabled: Boolean) = write(pkg) {
        context.prefs(pkg).edit {
            putBoolean(FieldKeys.ENABLED, enabled)
            // 关闭 Java Hook 总开关时，自动关闭该 App 的 Native 开关。
            if (!enabled) putBoolean(FieldKeys.NATIVE_HOOK_ENABLED, false)
        }
    }

    suspend fun setAppNativeHook(pkg: String, enabled: Boolean) = write(pkg) {
        context.prefs(pkg).edit { putBoolean(FieldKeys.NATIVE_HOOK_ENABLED, enabled) }
    }

    suspend fun setInjectMode(pkg: String, mode: InjectMode) = write(pkg) {
        context.prefs(pkg).edit {
            putString(FieldKeys.INJECT_MODE, mode.storage)
            if (mode == InjectMode.SYSTEM_SERVER) {
                putBoolean(FieldKeys.NATIVE_HOOK_ENABLED, false)
            }
        }
    }

    fun isNativeHookEnabled(): Boolean = runCatching {
        context.prefs(FieldKeys.GLOBAL_PREFS).getBoolean(FieldKeys.NATIVE_HOOK_ENABLED, false)
    }.getOrDefault(false)

    /** 写入全局 Native Hook 总开关。被 Hook 进程在下次加载目标 App 时读取，实时生效。 */
    suspend fun setNativeHookEnabled(enabled: Boolean) = withContext(dispatchers.io) {
        writeMutex.withLock {
            context.prefs(FieldKeys.GLOBAL_PREFS)
                .edit { putBoolean(FieldKeys.NATIVE_HOOK_ENABLED, enabled) }
        }
        notifyChanged(FieldKeys.GLOBAL_PREFS)
    }

    /** 同步全局时间字段开关到跨进程 SP，并通知 UI 重新计算有效字段状态。 */
    suspend fun syncGlobalTimeSetting(spKey: String, enabled: Boolean) = withContext(dispatchers.io) {
        writeMutex.withLock {
            context.prefs(FieldKeys.GLOBAL_PREFS)
                .edit { putBoolean(spKey, enabled) }
        }
        notifyChanged(FieldKeys.GLOBAL_PREFS)
    }

    private fun readPrivacyExceptionsInternal(feature: PrivacyFeature): Set<String> {
        val raw = runCatching {
            context.prefs(FieldKeys.GLOBAL_PREFS).getString(feature.exceptionsSpKey, "")
        }.getOrDefault("")
        return DisabledFieldsCodec.decode(raw)
    }

    suspend fun getPrivacyExceptions(feature: PrivacyFeature): Set<String> =
        withContext(dispatchers.io) { readPrivacyExceptionsInternal(feature) }

    fun privacyExceptionsFlow(feature: PrivacyFeature): Flow<Set<String>> =
        invalidations
            .onSubscription { emit(setOf(FieldKeys.GLOBAL_PREFS)) }
            .mapNotNull { changed ->
                if (FieldKeys.GLOBAL_PREFS in changed) readPrivacyExceptionsInternal(feature) else null
            }
            .flowOn(dispatchers.io)

    suspend fun setPrivacyExceptions(feature: PrivacyFeature, pkgs: Set<String>) =
        withContext(dispatchers.io) {
            writeMutex.withLock {
                val encoded = DisabledFieldsCodec.encode(pkgs)
                context.prefs(FieldKeys.GLOBAL_PREFS).edit {
                    if (encoded.isEmpty()) remove(feature.exceptionsSpKey)
                    else putString(feature.exceptionsSpKey, encoded)
                }
            }
            notifyChanged(FieldKeys.GLOBAL_PREFS)
        }

    suspend fun addPrivacyExceptions(feature: PrivacyFeature, pkgs: Collection<String>) {
        if (pkgs.isEmpty()) return
        setPrivacyExceptions(feature, getPrivacyExceptions(feature) + pkgs)
    }

    suspend fun removePrivacyException(feature: PrivacyFeature, pkg: String) {
        setPrivacyExceptions(feature, getPrivacyExceptions(feature) - pkg)
    }

    suspend fun setAutoReset(pkg: String, autoReset: Boolean) = write(pkg) {
        context.prefs(pkg).edit { putBoolean(FieldKeys.AUTO_RESET, autoReset) }
    }

    /**
     * 更新单个字段值（仅非 Disabled 字段可从弹窗提交）：
     * 空值移除键使其回到 [FieldState.Unset]；非空写入使其处于 [FieldState.Active]。
     */
    suspend fun updateField(pkg: String, key: String, value: String) = write(pkg) {
        context.prefs(pkg).edit {
            if (value.isBlank()) remove(key) else putString(key, value)
        }
    }

    /** 批量将指定应用的字段设为不生效（Disabled）或恢复生效（Unset / Active）。 */
    suspend fun setFieldsDisabled(
        pkg: String,
        keys: Collection<String>,
        disabled: Boolean,
    ): BatchFieldToggleResult {
        var result = BatchFieldToggleResult(0, false)
        write(pkg) {
            result = applyDisabledToggle(pkg, keys, disabled)
        }
        return result
    }

    private fun applyDisabledToggle(
        prefsName: String,
        keys: Collection<String>,
        disabled: Boolean,
    ): BatchFieldToggleResult {
        val targetKeys = keys.intersect(validFieldKeys)
        val currentDisabled = readDisabledSet(prefsName)
        val (allowActivation, allowBoot) = globalTimeFlags()

        val updated: Set<String>
        val affected: Int
        val blockedByGlobalTime: Boolean

        if (disabled) {
            updated = currentDisabled + targetKeys
            affected = targetKeys.size
            blockedByGlobalTime = false
        } else {
            val globallyBlocked = targetKeys.filter {
                isGloballyDisabledTimeKey(it, allowActivation, allowBoot)
            }.toSet()
            val allowedToEnable = targetKeys - globallyBlocked
            updated = currentDisabled - allowedToEnable
            affected = allowedToEnable.size
            blockedByGlobalTime = globallyBlocked.isNotEmpty()
        }

        val encoded = DisabledFieldsCodec.encode(updated)
        context.prefs(prefsName).edit {
            if (encoded.isEmpty()) remove(FieldKeys.DISABLED_FIELDS)
            else putString(FieldKeys.DISABLED_FIELDS, encoded)
        }
        return BatchFieldToggleResult(affected, blockedByGlobalTime)
    }

    /** 重新随机生成该 App 所有非 [FieldState.Disabled] 的字段，并强制启用。 */
    suspend fun randomFill(pkg: String) {
        write(pkg) {
            val (allowActivation, allowBoot) = globalTimeFlags()
            val disabledSet = readDisabledSet(pkg)
            val values = randomFields(allowActivation, allowBoot)
            context.prefs(pkg).edit {
                putBoolean(FieldKeys.ENABLED, true)
                values.forEach { (k, v) ->
                    if (!isFieldDisabled(k, disabledSet, allowActivation, allowBoot)) {
                        putString(k, v)
                    }
                }
            }
        }
    }

    /** 一键应用（针对未启用应用）：启用并随机填充所有非 [FieldState.Disabled] 的字段。 */
    suspend fun applyRandom(pkg: String, autoReset: Boolean, newApp: Boolean = false) {
        write(pkg) {
            // A delayed install event or retry must not replace a user's explicit configuration.
            if (newApp && context.prefs(pkg).all().isNotEmpty()) skipNewApp(SkipReason.ALREADY_CONFIGURED)
            val (allowActivation, allowBoot) = globalTimeFlags()
            val disabledSet = readDisabledSet(pkg)
            val values = randomFields(allowActivation, allowBoot)
            context.prefs(pkg).edit {
                putBoolean(FieldKeys.ENABLED, true)
                putBoolean(FieldKeys.AUTO_RESET, autoReset)
                if (newApp) {
                    putString(FieldKeys.INJECT_MODE, InjectMode.IN_APP.storage)
                    putBoolean(FieldKeys.NATIVE_HOOK_ENABLED, true)
                }
                values.forEach { (k, v) ->
                    if (!isFieldDisabled(k, disabledSet, allowActivation, allowBoot)) {
                        putString(k, v)
                    }
                }
            }
        }
    }

    /**
     * 针对已启用应用补齐所有处于 [FieldState.Unset] 的字段，保留已有 [FieldState.Active] 值与
     * [FieldState.Disabled] 状态不变。若存在被补齐的字段则返回 true。
     */
    suspend fun fillUnsetFields(pkg: String): Boolean {
        var filled = false
        withContext(dispatchers.io) {
            writeMutex.withLock {
                val cfg = readAppConfig(pkg)
                val unsetKeys = cfg.fieldStates.filterValues { it is FieldState.Unset }.keys
                if (unsetKeys.isEmpty()) return@withLock

                val (allowActivation, allowBoot) = globalTimeFlags()
                val fresh = randomFields(allowActivation, allowBoot)
                context.prefs(pkg).edit {
                    unsetKeys.forEach { key ->
                        fresh[key]?.takeIf { it.isNotBlank() }?.let {
                            putString(key, it)
                            filled = true
                        }
                    }
                }
            }
        }
        if (filled) notifyChanged(pkg)
        return filled
    }

    suspend fun packagesWithFieldData(exclude: String): List<String> = withContext(dispatchers.io) {
        val pm = context.packageManager
        val pkgs = runCatching {
            queryInstalledApplications(pm).map { it.packageName }
        }.getOrDefault(emptyList())
            .filter { it != context.packageName && it != exclude }

        pkgs.filter { pkg ->
            readDisabledSet(pkg).isNotEmpty() ||
                FieldKeys.fieldEntries.any { (key, _) ->
                    runCatching { context.prefs(pkg).getString(key, "") }.getOrDefault("").isNotBlank()
                }
        }
    }

    suspend fun copyFieldsFrom(targetPkg: String, sourcePkg: String) = write(targetPkg) {
        val source = readAppConfig(sourcePkg)
        val encodedDisabled = DisabledFieldsCodec.encode(source.disabledFields)
        context.prefs(targetPkg).edit {
            putBoolean(FieldKeys.ENABLED, true)
            FieldKeys.fieldEntries.forEach { (k, _) ->
                val v = source.fields[k].orEmpty()
                if (v.isNotBlank()) putString(k, v) else remove(k)
            }
            if (encodedDisabled.isEmpty()) remove(FieldKeys.DISABLED_FIELDS)
            else putString(FieldKeys.DISABLED_FIELDS, encodedDisabled)
        }
    }

    /** 将某模板的字段与禁用状态应用到指定 App。 */
    suspend fun applyTemplate(pkg: String, templateId: String) = write(pkg) {
        val tplPrefsName = templatePrefs(templateId)
        val tplFields = readTemplateFields(templateId)
        val tplDisabled = readDisabledSet(tplPrefsName)
        val encodedDisabled = DisabledFieldsCodec.encode(tplDisabled)
        context.prefs(pkg).edit {
            putBoolean(FieldKeys.ENABLED, true)
            putBoolean(FieldKeys.AUTO_RESET, false)
            FieldKeys.fieldEntries.forEach { (k, _) ->
                val v = tplFields[k].orEmpty()
                if (v.isNotBlank()) putString(k, v) else remove(k)
            }
            if (encodedDisabled.isEmpty()) remove(FieldKeys.DISABLED_FIELDS)
            else putString(FieldKeys.DISABLED_FIELDS, encodedDisabled)
        }
    }

    internal suspend fun refreshEligibleApps(packages: Set<String>) = batch {
        packages.forEach { pkg ->
            coroutineContext.ensureActive()
            refreshIfEligible(pkg)
        }
    }

    /** 在同一把锁下检查开关和写入，未参与重置的应用不读取字段。 */
    private suspend fun refreshIfEligible(pkg: String) {
        writeMutex.withLock {
            val eligible = runCatching {
                val prefs = context.prefs(pkg)
                prefs.getBoolean(FieldKeys.ENABLED, false) &&
                    prefs.getBoolean(FieldKeys.AUTO_RESET, false)
            }.getOrDefault(false)
            if (!eligible) return

            val (allowActivation, allowBoot) = globalTimeFlags()
            val disabledSet = readDisabledSet(pkg)
            val fresh = randomFields(allowActivation, allowBoot)
            context.prefs(pkg).edit {
                fresh.forEach { (key, value) ->
                    if (!isFieldDisabled(key, disabledSet, allowActivation, allowBoot)) {
                        putString(key, value)
                    }
                }
            }
        }
        notifyChanged(pkg)
    }

    /** 清空所有 App 的某个字段值（移除键值回到 Unset）。 */
    suspend fun clearFieldForAll(key: String) = withContext(dispatchers.io) {
        val pm = context.packageManager
        val pkgs = runCatching {
            queryInstalledApplications(pm).map { it.packageName }
        }.getOrDefault(emptyList()).filter { it != context.packageName }

        pkgs.forEach { pkg ->
            val current = runCatching { context.prefs(pkg).getString(key, "") }.getOrDefault("")
            if (current.isNotBlank()) {
                writeMutex.withLock {
                    context.prefs(pkg).edit { remove(key) }
                }
                notifyChanged(pkg)
            }
        }
    }

    /** 当前设备已安装的包名集合（用于恢复时判断某个应用是否仍然存在）。 */
    suspend fun installedPackages(): Set<String> = withContext(dispatchers.io) {
        queryInstalledApplications(context.packageManager)
            .mapTo(mutableSetOf()) { it.packageName }
    }

    /** 即使应用停用，也保留非默认选项和字段。 */
    suspend fun exportConfigs(): Map<String, AppConfig> = withContext(dispatchers.io) {
        val pm = context.packageManager
        val pkgs = runCatching {
            queryInstalledApplications(pm).map { it.packageName }
        }.getOrDefault(emptyList()).filter { it != context.packageName }

        pkgs.mapNotNull { pkg ->
            val cfg = runCatching { readAppConfig(pkg) }.getOrNull() ?: return@mapNotNull null
            if (cfg.hasBackupData()) pkg to cfg else null
        }.toMap()
    }

    /** 导出全部模版详情（供备份使用）。 */
    suspend fun exportTemplates(): List<TemplateDetail> = withContext(dispatchers.io) {
        readTemplateIds().map { id -> readTemplateDetailInternal(id) }
    }

    internal suspend fun restore(
        apps: Map<String, Map<String, Any?>>,
        templates: Map<String, Map<String, Any?>>,
        exceptions: Map<String, String?>,
        saveSettings: suspend () -> Unit,
    ) = writeMutex.withLock {
        val changes = apps.toMutableMap()
        if (exceptions.isNotEmpty()) changes[FieldKeys.GLOBAL_PREFS] = exceptions
        if (templates.isNotEmpty()) {
            templates.forEach { (id, values) -> changes[templatePrefs(id)] = values }
            val ids = readTemplateIds() union templates.keys
            changes[TEMPLATES_PREFS] = mapOf(IDS_KEY to JSONArray(ids).toString())
        }
        val undo = linkedMapOf<String, Map<String, Any?>>()
        try {
            changes.forEach { (name, values) ->
                coroutineContext.ensureActive()
                val before = context.prefs(name).all()
                undo[name] = values.keys.associateWith { before[it] }
                commit(name, values)
            }
            coroutineContext.ensureActive()
            withContext(NonCancellable) { saveSettings() }
        } catch (failure: Throwable) {
            val rollbackErrors = mutableListOf<Throwable>()
            undo.entries.reversed().forEach { (name, values) ->
                runCatching { commit(name, values) }.onFailure { rollbackErrors.add(it) }
            }
            if (rollbackErrors.isNotEmpty()) {
                throw IllegalStateException("恢复失败，部分配置未能回滚：${failure.message}", failure).apply {
                    rollbackErrors.forEach(::addSuppressed)
                }
            }
            throw failure
        }
        invalidations.emit(changes.keys)
    }

    private fun commit(name: String, values: Map<String, Any?>) {
        val editor = context.prefs(name).edit()
        values.forEach { (key, value) ->
            when (value) {
                null -> editor.remove(key)
                is Boolean -> editor.putBoolean(key, value)
                is String -> editor.putString(key, value)
                else -> error("配置类型错误：$key")
            }
        }
        check(editor.commit()) { "配置写入失败：$name" }
    }

    private suspend fun write(pkg: String, block: () -> Unit) {
        withContext(dispatchers.io) {
            writeMutex.withLock { block() }
        }
        notifyChanged(pkg)
    }

    private suspend fun writeTemplates(
        changedPrefs: List<String>,
        block: () -> Unit,
    ) {
        withContext(dispatchers.io) {
            writeMutex.withLock { block() }
        }
        changedPrefs.forEach { notifyChanged(it) }
    }

    // 模板
    data class Template(val id: String, val name: String)

    data class TemplateDetail(
        val id: String,
        val name: String,
        val fields: Map<String, String>,
        val disabledFields: Set<String> = emptySet(),
        val fieldStates: Map<String, FieldState> = emptyMap(),
    )

    private fun readTemplateIds(): List<String> {
        val json = context.prefs(TEMPLATES_PREFS).getString(IDS_KEY, "[]")
        return try {
            val arr = JSONArray(json)
            (0 until arr.length()).map { arr.getString(it) }
        } catch (e: Exception) {
            throw IllegalStateException("Template ids corrupted", e)
        }
    }

    private fun writeTemplateIds(ids: List<String>) {
        val arr = JSONArray()
        ids.forEach { arr.put(it) }
        context.prefs(TEMPLATES_PREFS).edit { putString(IDS_KEY, arr.toString()) }
    }

    private fun readTemplateFields(id: String): Map<String, String> {
        val p = context.prefs(templatePrefs(id))
        return FieldKeys.fieldEntries.associate { (key, _) ->
            key to runCatching { p.getString(key, "") }.getOrDefault("")
        }
    }

    private fun readTemplateDetailInternal(id: String): TemplateDetail {
        val prefsName = templatePrefs(id)
        val name = runCatching {
            context.prefs(prefsName).getString(TEMPLATE_NAME_KEY, "")
        }.getOrDefault("")
        val fields = readTemplateFields(id)
        val disabled = readDisabledSet(prefsName)
        return TemplateDetail(
            id = id,
            name = name,
            fields = fields,
            disabledFields = disabled,
            fieldStates = computeStates(fields, disabled),
        )
    }

    private fun readTemplates(): List<Template> = readTemplateIds().map { id ->
        val name = runCatching {
            context.prefs(templatePrefs(id)).getString(TEMPLATE_NAME_KEY, "")
        }.getOrDefault("")
        Template(id, name)
    }

    fun templatesFlow(): Flow<List<Template>> =
        invalidations
            .onSubscription { emit(setOf(TEMPLATES_PREFS)) }
            .mapNotNull { changed -> if (TEMPLATES_PREFS in changed) readTemplates() else null }
            .flowOn(dispatchers.io)

    suspend fun getTemplates(): List<Template> = withContext(dispatchers.io) { readTemplates() }

    suspend fun getTemplateDetail(id: String): TemplateDetail =
        withContext(dispatchers.io) { readTemplateDetailInternal(id) }

    suspend fun createTemplate(name: String): String = withContext(dispatchers.io) {
        val id = UUID.randomUUID().toString()
        writeTemplates(listOf(TEMPLATES_PREFS)) {
            context.prefs(templatePrefs(id)).edit { putString(TEMPLATE_NAME_KEY, name) }
            writeTemplateIds(readTemplateIds() + id)
        }
        id
    }

    suspend fun setTemplateName(id: String, name: String) {
        writeTemplates(listOf(TEMPLATES_PREFS, templatePrefs(id))) {
            context.prefs(templatePrefs(id)).edit { putString(TEMPLATE_NAME_KEY, name) }
        }
    }

    suspend fun updateTemplateField(id: String, key: String, value: String) {
        writeTemplates(listOf(templatePrefs(id))) {
            context.prefs(templatePrefs(id)).edit {
                if (value.isBlank()) remove(key) else putString(key, value)
            }
        }
    }

    suspend fun setTemplateFieldsDisabled(
        id: String,
        keys: Collection<String>,
        disabled: Boolean,
    ): BatchFieldToggleResult {
        var result = BatchFieldToggleResult(0, false)
        val prefsName = templatePrefs(id)
        writeTemplates(listOf(prefsName)) {
            result = applyDisabledToggle(prefsName, keys, disabled)
        }
        return result
    }

    suspend fun randomFillTemplate(id: String) {
        val prefsName = templatePrefs(id)
        writeTemplates(listOf(prefsName)) {
            val (allowActivation, allowBoot) = globalTimeFlags()
            val disabledSet = readDisabledSet(prefsName)
            val values = randomFields(allowActivation, allowBoot)
            context.prefs(prefsName).edit {
                values.forEach { (k, v) ->
                    if (!isFieldDisabled(k, disabledSet, allowActivation, allowBoot)) {
                        putString(k, v)
                    }
                }
            }
        }
    }

    fun templateDetailFlow(id: String): Flow<TemplateDetail> {
        val prefsName = templatePrefs(id)
        return invalidations
            .onSubscription { emit(setOf(prefsName)) }
            .mapNotNull { changed ->
                if (prefsName in changed || FieldKeys.GLOBAL_PREFS in changed) {
                    readTemplateDetailInternal(id)
                } else {
                    null
                }
            }
            .flowOn(dispatchers.io)
    }

    suspend fun deleteTemplates(ids: List<String>) {
        writeTemplates(listOf(TEMPLATES_PREFS)) {
            val remaining = readTemplateIds().filter { it !in ids }
            writeTemplateIds(remaining)
            ids.forEach { context.prefs(templatePrefs(it)).edit { clear() } }
        }
    }
}

internal fun ConfigRepository.AppConfig.hasBackupData(): Boolean =
    enabled || autoReset || nativeHookEnabled || injectMode != InjectMode.IN_APP ||
        disabledFields.isNotEmpty() || fields.values.any { it.isNotBlank() }
