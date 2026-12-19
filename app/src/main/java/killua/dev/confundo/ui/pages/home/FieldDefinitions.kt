package killua.dev.confundo.ui.pages.home


object FieldKeys {
    const val ENABLED = "_enabled"
    const val AUTO_RESET = "_auto_reset"

    const val GLOBAL_PREFS = "confundo_global"

    const val NATIVE_HOOK_ENABLED = "_native_hook_enabled"

    const val INJECT_MODE = "_inject_mode"
    const val DISABLED_FIELDS = "_disabled_fields"

    const val RANDOMIZE_ACTIVATION_TIME = "_randomize_activation_time"
    const val RANDOMIZE_BOOT_TIME = "_randomize_boot_time"

    const val BLOCK_ALBUM_METADATA_USER = "_block_album_metadata_user"
    const val BLOCK_ALBUM_METADATA_SYSTEM = "_block_album_metadata_system"
    const val ALBUM_METADATA_EXCEPTIONS = "_album_metadata_exceptions"
    const val BLOCK_GRAVITY_SENSOR_USER = "_block_gravity_sensor_user"
    const val BLOCK_GRAVITY_SENSOR_SYSTEM = "_block_gravity_sensor_system"
    const val GRAVITY_SENSOR_EXCEPTIONS = "_gravity_sensor_exceptions"
    const val BLOCK_MAGNETIC_SENSOR_USER = "_block_magnetic_sensor_user"
    const val BLOCK_MAGNETIC_SENSOR_SYSTEM = "_block_magnetic_sensor_system"
    const val MAGNETIC_SENSOR_EXCEPTIONS = "_magnetic_sensor_exceptions"
    const val BLOCK_LIGHT_SENSOR_USER = "_block_light_sensor_user"
    const val BLOCK_LIGHT_SENSOR_SYSTEM = "_block_light_sensor_system"
    const val LIGHT_SENSOR_EXCEPTIONS = "_light_sensor_exceptions"
    const val BLOCK_AUDIO_STATE_USER = "_block_audio_state_user"
    const val BLOCK_AUDIO_STATE_SYSTEM = "_block_audio_state_system"
    const val AUDIO_STATE_EXCEPTIONS = "_audio_state_exceptions"
    const val BLOCK_SCREEN_CAPTURE_USER = "_block_screen_capture_user"
    const val BLOCK_SCREEN_CAPTURE_SYSTEM = "_block_screen_capture_system"
    const val SCREEN_CAPTURE_EXCEPTIONS = "_screen_capture_exceptions"

    const val DEVICE_ID = "device_id"
    const val ANDROID_ID = "android_id"
    const val DEVICE_NAME = "device_name"
    const val SERIAL = "serial"
    const val IMEI = "imei"
    const val MEID = "meid"
    const val IMSI = "imsi"
    const val OAID = "oaid"
    const val VAID = "vaid"
    const val AAID = "aaid"
    const val DRM_ID = "drm_id"
    const val DRM_SECURITY_LEVEL = "drm_security_level"

    // 运营商与网络
    const val PHONE_NUMBER = "phone_number"
    const val NETWORK_COUNTRY = "network_country"
    const val NETWORK_OPERATOR = "network_operator"
    const val NETWORK_OPERATOR_NAME = "network_operator_name"
    const val ICCID = "iccid"
    const val SIM_COUNTRY = "sim_country"
    const val WIFI_BSSID = "wifi_bssid"
    const val WIFI_SSID = "wifi_ssid"
    const val WIFI_MAC = "wifi_mac"
    const val WIFI_SCAN_RESULTS = "wifi_scan_results"
    const val CELL_INFO = "cell_info"
    const val BLUETOOTH_SCAN = "bluetooth_scan"
    const val HIDE_VPN = "hide_vpn"

    // 系统版本
    const val TIMEZONE = "timezone"
    const val ANDROID_VERSION = "android_version"
    const val SDK_INT = "sdk_int"
    const val LOCALE = "locale"
    const val MODEL = "model"
    const val DEVICE = "device"
    const val BRAND = "brand"
    const val MANUFACTURER = "manufacturer"
    const val PRODUCT = "product"
    const val HARDWARE = "hardware"
    const val FINGERPRINT = "fingerprint"
    const val INCREMENTAL = "incremental"
    const val KERNEL = "kernel"
    const val KERNEL_VERSION = "kernel_version"
    const val BUILD_FLAVOR = "build_flavor"
    const val BUILD_DESCRIPTION = "build_description"
    const val RADIO = "radio"
    const val BASEBAND = "baseband"
    const val SECURITY_PATCH = "security_patch"
    const val VENDOR_SECURITY_PATCH = "vendor_security_patch"
    const val BUILD_DATE = "build_date"
    const val BUILD_DATE_UTC = "build_date_utc"
    const val DEV_OPTIONS_ENABLED = "dev_options_enabled"
    const val ADB_ENABLED = "adb_enabled"
    const val ADB_WIFI_ENABLED = "adb_wifi_enabled"
    const val HIDE_ENV_TRACES = "hide_env_traces"

    // 硬件规格
    const val RAM = "ram"
    const val CPU_CORES = "cpu_cores"
    const val CPU_MAX_FREQ = "cpu_max_freq"
    const val SENSOR_COUNT = "sensor_count"
    const val STORAGE = "storage"
    const val STORAGE_USED_PERCENT = "storage_used_percent"
    const val MAX_REFRESH_RATE = "max_refresh_rate"
    const val INPUT_DEVICES = "input_devices"
    const val AUDIO_DEVICES = "audio_devices"
    const val CAMERA_SPEC = "camera_spec"

    // 电池
    const val BATTERY = "battery"
    const val BATTERY_STATUS = "battery_status"
    const val BATTERY_PLUGGED = "battery_plugged"
    const val BATTERY_VOLTAGE = "battery_voltage"
    const val BATTERY_TEMPERATURE = "battery_temp"
    const val BATTERY_HEALTH = "battery_health"
    const val BATTERY_LEVEL = "battery_level"
    const val BATTERY_CURRENT = "battery_current"
    const val BATTERY_TECHNOLOGY = "battery_tech"

    // 时间
    const val ACTIVATION_TIME = "activation_time"
    const val BOOT_TIME = "boot_time"
    const val IS_24H = "is_24h"

    // Google 服务
    const val GOOGLE_AD_ID = "google_ad_id"
    const val GMS_VERSION = "gms_version"
    const val PLAY_STORE_VERSION = "play_store_version"
    const val INSTALL_SOURCE = "install_source"

    // 渲染与传感器
    const val OPENGL_VERSION = "opengl_version"
    const val GL_RENDERER = "gl_renderer"
    const val GL_VENDOR = "gl_vendor"
    const val SENSOR_VENDOR = "sensor_vendor"
    const val STEP_COUNT = "step_count"
    const val BAROMETER = "barometer"

    // 无障碍
    const val ACCESSIBILITY_SERVICE_COUNT = "accessibility_service_count"
    const val ACCESSIBILITY_ENABLED = "accessibility_enabled"
    const val TALKBACK_ENABLED = "talkback_enabled"
    const val HIGH_CONTRAST_TEXT = "high_contrast_text"
    const val COLOR_INVERSION = "color_inversion"
    const val DALTONIZER_ENABLED = "daltonizer_enabled"
    const val CAPTION_ENABLED = "caption_enabled"
    const val MONO_AUDIO = "mono_audio"
    const val POWER_ENDS_CALL = "power_ends_call"

    val fieldEntries: List<Pair<String, Int>> by lazy {
        killua.dev.confundo.data.FieldCatalog.specs.map { it.key to it.labelRes }
    }
}
