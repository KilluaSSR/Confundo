package killua.dev.confundo.data

import killua.dev.arsenal.data.settings.boolSetting
import killua.dev.arsenal.data.settings.enumSetting
import killua.dev.arsenal.data.settings.intSetting
import killua.dev.arsenal.data.settings.longSetting
import killua.dev.confundo.ui.pages.home.FieldKeys

enum class PrivacyFeature(val id: String, val exceptionsSpKey: String) {
    ALBUM_METADATA("album_metadata", FieldKeys.ALBUM_METADATA_EXCEPTIONS),
    GRAVITY_SENSOR("gravity_sensor", FieldKeys.GRAVITY_SENSOR_EXCEPTIONS),
    MAGNETIC_SENSOR("magnetic_sensor", FieldKeys.MAGNETIC_SENSOR_EXCEPTIONS),
    LIGHT_SENSOR("light_sensor", FieldKeys.LIGHT_SENSOR_EXCEPTIONS),
    AUDIO_STATE("audio_state", FieldKeys.AUDIO_STATE_EXCEPTIONS),
    SCREEN_CAPTURE("screen_capture", FieldKeys.SCREEN_CAPTURE_EXCEPTIONS);

    companion object {
        fun fromId(id: String?): PrivacyFeature =
            entries.firstOrNull { it.id == id } ?: ALBUM_METADATA
    }
}

enum class DarkMode {
    System, Light, Dark;

    fun toBackupInt(): Int = when (this) {
        System -> 0
        Light -> 1
        Dark -> 2
    }

    companion object {
        fun fromBackupInt(value: Int): DarkMode = when (value) {
            1 -> Light
            2 -> Dark
            else -> System
        }
    }
}

object ConfundoSettings {

    val spoofNewApps = boolSetting("spoof_new_apps", false)
    val autoRefreshEnabled = boolSetting("auto_refresh_enabled", false)
    val refreshIntervalDays = intSetting("auto_refresh_interval_days", DEFAULT_INTERVAL_DAYS)
    val lastRunMillis = longSetting("auto_refresh_last_run", 0L)

    val randomizeActivationTime = boolSetting("randomize_activation_time", false)
    val randomizeBootTime = boolSetting("randomize_boot_time", false)

    val nativeHookEnabled = boolSetting("native_hook_enabled", false)

    val blockAlbumMetadataUser = boolSetting("block_album_metadata_user", false)
    val blockAlbumMetadataSystem = boolSetting("block_album_metadata_system", false)
    val blockGravitySensorUser = boolSetting("block_gravity_sensor_user", false)
    val blockGravitySensorSystem = boolSetting("block_gravity_sensor_system", false)
    val blockMagneticSensorUser = boolSetting("block_magnetic_sensor_user", false)
    val blockMagneticSensorSystem = boolSetting("block_magnetic_sensor_system", false)
    val blockLightSensorUser = boolSetting("block_light_sensor_user", false)
    val blockLightSensorSystem = boolSetting("block_light_sensor_system", false)
    val blockAudioStateUser = boolSetting("block_audio_state_user", false)
    val blockAudioStateSystem = boolSetting("block_audio_state_system", false)
    val blockScreenCaptureUser = boolSetting("block_screen_capture_user", false)
    val blockScreenCaptureSystem = boolSetting("block_screen_capture_system", false)

    val darkMode = enumSetting("dark_mode", DarkMode.System)
    val dynamicColor = boolSetting("dynamic_color", true)

    val legacyMigrated = boolSetting("legacy_settings_migrated_v1", false)

    const val DEFAULT_INTERVAL_DAYS = 1
    const val MIN_INTERVAL_DAYS = 1
    const val MAX_INTERVAL_DAYS = 7
}
