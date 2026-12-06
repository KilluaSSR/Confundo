package killua.dev.confundo.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import androidx.work.ExistingPeriodicWorkPolicy
import com.highcapable.yukihookapi.hook.factory.prefs
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import killua.dev.arsenal.automation.TaskScheduler
import killua.dev.arsenal.data.settings.SettingBinding
import killua.dev.arsenal.data.settings.SettingsStore
import killua.dev.arsenal.data.settings.bindSetting
import killua.dev.confundo.ui.pages.home.FieldKeys
import killua.dev.confundo.work.RefreshTask
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object SettingsBindings {

    /** Native Hook 全局开关 → SP（Hook 进程读取 confundo_global）。 */
    @Provides
    @IntoSet
    fun nativeHookBridge(configRepository: ConfigRepository): SettingBinding<*> =
        bindSetting(ConfundoSettings.nativeHookEnabled) { enabled ->
            configRepository.setNativeHookEnabled(enabled)
        }

    /** 阻止用户/系统应用读取相册 Metadata 开关 → SP（Hook 进程读取 confundo_global）。 */
    @Provides
    @IntoSet
    fun blockAlbumMetadataUserBridge(configRepository: ConfigRepository): SettingBinding<*> =
        bindSetting(ConfundoSettings.blockAlbumMetadataUser) { enabled ->
            configRepository.syncGlobalTimeSetting(FieldKeys.BLOCK_ALBUM_METADATA_USER, enabled)
        }

    @Provides
    @IntoSet
    fun blockAlbumMetadataSystemBridge(configRepository: ConfigRepository): SettingBinding<*> =
        bindSetting(ConfundoSettings.blockAlbumMetadataSystem) { enabled ->
            configRepository.syncGlobalTimeSetting(FieldKeys.BLOCK_ALBUM_METADATA_SYSTEM, enabled)
        }

    /** 阻止用户/系统应用读取重力传感器开关 → SP（Hook 进程读取 confundo_global）。 */
    @Provides
    @IntoSet
    fun blockGravitySensorUserBridge(configRepository: ConfigRepository): SettingBinding<*> =
        bindSetting(ConfundoSettings.blockGravitySensorUser) { enabled ->
            configRepository.syncGlobalTimeSetting(FieldKeys.BLOCK_GRAVITY_SENSOR_USER, enabled)
        }

    @Provides
    @IntoSet
    fun blockGravitySensorSystemBridge(configRepository: ConfigRepository): SettingBinding<*> =
        bindSetting(ConfundoSettings.blockGravitySensorSystem) { enabled ->
            configRepository.syncGlobalTimeSetting(FieldKeys.BLOCK_GRAVITY_SENSOR_SYSTEM, enabled)
        }

    /** 阻止用户/系统应用读取地磁传感器开关 → SP（Hook 进程读取 confundo_global）。 */
    @Provides
    @IntoSet
    fun blockMagneticSensorUserBridge(configRepository: ConfigRepository): SettingBinding<*> =
        bindSetting(ConfundoSettings.blockMagneticSensorUser) { enabled ->
            configRepository.syncGlobalTimeSetting(FieldKeys.BLOCK_MAGNETIC_SENSOR_USER, enabled)
        }

    @Provides
    @IntoSet
    fun blockMagneticSensorSystemBridge(configRepository: ConfigRepository): SettingBinding<*> =
        bindSetting(ConfundoSettings.blockMagneticSensorSystem) { enabled ->
            configRepository.syncGlobalTimeSetting(FieldKeys.BLOCK_MAGNETIC_SENSOR_SYSTEM, enabled)
        }

    @Provides
    @IntoSet
    fun blockLightSensorUserBridge(configRepository: ConfigRepository): SettingBinding<*> =
        bindSetting(ConfundoSettings.blockLightSensorUser) { enabled ->
            configRepository.syncGlobalTimeSetting(FieldKeys.BLOCK_LIGHT_SENSOR_USER, enabled)
        }

    @Provides
    @IntoSet
    fun blockLightSensorSystemBridge(configRepository: ConfigRepository): SettingBinding<*> =
        bindSetting(ConfundoSettings.blockLightSensorSystem) { enabled ->
            configRepository.syncGlobalTimeSetting(FieldKeys.BLOCK_LIGHT_SENSOR_SYSTEM, enabled)
        }

    @Provides
    @IntoSet
    fun blockAudioStateUserBridge(configRepository: ConfigRepository): SettingBinding<*> =
        bindSetting(ConfundoSettings.blockAudioStateUser) { enabled ->
            configRepository.syncGlobalTimeSetting(FieldKeys.BLOCK_AUDIO_STATE_USER, enabled)
        }

    @Provides
    @IntoSet
    fun blockAudioStateSystemBridge(configRepository: ConfigRepository): SettingBinding<*> =
        bindSetting(ConfundoSettings.blockAudioStateSystem) { enabled ->
            configRepository.syncGlobalTimeSetting(FieldKeys.BLOCK_AUDIO_STATE_SYSTEM, enabled)
        }

    /** 开机激活时间开关 → SP（关闭时全应用该字段强制 Disabled，Hook 进程与 UI 同步生效）。 */
    @Provides
    @IntoSet
    fun randomizeActivationTimeBridge(configRepository: ConfigRepository): SettingBinding<*> =
        bindSetting(ConfundoSettings.randomizeActivationTime) { enabled ->
            configRepository.syncGlobalTimeSetting(FieldKeys.RANDOMIZE_ACTIVATION_TIME, enabled)
        }

    /** 开机时间开关 → SP（关闭时全应用该字段强制 Disabled，Hook 进程与 UI 同步生效）。 */
    @Provides
    @IntoSet
    fun randomizeBootTimeBridge(configRepository: ConfigRepository): SettingBinding<*> =
        bindSetting(ConfundoSettings.randomizeBootTime) { enabled ->
            configRepository.syncGlobalTimeSetting(FieldKeys.RANDOMIZE_BOOT_TIME, enabled)
        }

    /** 自动重置开关 → 调度/取消周期任务（启动时也会应用一次当前值）。 */
    @Provides
    @IntoSet
    fun autoRefreshScheduler(
        store: SettingsStore,
        taskScheduler: TaskScheduler,
    ): SettingBinding<*> = bindSetting(ConfundoSettings.autoRefreshEnabled) { enabled ->
        if (enabled) {
            scheduleRefresh(taskScheduler, store.get(ConfundoSettings.refreshIntervalDays))
        } else {
            taskScheduler.cancelUnique(RefreshTask.UNIQUE_NAME)
        }
    }

    /** 重置周期变化 → 若已开启则按新周期重调度。 */
    @Provides
    @IntoSet
    fun refreshIntervalScheduler(
        store: SettingsStore,
        taskScheduler: TaskScheduler,
    ): SettingBinding<*> = bindSetting(ConfundoSettings.refreshIntervalDays) { days ->
        if (store.get(ConfundoSettings.autoRefreshEnabled)) {
            scheduleRefresh(taskScheduler, days)
        }
    }

    private fun scheduleRefresh(taskScheduler: TaskScheduler, intervalDays: Int) {
        taskScheduler.enqueuePeriodic(
            taskName = RefreshTask.NAME,
            uniqueName = RefreshTask.UNIQUE_NAME,
            repeatIntervalMs = TimeUnit.DAYS.toMillis(
                intervalDays.coerceIn(
                    ConfundoSettings.MIN_INTERVAL_DAYS,
                    ConfundoSettings.MAX_INTERVAL_DAYS,
                ).toLong(),
            ),
            existingPolicy = ExistingPeriodicWorkPolicy.UPDATE,
        )
    }
}

private val Context.legacySettingsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "app_settings",
)

@Singleton
class SettingsMigrator @Inject constructor(
    private val store: SettingsStore,
    private val configRepository: ConfigRepository,
    @param:ApplicationContext private val context: Context,
) {
    private object LegacyKeys {
        val AUTO_REFRESH = booleanPreferencesKey("auto_refresh_enabled")
        val INTERVAL_DAYS = intPreferencesKey("auto_refresh_interval_days")
        val LAST_RUN = longPreferencesKey("auto_refresh_last_run")
        val DARK_MODE = intPreferencesKey("dark_mode")
        val DYNAMIC_COLOR = booleanPreferencesKey("dynamic_color")
        val RANDOMIZE_ACTIVATION_TIME = booleanPreferencesKey("randomize_activation_time")
        val RANDOMIZE_BOOT_TIME = booleanPreferencesKey("randomize_boot_time")
    }

    suspend fun migrateIfNeeded() {
        if (store.get(ConfundoSettings.legacyMigrated)) return

        val legacy = context.legacySettingsDataStore.data.first()
        store.set(
            ConfundoSettings.autoRefreshEnabled,
            legacy[LegacyKeys.AUTO_REFRESH] ?: false,
        )
        store.set(
            ConfundoSettings.refreshIntervalDays,
            (legacy[LegacyKeys.INTERVAL_DAYS] ?: ConfundoSettings.DEFAULT_INTERVAL_DAYS)
                .coerceIn(ConfundoSettings.MIN_INTERVAL_DAYS, ConfundoSettings.MAX_INTERVAL_DAYS),
        )
        store.set(ConfundoSettings.lastRunMillis, legacy[LegacyKeys.LAST_RUN] ?: 0L)
        store.set(
            ConfundoSettings.darkMode,
            when (legacy[LegacyKeys.DARK_MODE] ?: 0) {
                1 -> DarkMode.Light
                2 -> DarkMode.Dark
                else -> DarkMode.System
            },
        )
        store.set(ConfundoSettings.dynamicColor, legacy[LegacyKeys.DYNAMIC_COLOR] ?: true)
        store.set(
            ConfundoSettings.randomizeActivationTime,
            legacy[LegacyKeys.RANDOMIZE_ACTIVATION_TIME] ?: false,
        )
        store.set(
            ConfundoSettings.randomizeBootTime,
            legacy[LegacyKeys.RANDOMIZE_BOOT_TIME] ?: false,
        )
        store.set(ConfundoSettings.nativeHookEnabled, configRepository.isNativeHookEnabled())
        store.set(ConfundoSettings.legacyMigrated, true)
    }
}
