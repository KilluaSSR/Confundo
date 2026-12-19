package killua.dev.confundo.hooks.delegates

import android.content.pm.PackageInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import android.net.Uri
import android.net.wifi.WifiInfo
import android.os.Bundle
import android.os.Parcel
import android.view.InputDevice
import com.highcapable.yukihookapi.hook.log.YLog
import com.highcapable.yukihookapi.hook.param.PackageParam
import killua.dev.confundo.hooks.HookDelegate
import killua.dev.confundo.hooks.spoof
import killua.dev.confundo.ui.pages.home.FieldKeys
import java.util.concurrent.ConcurrentHashMap

/**
 * Hooks Binder endpoints that execute inside system_server. Unlike an in-app
 * hook, every replacement must be selected from Binder.getCallingUid().
 *
 * Connectivity and Wi-Fi services live in APEX jars on newer releases and are
 * defined by a child classloader, so their implementation classes are taken
 * from the registered binder instead of being resolved by name.
 */
object SystemServerHooks : HookDelegate {

    private const val SERVICE_CONNECTIVITY = "connectivity"
    private const val SERVICE_WIFI = "wifi"
    private const val SERVICE_BLUETOOTH = "bluetooth_manager"
    private const val SERVICE_INPUT = "input"
    private const val SERVICE_AUDIO = "audio"
    private const val SERVICE_USB = "usb"
    private const val REDACTED_MAC = "02:00:00:00:00:00"
    private const val UNKNOWN_SSID = "<unknown ssid>"

    private const val SETTINGS_PROVIDER = "com.android.providers.settings.SettingsProvider"
    private const val DEVICE_NAME_SETTING = "device_name"

    private val pendingServices = ConcurrentHashMap<String, (Class<*>) -> Unit>()
    private val hookedServices: MutableSet<String> = ConcurrentHashMap.newKeySet()

    @Volatile
    private var settingsProviderHooked = false

    @Volatile
    private var settingsQueryHooked = false

    override fun PackageParam.apply(fields: Map<String, String>) {
        hookPackageInfo()
        hookAndroidId()
        with(GravityPrivacyHooks) { applySystem() }
        with(AlbumMetadataHooks) { applySystem() }
        with(ScreenCapturePrivacyHooks) { applySystem() }
        val param = this
        whenServiceReady(SERVICE_CONNECTIVITY) { clazz -> with(param) { hookConnectivity(clazz) } }
        whenServiceReady(SERVICE_WIFI) { clazz -> with(param) { hookWifi(clazz) } }
        whenServiceReady(SERVICE_BLUETOOTH) { clazz -> with(param) { hookBluetooth(clazz) } }
        whenServiceReady(SERVICE_INPUT) { clazz -> with(param) { hookInput(clazz) } }
        whenServiceReady(SERVICE_AUDIO) { clazz -> with(param) { hookAudio(clazz) } }
        whenServiceReady(SERVICE_USB) { clazz -> with(param) { hookUsb(clazz) } }
    }

    private fun PackageParam.configuredCaller(): Map<String, String>? =
        with(SystemCaller) { this@configuredCaller.callerFields() }

    private fun PackageParam.hookAndroidId() {
        val param = this
        "android.content.ContentProvider".toClassOrNull()?.hook {
            runCatching {
                injectMember {
                    method { name = "attachInfo" }.all()
                    afterHook {
                        val provider = instanceOrNull ?: return@afterHook
                        if (provider.javaClass.name != SETTINGS_PROVIDER) return@afterHook
                        with(param) {
                            hookSettingsProviderCall(provider.javaClass)
                            hookSettingsProviderQuery(provider.javaClass)
                        }
                    }
                }
            }
        }

        // attachInfo 可能早于模块加载；直接解析已加载的 SettingsProvider 作为兜底。
        runCatching {
            SETTINGS_PROVIDER.toClassOrNull()?.let { clazz ->
                with(param) {
                    hookSettingsProviderCall(clazz)
                    hookSettingsProviderQuery(clazz)
                }
            }
        }
    }

    private fun PackageParam.hookSettingsProviderCall(clazz: Class<*>) {
        if (settingsProviderHooked) return
        settingsProviderHooked = true
        clazz.hook {
            runCatching {
                injectMember {
                    method { name = "call" }.all()
                    afterHook {
                        val methodArg = args.firstOrNull() as? String ?: return@afterHook
                        if (!methodArg.startsWith("GET_")) return@afterHook
                        val settingName = args.getOrNull(1) as? String ?: return@afterHook
                        val value = resolveCallerSetting(settingName) ?: return@afterHook
                        val bundle = (result as? Bundle) ?: Bundle().also { result = it }
                        bundle.putString("value", value)
                    }
                }
            }
        }
    }

    private fun PackageParam.hookSettingsProviderQuery(clazz: Class<*>) {
        if (settingsQueryHooked) return
        settingsQueryHooked = true
        clazz.hook {
            runCatching {
                injectMember {
                    method { name = "query" }.all()
                    afterHook {
                        val settingName = args.extractQueriedSettingName() ?: return@afterHook
                        val value = resolveCallerSetting(settingName) ?: return@afterHook
                        val cursor = result as? Cursor
                        if (cursor != null) {
                            patchSettingsCursor(cursor, settingName, value)?.let { result = it }
                        } else {
                            result = MatrixCursor(arrayOf("_id", "name", "value"), 1).apply {
                                addRow(arrayOf<Any?>(0, settingName, value))
                            }
                        }
                    }
                }
            }
        }
    }

    private fun PackageParam.resolveCallerSetting(settingName: String): String? {
        if (settingName == DEVICE_NAME_SETTING) {
            with(SystemCaller) { callerDeviceName() }?.let { return it }
        }
        val fields = configuredCaller() ?: return null
        return SettingsHooks.resolveAnySettingString(settingName, fields)
    }

    private fun Array<Any?>.extractQueriedSettingName(): String? {
        for (arg in this) {
            when (arg) {
                is Uri -> {
                    val segs = arg.pathSegments
                    if (segs != null && segs.size >= 2) return segs.last()
                }
                is Array<*> -> {
                    val first = arg.firstOrNull() as? String
                    if (!first.isNullOrBlank()) return first
                }
            }
        }
        return null
    }

    private fun patchSettingsCursor(cursor: Cursor, settingName: String, value: String): Cursor? {
        val columns = cursor.columnNames
        val valueIndex = columns.indexOf("value")
        if (valueIndex < 0) return null
        val nameIndex = columns.indexOf("name")
        val patched = MatrixCursor(columns, cursor.count.coerceAtLeast(1))
        var wroteAny = false
        cursor.moveToPosition(-1)
        while (cursor.moveToNext()) {
            wroteAny = true
            val row = arrayOfNulls<Any?>(columns.size)
            for (index in columns.indices) {
                row[index] = when (cursor.getType(index)) {
                    Cursor.FIELD_TYPE_NULL -> null
                    Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(index)
                    Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(index)
                    Cursor.FIELD_TYPE_BLOB -> cursor.getBlob(index)
                    else -> cursor.getString(index)
                }
            }
            row[valueIndex] = value
            patched.addRow(row)
        }
        if (!wroteAny) {
            val row = arrayOfNulls<Any?>(columns.size)
            if (nameIndex >= 0) row[nameIndex] = settingName
            row[valueIndex] = value
            patched.addRow(row)
        }
        runCatching { cursor.close() }
        return patched
    }

    // ---- service class resolution ---------------------------------------

    internal fun PackageParam.whenServiceReady(name: String, install: (Class<*>) -> Unit) {
        pendingServices[name] = install
        hookServiceRegistration()
        registeredBinder(name)?.let { attach(name, it.javaClass) }
    }

    private fun registeredBinder(name: String): Any? = runCatching {
        Class.forName("android.os.ServiceManager")
            .getDeclaredMethod("checkService", String::class.java)
            .invoke(null, name)
    }.getOrNull()

    private fun attach(name: String, clazz: Class<*>) {
        val install = pendingServices[name] ?: return
        if (!hookedServices.add(name)) return
        runCatching { install(clazz) }
            .onSuccess { YLog.info("Confundo system_server hooked $name via ${clazz.name}") }
            .onFailure { YLog.error("Confundo failed to hook $name", it) }
    }

    @Volatile
    private var registrationHooked = false

    private fun PackageParam.hookServiceRegistration() {
        if (registrationHooked) return
        registrationHooked = true
        "android.os.ServiceManager".toClassOrNull()?.hook {
            (2..4).forEach { count ->
                try {
                    injectMember {
                        method { name = "addService"; paramCount = count }
                        afterHook {
                            val name = args[0] as? String ?: return@afterHook
                            val binder = args[1] ?: return@afterHook
                            if (pendingServices.containsKey(name)) attach(name, binder.javaClass)
                        }
                    }
                } catch (_: Throwable) {
                }
            }
        }
    }

    // ---- PackageManagerService -------------------------------------------

    private fun PackageParam.hookPackageInfo() {
        val param = this
        val classes = listOf(
            "com.android.server.pm.PackageManagerService",
            "com.android.server.pm.PackageManagerService\$IPackageManagerImpl",
            "com.android.server.pm.ComputerEngine",
        )
        classes.forEach { className ->
            val clazz = className.toClassOrNull() ?: return@forEach
            clazz.hook {
                (2..4).forEach { count ->
                    try {
                        injectMember {
                            method { name = "getPackageInfo"; paramCount = count }
                            beforeHook {
                                val fields = with(param) { configuredCaller() } ?: return@beforeHook
                                if (!fields.isTrue(FieldKeys.HIDE_ENV_TRACES)) return@beforeHook
                                val targetPkg = args.firstOrNull() as? String ?: return@beforeHook
                                val callerPkgs = with(param) {
                                    with(SystemCaller) { resolvePackagesForUid(android.os.Binder.getCallingUid()) }
                                }
                                if (targetPkg !in callerPkgs && targetPkg in EnvironmentHooks.SENSITIVE_PACKAGES) {
                                    result = null
                                }
                            }
                            afterHook {
                                val fields = with(param) { configuredCaller() } ?: return@afterHook
                                val info = result as? PackageInfo ?: return@afterHook
                                patchPackageInfo(info, fields)
                            }
                        }
                    } catch (_: Throwable) {
                    }
                }

                (1..3).forEach { count ->
                    try {
                        injectMember {
                            method { name = "getInstallerPackageName"; paramCount = count }
                            afterHook {
                                val fields = with(param) { configuredCaller() } ?: return@afterHook
                                val installer = fields[FieldKeys.INSTALL_SOURCE]?.takeIf { it.isNotBlank() }
                                    ?: return@afterHook
                                val targetPkg = args.firstOrNull() as? String
                                val callerPkgs = with(param) {
                                    with(SystemCaller) { resolvePackagesForUid(android.os.Binder.getCallingUid()) }
                                }
                                if (targetPkg == null || targetPkg in callerPkgs) {
                                    result = installer
                                }
                            }
                        }
                    } catch (_: Throwable) {
                    }

                    try {
                        injectMember {
                            method { name = "getInstallSourceInfo"; paramCount = count }
                            afterHook {
                                val fields = with(param) { configuredCaller() } ?: return@afterHook
                                val installer = fields[FieldKeys.INSTALL_SOURCE]?.takeIf { it.isNotBlank() }
                                    ?: return@afterHook
                                val targetPkg = args.firstOrNull() as? String
                                val callerPkgs = with(param) {
                                    with(SystemCaller) { resolvePackagesForUid(android.os.Binder.getCallingUid()) }
                                }
                                if (targetPkg == null || targetPkg in callerPkgs) {
                                    GoogleHooks.buildInstallSourceInfo(installer, result)?.let { result = it }
                                }
                            }
                        }
                    } catch (_: Throwable) {
                    }
                }
            }
        }
    }

    private fun patchPackageInfo(info: PackageInfo, fields: Map<String, String>) {
        if (fields.isTrue(FieldKeys.HIDE_ENV_TRACES) || fields[FieldKeys.ADB_ENABLED]?.toBooleanStrictOrNull() == false) {
            info.applicationInfo?.let { ai ->
                ai.flags = ai.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE.inv()
            }
        }
        fields[FieldKeys.ACTIVATION_TIME]?.toLongOrNull()?.let {
            info.firstInstallTime = it
            info.lastUpdateTime = it
        }

        val version = when (info.packageName) {
            "com.google.android.gms" -> fields[FieldKeys.GMS_VERSION]
            "com.android.vending" -> fields[FieldKeys.PLAY_STORE_VERSION]
            else -> null
        }?.takeIf { it.isNotBlank() } ?: return

        val derived = version.filter(Char::isDigit).take(9).toLongOrNull() ?: 0L
        val code = maxOf(info.longVersionCode, derived)
        info.versionName = version
        info.longVersionCode = code
        @Suppress("DEPRECATION")
        info.versionCode = code.toInt()
    }

    // ---- ConnectivityService ---------------------------------------------

    private fun PackageParam.hookConnectivity(clazz: Class<*>) {
        clazz.hook {
            (1..4).forEach { count ->
                try {
                    injectMember {
                        method { name = "getNetworkCapabilities"; paramCount = count }
                        afterHook {
                            val fields = configuredCaller() ?: return@afterHook
                            val caps = result as? NetworkCapabilities ?: return@afterHook
                            if (fields.isTrue(FieldKeys.HIDE_VPN)) sanitizeVpn(caps)
                            (caps.transportInfo as? WifiInfo)?.let { patchWifiInfo(it, fields) }
                        }
                    }
                } catch (_: Throwable) {
                }
            }

            try {
                injectMember {
                    method { name = "getNetworkInfo"; paramCount = 1 }
                    afterHook {
                        val fields = configuredCaller() ?: return@afterHook
                        @Suppress("DEPRECATION")
                        if (fields.isTrue(FieldKeys.HIDE_VPN) && args[0] == ConnectivityManager.TYPE_VPN) {
                            result = null
                        }
                    }
                }
            } catch (_: Throwable) {
            }

            try {
                injectMember {
                    method { name = "getAllNetworkInfo"; emptyParam() }
                    afterHook {
                        val fields = configuredCaller() ?: return@afterHook
                        if (!fields.isTrue(FieldKeys.HIDE_VPN)) return@afterHook
                        @Suppress("DEPRECATION")
                        val infos = result as? Array<*> ?: return@afterHook
                        @Suppress("DEPRECATION")
                        result = infos.filterIsInstance<NetworkInfo>()
                            .filter { it.type != ConnectivityManager.TYPE_VPN }
                            .toTypedArray()
                    }
                }
            } catch (_: Throwable) {
            }

            (0..2).forEach { count ->
                try {
                    injectMember {
                        method { name = "getActiveNetworkInfo"; paramCount = count }
                        afterHook {
                            val fields = configuredCaller() ?: return@afterHook
                            if (!fields.isTrue(FieldKeys.HIDE_VPN)) return@afterHook
                            @Suppress("DEPRECATION")
                            val info = result as? NetworkInfo ?: return@afterHook
                            @Suppress("DEPRECATION")
                            if (info.type == ConnectivityManager.TYPE_VPN) result = null
                        }
                    }
                } catch (_: Throwable) {
                }

                try {
                    injectMember {
                        method { name = "getDefaultProxy"; paramCount = count }
                        afterHook {
                            val fields = configuredCaller() ?: return@afterHook
                            if (fields.isTrue(FieldKeys.HIDE_VPN)) result = null
                        }
                    }
                } catch (_: Throwable) {
                }
            }
        }
    }

    /** A VPN network both carries TRANSPORT_VPN and lacks NET_CAPABILITY_NOT_VPN. */
    private fun sanitizeVpn(caps: NetworkCapabilities) {
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return
        invokeHidden(caps, "removeTransportType", NetworkCapabilities.TRANSPORT_VPN)
        invokeHidden(caps, "addCapability", NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
    }

    // ---- WifiService -----------------------------------------------------

    private fun PackageParam.hookWifi(clazz: Class<*>) {
        clazz.hook {
            (0..3).forEach { count ->
                try {
                    injectMember {
                        method { name = "getConnectionInfo"; paramCount = count }
                        afterHook {
                            val fields = configuredCaller() ?: return@afterHook
                            val info = result as? WifiInfo ?: return@afterHook
                            patchWifiInfo(info, fields)
                        }
                    }
                } catch (_: Throwable) {
                }
            }

            (0..4).forEach { count ->
                try {
                    injectMember {
                        method { name = "getScanResults"; paramCount = count }
                        afterHook {
                            val fields = configuredCaller() ?: return@afterHook
                            if (fields.spoof(FieldKeys.WIFI_SCAN_RESULTS) == null) return@afterHook
                            val synthetic = WirelessAndPeripheralHooks.buildSyntheticScanResults(fields)
                            result = wrapListForReturnType(synthetic, method.returnType)
                        }
                    }
                } catch (_: Throwable) {
                }
            }
        }
    }

    // ---- BluetoothManagerService -----------------------------------------

    private fun PackageParam.hookBluetooth(clazz: Class<*>) {
        clazz.hook {
            (0..2).forEach { count ->
                try {
                    injectMember {
                        method { name = "getAddress"; paramCount = count }
                        afterHook {
                            val raw = configuredCaller()?.spoof(FieldKeys.BLUETOOTH_SCAN)
                                ?: return@afterHook
                            result = WirelessAndPeripheralHooks.parseBluetoothSpec(raw).second
                        }
                    }
                } catch (_: Throwable) {
                }
            }
        }
    }

    // ---- InputManagerService ---------------------------------------------

    private fun PackageParam.hookInput(clazz: Class<*>) {
        clazz.hook {
            try {
                injectMember {
                    method { name = "getInputDeviceIds"; emptyParam() }
                    afterHook {
                        val raw = configuredCaller()?.spoof(FieldKeys.INPUT_DEVICES) ?: return@afterHook
                        val ids = result as? IntArray ?: return@afterHook
                        val specs = WirelessAndPeripheralHooks.parseInputDeviceSpecs(raw)
                        result = WirelessAndPeripheralHooks.filterBuiltInInputIds(ids, specs)
                    }
                }
            } catch (_: Throwable) {
            }

            try {
                injectMember {
                    method { name = "getInputDevice"; paramCount = 1 }
                    afterHook {
                        val raw = configuredCaller()?.spoof(FieldKeys.INPUT_DEVICES) ?: return@afterHook
                        val dev = result as? InputDevice ?: return@afterHook
                        val specs = WirelessAndPeripheralHooks.parseInputDeviceSpecs(raw)
                        val copy = cloneInputDevice(dev) ?: return@afterHook
                        result = WirelessAndPeripheralHooks.patchInputDeviceIfAllowed(copy, null, specs)
                    }
                }
            } catch (_: Throwable) {
            }
        }
    }

    // ---- AudioService ----------------------------------------------------

    private fun PackageParam.hookAudio(clazz: Class<*>) {
        val param = this
        clazz.hook {
            try {
                injectMember {
                    method { name = "getMode"; emptyParam() }
                    afterHook {
                        val uid = android.os.Binder.getCallingUid()
                        if (!with(param) { with(SystemCaller) { isAudioStateBlockedForUid(uid) } }) {
                            return@afterHook
                        }
                        val mode = result as? Int ?: return@afterHook
                        if (mode != android.media.AudioManager.MODE_NORMAL) {
                            result = android.media.AudioManager.MODE_NORMAL
                        }
                    }
                }
            } catch (_: Throwable) {
            }

            try {
                injectMember {
                    method { name = "getActiveRecordingConfigurations"; emptyParam() }
                    afterHook {
                        val uid = android.os.Binder.getCallingUid()
                        if (with(param) { with(SystemCaller) { isAudioStateBlockedForUid(uid) } }) {
                            result = wrapListForReturnType(emptyList<Any>(), method.returnType)
                        } else if (with(param) { with(SystemCaller) { isScreenCaptureBlockedForUid(uid) } }) {
                            val list = result as? List<*> ?: return@afterHook
                            val filtered = ScreenCapturePrivacyHooks.filterRemoteSubmixRecordings(list)
                            if (filtered.size != list.size) {
                                result = wrapListForReturnType(filtered, method.returnType)
                            }
                        }
                    }
                }
            } catch (_: Throwable) {
            }
        }
    }

    // ---- UsbService ------------------------------------------------------

    private fun PackageParam.hookUsb(clazz: Class<*>) {
        val param = this
        clazz.hook {
            try {
                injectMember {
                    method { name = "getDeviceList"; paramCount = 1 }
                    afterHook {
                        val fields = with(param) { configuredCaller() } ?: return@afterHook
                        val shouldHide = fields.spoof(FieldKeys.INPUT_DEVICES) != null ||
                            fields.spoof(FieldKeys.AUDIO_DEVICES) != null ||
                            fields[FieldKeys.ADB_ENABLED]?.toBooleanStrictOrNull() == false
                        if (!shouldHide) return@afterHook
                        (args.firstOrNull() as? Bundle)?.clear()
                    }
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun cloneInputDevice(dev: InputDevice): InputDevice? = runCatching {
        val p = Parcel.obtain()
        try {
            dev.writeToParcel(p, 0)
            p.setDataPosition(0)
            InputDevice.CREATOR.createFromParcel(p)
        } finally {
            p.recycle()
        }
    }.getOrNull()

    internal fun wrapListForReturnType(list: List<*>, returnType: Class<*>): Any? {
        if (returnType.name.endsWith("ParceledListSlice")) {
            return runCatching {
                returnType.getConstructor(List::class.java).newInstance(list)
            }.getOrNull()
        }
        return list
    }

    /**
     * Values redacted by the platform (no location / local-MAC permission) are
     * kept redacted: returning a real-looking value there would be anomalous.
     */
    private fun patchWifiInfo(info: WifiInfo, fields: Map<String, String>) {
        normalizeMac(fields[FieldKeys.WIFI_BSSID])?.let { bssid ->
            if (info.bssid != null && info.bssid != REDACTED_MAC) {
                invokeHidden(info, "setBSSID", bssid) || setField(info, "mBSSID", bssid)
            }
        }
        normalizeMac(fields[FieldKeys.WIFI_MAC])?.let { mac ->
            @Suppress("DEPRECATION")
            if (info.macAddress != null && info.macAddress != REDACTED_MAC) {
                invokeHidden(info, "setMacAddress", mac) || setField(info, "mMacAddress", mac)
            }
        }
        fields[FieldKeys.WIFI_SSID]?.takeIf { it.isNotBlank() }?.let { ssid ->
            if (info.ssid != null && info.ssid != UNKNOWN_SSID) {
                wifiSsidOf(ssid.removeSurrounding("\""))?.let { invokeHidden(info, "setSSID", it) }
            }
        }
    }

    private fun wifiSsidOf(ssid: String): Any? {
        val clazz = runCatching { Class.forName("android.net.wifi.WifiSsid") }.getOrNull() ?: return null
        return runCatching {
            clazz.getDeclaredMethod("fromBytes", ByteArray::class.java).invoke(null, ssid.toByteArray())
        }.recoverCatching {
            clazz.getDeclaredMethod("createFromAsciiEncoded", String::class.java).invoke(null, ssid)
        }.getOrNull()
    }

    // ---- helpers -----------------------------------------------------------

    private fun Map<String, String>.isTrue(key: String) = this[key]?.toBooleanStrictOrNull() == true

    private fun normalizeMac(value: String?): String? =
        value?.replace('-', ':')?.lowercase()?.takeIf { MAC_REGEX.matches(it) }

    private val MAC_REGEX = Regex("^[0-9a-f]{2}(:[0-9a-f]{2}){5}$")

    private fun invokeHidden(target: Any, name: String, arg: Any): Boolean = runCatching {
        target.javaClass.methods.first { it.name == name && it.parameterCount == 1 }
            .apply { isAccessible = true }
            .invoke(target, arg)
        true
    }.getOrDefault(false)

    private fun setField(target: Any, name: String, value: Any): Boolean = runCatching {
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(target, value)
        true
    }.getOrDefault(false)
}
