package killua.dev.confundo.hooks.delegates

import android.content.pm.ApplicationInfo
import android.os.Binder
import android.os.Process
import android.os.SystemClock
import com.highcapable.yukihookapi.hook.log.YLog
import com.highcapable.yukihookapi.hook.param.PackageParam
import killua.dev.confundo.BuildConfig
import killua.dev.confundo.data.DisabledFieldsCodec
import killua.dev.confundo.data.InjectMode
import killua.dev.confundo.hooks.readEffectiveFields
import killua.dev.confundo.ui.pages.home.FieldKeys
import java.util.concurrent.ConcurrentHashMap

internal object SystemCaller {

    private const val POLICY_TTL_MS = 1_000L
    private const val SYSTEM_APP_MASK =
        ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP

    /** 系统存储/媒体框架进程本身作为底层转发提供方，不视作受限目标应用。 */
    val SYSTEM_STORAGE_PACKAGES = setOf(
        "com.android.providers.media.module",
        "com.google.android.providers.media.module",
        "com.android.providers.media",
        "com.android.externalstorage",
        "com.android.providers.downloads",
        "com.android.providers.downloads.ui",
        "com.android.documentsui",
        "com.google.android.documentsui",
        "com.android.mtp",
    )

    /** 截屏与录屏系统组件豁免，避免开启系统应用拦截后破坏系统自身截屏/录屏 UI 与存储。 */
    val SYSTEM_CAPTURE_EXEMPT_PACKAGES = SYSTEM_STORAGE_PACKAGES + setOf(
        "com.android.systemui",
    )

    data class SensorValueOverrides(
        val stepCount: Long?,
        val barometerHpa: Float?,
    ) {
        val hasAny: Boolean get() = stepCount != null || barometerHpa != null
    }

    private data class PrivacySnapshot(
        val timestampMs: Long,
        val blockAlbumUser: Boolean,
        val blockAlbumSystem: Boolean,
        val albumMetadataExceptions: Set<String>,
        val blockGravityUser: Boolean,
        val blockGravitySystem: Boolean,
        val gravitySensorExceptions: Set<String>,
        val blockMagneticUser: Boolean,
        val blockMagneticSystem: Boolean,
        val magneticSensorExceptions: Set<String>,
        val blockLightUser: Boolean,
        val blockLightSystem: Boolean,
        val lightSensorExceptions: Set<String>,
        val blockAudioStateUser: Boolean,
        val blockAudioStateSystem: Boolean,
        val audioStateExceptions: Set<String>,
        val blockScreenCaptureUser: Boolean,
        val blockScreenCaptureSystem: Boolean,
        val screenCaptureExceptions: Set<String>,
    )

    @Volatile
    private var cachedPrivacy: PrivacySnapshot? = null

    private val uidPackages = ConcurrentHashMap<Int, Array<String>>()
    private val systemPkgCache = ConcurrentHashMap<String, Boolean>()

    fun resolvePackagesForUid(uid: Int): Array<String> {
        if (uid % 100_000 < 10_000) return emptyArray()
        return uidPackages[uid] ?: packagesForUid(uid).also {
            if (it.isNotEmpty()) uidPackages[uid] = it
        }
    }

    private fun PackageParam.privacySnapshot(): PrivacySnapshot {
        val now = SystemClock.uptimeMillis()
        val cur = cachedPrivacy
        if (cur != null && now - cur.timestampMs < POLICY_TTL_MS) return cur

        val global = prefs(FieldKeys.GLOBAL_PREFS)
        val blockAlbumUser = runCatching {
            global.getBoolean(FieldKeys.BLOCK_ALBUM_METADATA_USER, false)
        }.getOrDefault(false)
        val blockAlbumSystem = runCatching {
            global.getBoolean(FieldKeys.BLOCK_ALBUM_METADATA_SYSTEM, false)
        }.getOrDefault(false)
        val albumEx = DisabledFieldsCodec.decode(
            runCatching { global.getString(FieldKeys.ALBUM_METADATA_EXCEPTIONS, "") }.getOrDefault("")
        )
        val blockGravityUser = runCatching {
            global.getBoolean(FieldKeys.BLOCK_GRAVITY_SENSOR_USER, false)
        }.getOrDefault(false)
        val blockGravitySystem = runCatching {
            global.getBoolean(FieldKeys.BLOCK_GRAVITY_SENSOR_SYSTEM, false)
        }.getOrDefault(false)
        val gravityEx = DisabledFieldsCodec.decode(
            runCatching { global.getString(FieldKeys.GRAVITY_SENSOR_EXCEPTIONS, "") }.getOrDefault("")
        )
        val blockMagneticUser = runCatching {
            global.getBoolean(FieldKeys.BLOCK_MAGNETIC_SENSOR_USER, false)
        }.getOrDefault(false)
        val blockMagneticSystem = runCatching {
            global.getBoolean(FieldKeys.BLOCK_MAGNETIC_SENSOR_SYSTEM, false)
        }.getOrDefault(false)
        val magneticEx = DisabledFieldsCodec.decode(
            runCatching { global.getString(FieldKeys.MAGNETIC_SENSOR_EXCEPTIONS, "") }.getOrDefault("")
        )
        val blockLightUser = runCatching {
            global.getBoolean(FieldKeys.BLOCK_LIGHT_SENSOR_USER, false)
        }.getOrDefault(false)
        val blockLightSystem = runCatching {
            global.getBoolean(FieldKeys.BLOCK_LIGHT_SENSOR_SYSTEM, false)
        }.getOrDefault(false)
        val lightEx = DisabledFieldsCodec.decode(
            runCatching { global.getString(FieldKeys.LIGHT_SENSOR_EXCEPTIONS, "") }.getOrDefault("")
        )
        val blockAudioUser = runCatching {
            global.getBoolean(FieldKeys.BLOCK_AUDIO_STATE_USER, false)
        }.getOrDefault(false)
        val blockAudioSystem = runCatching {
            global.getBoolean(FieldKeys.BLOCK_AUDIO_STATE_SYSTEM, false)
        }.getOrDefault(false)
        val audioEx = DisabledFieldsCodec.decode(
            runCatching { global.getString(FieldKeys.AUDIO_STATE_EXCEPTIONS, "") }.getOrDefault("")
        )
        val blockScreenCaptureUser = runCatching {
            global.getBoolean(FieldKeys.BLOCK_SCREEN_CAPTURE_USER, false)
        }.getOrDefault(false)
        val blockScreenCaptureSystem = runCatching {
            global.getBoolean(FieldKeys.BLOCK_SCREEN_CAPTURE_SYSTEM, false)
        }.getOrDefault(false)
        val screenCaptureEx = DisabledFieldsCodec.decode(
            runCatching { global.getString(FieldKeys.SCREEN_CAPTURE_EXCEPTIONS, "") }.getOrDefault("")
        )
        return PrivacySnapshot(
            timestampMs = now,
            blockAlbumUser = blockAlbumUser,
            blockAlbumSystem = blockAlbumSystem,
            albumMetadataExceptions = albumEx,
            blockGravityUser = blockGravityUser,
            blockGravitySystem = blockGravitySystem,
            gravitySensorExceptions = gravityEx,
            blockMagneticUser = blockMagneticUser,
            blockMagneticSystem = blockMagneticSystem,
            magneticSensorExceptions = magneticEx,
            blockLightUser = blockLightUser,
            blockLightSystem = blockLightSystem,
            lightSensorExceptions = lightEx,
            blockAudioStateUser = blockAudioUser,
            blockAudioStateSystem = blockAudioSystem,
            audioStateExceptions = audioEx,
            blockScreenCaptureUser = blockScreenCaptureUser,
            blockScreenCaptureSystem = blockScreenCaptureSystem,
            screenCaptureExceptions = screenCaptureEx,
        ).also { cachedPrivacy = it }
    }

    private fun PackageParam.isSystemPackage(pkg: String, userId: Int): Boolean {
        val cacheKey = "$userId:$pkg"
        systemPkgCache[cacheKey]?.let { return it }

        val resolved: Boolean? = runCatching {
            if (pkg == packageName) {
                (appInfo.flags and SYSTEM_APP_MASK) != 0
            } else {
                val info = appContext?.packageManager?.getApplicationInfo(pkg, 0)
                    ?: resolveAppInfoViaBinder(pkg, userId)
                info != null && (info.flags and SYSTEM_APP_MASK) != 0
            }
        }.getOrNull()

        if (resolved != null) {
            systemPkgCache[cacheKey] = resolved
            return resolved
        }
        return false
    }

    private fun resolveAppInfoViaBinder(pkg: String, userId: Int): ApplicationInfo? = runCatching {
        val pm = Class.forName("android.app.AppGlobals")
            .getDeclaredMethod("getPackageManager")
            .invoke(null) ?: return null
        val method = pm.javaClass.methods.firstOrNull {
            it.name == "getApplicationInfo" && it.parameterCount == 3
        } ?: return null
        val flagsArg: Any = if (method.parameterTypes[1] == Long::class.javaPrimitiveType) 0L else 0
        method.invoke(pm, pkg, flagsArg, userId) as? ApplicationInfo
    }.getOrNull()

    fun PackageParam.isAlbumMetadataBlockedForUid(uid: Int): Boolean {
        if (uid % 100_000 < 10_000) return false
        val snap = privacySnapshot()
        if (!snap.blockAlbumUser && !snap.blockAlbumSystem) return false
        val pkgs = resolvePackagesForUid(uid)
        if (pkgs.isEmpty()) return false
        if (pkgs.any {
                it == BuildConfig.APPLICATION_ID ||
                    it in SYSTEM_STORAGE_PACKAGES ||
                    it in snap.albumMetadataExceptions
            }
        ) {
            return false
        }
        val userId = uid / 100_000
        val isSystem = pkgs.any { isSystemPackage(it, userId) }
        return if (isSystem) snap.blockAlbumSystem else snap.blockAlbumUser
    }

    fun PackageParam.isAlbumMetadataBlockedForPkg(pkg: String): Boolean {
        if (pkg.isBlank() || pkg == BuildConfig.APPLICATION_ID || pkg in SYSTEM_STORAGE_PACKAGES) {
            return false
        }
        val snap = privacySnapshot()
        if (!snap.blockAlbumUser && !snap.blockAlbumSystem) return false
        if (pkg in snap.albumMetadataExceptions) return false
        val isSystem = isSystemPackage(pkg, Process.myUid() / 100_000)
        return if (isSystem) snap.blockAlbumSystem else snap.blockAlbumUser
    }

    fun PackageParam.isGravityBlockedForUid(uid: Int): Boolean {
        if (uid % 100_000 < 10_000) return false
        val snap = privacySnapshot()
        if (!snap.blockGravityUser && !snap.blockGravitySystem) return false
        val pkgs = resolvePackagesForUid(uid)
        if (pkgs.isEmpty()) return false
        if (pkgs.any { it == BuildConfig.APPLICATION_ID || it in snap.gravitySensorExceptions }) {
            return false
        }
        val userId = uid / 100_000
        val isSystem = pkgs.any { isSystemPackage(it, userId) }
        return if (isSystem) snap.blockGravitySystem else snap.blockGravityUser
    }

    fun PackageParam.isGravityBlockedForPkg(pkg: String): Boolean {
        if (pkg.isBlank() || pkg == BuildConfig.APPLICATION_ID) return false
        val snap = privacySnapshot()
        if (!snap.blockGravityUser && !snap.blockGravitySystem) return false
        if (pkg in snap.gravitySensorExceptions) return false
        val isSystem = isSystemPackage(pkg, Process.myUid() / 100_000)
        return if (isSystem) snap.blockGravitySystem else snap.blockGravityUser
    }

    fun PackageParam.isMagneticBlockedForUid(uid: Int): Boolean {
        if (uid % 100_000 < 10_000) return false
        val snap = privacySnapshot()
        if (!snap.blockMagneticUser && !snap.blockMagneticSystem) return false
        val pkgs = resolvePackagesForUid(uid)
        if (pkgs.isEmpty()) return false
        if (pkgs.any { it == BuildConfig.APPLICATION_ID || it in snap.magneticSensorExceptions }) {
            return false
        }
        val userId = uid / 100_000
        val isSystem = pkgs.any { isSystemPackage(it, userId) }
        return if (isSystem) snap.blockMagneticSystem else snap.blockMagneticUser
    }

    fun PackageParam.isMagneticBlockedForPkg(pkg: String): Boolean {
        if (pkg.isBlank() || pkg == BuildConfig.APPLICATION_ID) return false
        val snap = privacySnapshot()
        if (!snap.blockMagneticUser && !snap.blockMagneticSystem) return false
        if (pkg in snap.magneticSensorExceptions) return false
        val isSystem = isSystemPackage(pkg, Process.myUid() / 100_000)
        return if (isSystem) snap.blockMagneticSystem else snap.blockMagneticUser
    }

    fun PackageParam.isLightBlockedForUid(uid: Int): Boolean {
        if (uid % 100_000 < 10_000) return false
        val snap = privacySnapshot()
        if (!snap.blockLightUser && !snap.blockLightSystem) return false
        val pkgs = resolvePackagesForUid(uid)
        if (pkgs.isEmpty()) return false
        if (pkgs.any { it == BuildConfig.APPLICATION_ID || it in snap.lightSensorExceptions }) {
            return false
        }
        val userId = uid / 100_000
        val isSystem = pkgs.any { isSystemPackage(it, userId) }
        return if (isSystem) snap.blockLightSystem else snap.blockLightUser
    }

    fun PackageParam.isLightBlockedForPkg(pkg: String): Boolean {
        if (pkg.isBlank() || pkg == BuildConfig.APPLICATION_ID) return false
        val snap = privacySnapshot()
        if (!snap.blockLightUser && !snap.blockLightSystem) return false
        if (pkg in snap.lightSensorExceptions) return false
        val isSystem = isSystemPackage(pkg, Process.myUid() / 100_000)
        return if (isSystem) snap.blockLightSystem else snap.blockLightUser
    }

    fun PackageParam.isAudioStateBlockedForUid(uid: Int): Boolean {
        if (uid % 100_000 < 10_000) return false
        val snap = privacySnapshot()
        if (!snap.blockAudioStateUser && !snap.blockAudioStateSystem) return false
        val pkgs = resolvePackagesForUid(uid)
        if (pkgs.isEmpty()) return false
        if (pkgs.any { it == BuildConfig.APPLICATION_ID || it in snap.audioStateExceptions }) {
            return false
        }
        val userId = uid / 100_000
        val isSystem = pkgs.any { isSystemPackage(it, userId) }
        return if (isSystem) snap.blockAudioStateSystem else snap.blockAudioStateUser
    }

    fun PackageParam.isAudioStateBlockedForPkg(pkg: String): Boolean {
        if (pkg.isBlank() || pkg == BuildConfig.APPLICATION_ID) return false
        val snap = privacySnapshot()
        if (!snap.blockAudioStateUser && !snap.blockAudioStateSystem) return false
        if (pkg in snap.audioStateExceptions) return false
        val isSystem = isSystemPackage(pkg, Process.myUid() / 100_000)
        return if (isSystem) snap.blockAudioStateSystem else snap.blockAudioStateUser
    }

    fun PackageParam.isScreenCaptureBlockedForUid(uid: Int): Boolean {
        if (uid % 100_000 < 10_000) return false
        val snap = privacySnapshot()
        if (!snap.blockScreenCaptureUser && !snap.blockScreenCaptureSystem) return false
        val pkgs = resolvePackagesForUid(uid)
        if (pkgs.isEmpty()) return false
        if (pkgs.any {
                it == BuildConfig.APPLICATION_ID ||
                    it in SYSTEM_CAPTURE_EXEMPT_PACKAGES ||
                    it in snap.screenCaptureExceptions
            }
        ) {
            return false
        }
        val userId = uid / 100_000
        val isSystem = pkgs.any { isSystemPackage(it, userId) }
        return if (isSystem) snap.blockScreenCaptureSystem else snap.blockScreenCaptureUser
    }

    fun PackageParam.isScreenCaptureBlockedForPkg(
        pkg: String,
        userId: Int = Process.myUid() / 100_000,
    ): Boolean {
        if (pkg.isBlank() || pkg == BuildConfig.APPLICATION_ID || pkg in SYSTEM_CAPTURE_EXEMPT_PACKAGES) {
            return false
        }
        val snap = privacySnapshot()
        if (!snap.blockScreenCaptureUser && !snap.blockScreenCaptureSystem) return false
        if (pkg in snap.screenCaptureExceptions) return false
        val isSystem = isSystemPackage(pkg, userId)
        return if (isSystem) snap.blockScreenCaptureSystem else snap.blockScreenCaptureUser
    }

    fun PackageParam.hasAnyScreenCaptureBlockEnabled(): Boolean {
        val snap = privacySnapshot()
        return snap.blockScreenCaptureUser || snap.blockScreenCaptureSystem
    }

    fun PackageParam.callerSensorOverridesForUid(uid: Int): SensorValueOverrides? {
        if (uid % 100_000 < 10_000) return null
        val packages = resolvePackagesForUid(uid)
        for (pkg in packages) {
            sensorOverridesForPkg(pkg)?.let { return it }
        }
        return null
    }

    fun PackageParam.sensorOverridesForPkg(pkg: String): SensorValueOverrides? {
        if (pkg.isBlank() || pkg == BuildConfig.APPLICATION_ID) return null
        val p = prefs(pkg)
        if (!runCatching { p.getBoolean(FieldKeys.ENABLED, false) }.getOrDefault(false)) return null
        val disabled = DisabledFieldsCodec.decode(
            runCatching { p.getString(FieldKeys.DISABLED_FIELDS, "") }.getOrDefault("")
        )
        val stepCount = if (FieldKeys.STEP_COUNT !in disabled) {
            parseStepCount(runCatching { p.getString(FieldKeys.STEP_COUNT, "") }.getOrDefault(""))
        } else null
        val barometer = if (FieldKeys.BAROMETER !in disabled) {
            parseBarometer(runCatching { p.getString(FieldKeys.BAROMETER, "") }.getOrDefault(""))
        } else null
        return SensorValueOverrides(stepCount, barometer).takeIf { it.hasAny }
    }

    internal fun parseStepCount(raw: String?): Long? {
        val token = raw?.trim()?.takeIf { it.isNotEmpty() }?.substringBefore(' ') ?: return null
        return (token.toLongOrNull() ?: token.toDoubleOrNull()?.toLong())?.coerceAtLeast(0L)
    }

    internal fun parseBarometer(raw: String?): Float? {
        val token = raw?.trim()?.takeIf { it.isNotEmpty() }
            ?.removeSuffix("hPa")?.trim()?.substringBefore(' ')
            ?: return null
        return token.toFloatOrNull()?.takeIf { it.isFinite() && it > 0f }
    }

    fun PackageParam.callerFields(): Map<String, String>? {
        val uid = Binder.getCallingUid()
        if (uid < 10_000) return null

        val packages = uidPackages[uid] ?: packagesForUid(uid).also {
            if (it.isNotEmpty()) uidPackages[uid] = it
        }
        for (pkg in packages) {
            val p = prefs(pkg)
            val enabled = runCatching { p.getBoolean(FieldKeys.ENABLED, false) }.getOrDefault(false)
            val mode = InjectMode.fromStorage(
                runCatching { p.getString(FieldKeys.INJECT_MODE, "") }.getOrDefault("")
            )
            if (!enabled || mode != InjectMode.SYSTEM_SERVER) continue

            return readEffectiveFields(pkg)
        }
        return null
    }

    /** 仅读取调用方 App 的 device_name。 */
    fun PackageParam.callerDeviceName(): String? {
        val uid = Binder.getCallingUid()
        if (uid < 10_000) return null

        val packages = uidPackages[uid] ?: packagesForUid(uid).also {
            if (it.isNotEmpty()) uidPackages[uid] = it
        }
        for (pkg in packages) {
            val p = prefs(pkg)
            if (!runCatching { p.getBoolean(FieldKeys.ENABLED, false) }.getOrDefault(false)) continue
            val disabled = DisabledFieldsCodec.decode(
                runCatching { p.getString(FieldKeys.DISABLED_FIELDS, "") }.getOrDefault("")
            )
            if (FieldKeys.DEVICE_NAME in disabled) continue
            val name = runCatching { p.getString(FieldKeys.DEVICE_NAME, "") }.getOrDefault("")
            if (name.isNotBlank()) return name
        }
        return null
    }

    private fun packagesForUid(uid: Int): Array<String> = runCatching<Array<String>> {
        val appGlobals = Class.forName("android.app.AppGlobals")
        val pm = appGlobals.getDeclaredMethod("getPackageManager").invoke(null)
        val resolved = pm.javaClass.methods.first {
            it.name == "getPackagesForUid" && it.parameterTypes.contentEquals(arrayOf(Int::class.javaPrimitiveType))
        }.invoke(pm, uid) as? Array<*>
        resolved?.mapNotNull { it as? String }?.toTypedArray() ?: emptyArray<String>()
    }.getOrElse {
        YLog.warn("Cannot resolve packages for uid=$uid: ${it.message}")
        emptyArray<String>()
    }
}
