package killua.dev.confundo.hooks.delegates

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.wifi.ScanResult
import android.net.wifi.WifiManager
import android.os.Bundle
import android.os.Debug
import android.os.SystemClock
import android.telephony.CellIdentityLte
import android.telephony.CellInfo
import android.telephony.CellInfoLte
import android.telephony.CellSignalStrengthLte
import android.telephony.TelephonyManager
import android.telephony.gsm.GsmCellLocation
import android.view.InputDevice
import com.highcapable.yukihookapi.hook.param.PackageParam
import killua.dev.confundo.hooks.HookDelegate
import killua.dev.confundo.hooks.spoof
import killua.dev.confundo.ui.pages.home.FieldKeys
import java.util.Locale
import java.util.concurrent.Executor

object WirelessAndPeripheralHooks : HookDelegate {

    private val MAC_REGEX = Regex("^[0-9a-fA-F]{2}(:[0-9a-fA-F]{2}){5}$")

    private val ALLOWED_BUILTIN_AUDIO_TYPES = setOf(
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE,
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
        AudioDeviceInfo.TYPE_BUILTIN_MIC,
        AudioDeviceInfo.TYPE_TELEPHONY,
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE,
    )

    data class InputDeviceSpec(
        val name: String,
        val vendorId: Int,
        val productId: Int,
        val descriptor: String,
    )

    override fun PackageParam.apply(fields: Map<String, String>) {
        if (fields.spoof(FieldKeys.WIFI_SCAN_RESULTS) != null) {
            hookWifiScanInApp(fields)
        }
        if (fields.spoof(FieldKeys.CELL_INFO) != null) {
            hookCellInfoInApp(fields)
        }
        fields.spoof(FieldKeys.BLUETOOTH_SCAN)?.let { rawBt ->
            hookBluetoothInApp(rawBt)
        }
        fields.spoof(FieldKeys.INPUT_DEVICES)?.let { rawInput ->
            hookInputDevicesInApp(rawInput)
        }
        fields.spoof(FieldKeys.AUDIO_DEVICES)?.let { audioModel ->
            hookAudioDevicesInApp(audioModel)
        }
        val adbDisabled = fields[FieldKeys.ADB_ENABLED]?.toBooleanStrictOrNull() == false
        val devDisabled = fields[FieldKeys.DEV_OPTIONS_ENABLED]?.toBooleanStrictOrNull() == false
        if (adbDisabled || devDisabled) {
            hookUsbStateAndDebuggerInApp()
        }
        if (fields.spoof(FieldKeys.INPUT_DEVICES) != null ||
            fields.spoof(FieldKeys.AUDIO_DEVICES) != null ||
            adbDisabled
        ) {
            hookUsbDevicesInApp()
        }
    }

    /**
     * 通话与麦克风活动状态隐私保护（应用进程侧回退）。
     */
    fun PackageParam.applyAudioStateInApp(pkg: String) {
        val param = this
        AudioManager::class.java.hook {
            runCatching {
                injectMember {
                    method { name = "getMode"; emptyParam() }
                    afterHook {
                        if (!with(param) { with(SystemCaller) { isAudioStateBlockedForPkg(pkg) } }) {
                            return@afterHook
                        }
                        val mode = result as? Int ?: return@afterHook
                        if (mode != AudioManager.MODE_NORMAL) {
                            result = AudioManager.MODE_NORMAL
                        }
                    }
                }
            }
            runCatching {
                injectMember {
                    method { name = "getActiveRecordingConfigurations"; emptyParam() }
                    beforeHook {
                        if (with(param) { with(SystemCaller) { isAudioStateBlockedForPkg(pkg) } }) {
                            result = emptyList<Any>()
                        }
                    }
                }
            }
        }
    }

    private fun PackageParam.hookUsbStateAndDebuggerInApp() {
        val usbStateAction = "android.hardware.usb.action.USB_STATE"
        val usbBoolExtras = listOf(
            "connected",
            "host_connected",
            "configured",
            "adb",
            "rndis",
            "mtp",
            "ptp",
            "audio_source",
            "midi",
            "ncm",
        )
        listOfNotNull(
            ContextWrapper::class.java,
            "android.app.ContextImpl".toClassOrNull(),
        ).forEach { ctxCls ->
            ctxCls.hook {
                runCatching {
                    injectMember {
                        method { name = "registerReceiver" }.all()
                        afterHook {
                            val filter = args.firstOrNull { it is IntentFilter } as? IntentFilter
                                ?: return@afterHook
                            if (!filter.hasAction(usbStateAction)) return@afterHook
                            val sticky = result as? Intent ?: return@afterHook
                            val sanitized = Intent(sticky)
                            usbBoolExtras.forEach { key -> sanitized.putExtra(key, false) }
                            result = sanitized
                        }
                    }
                }
            }
        }

        Debug::class.java.hook {
            runCatching {
                injectMember {
                    method { name = "isDebuggerConnected"; emptyParam() }
                    beforeHook { result = false }
                }
            }
            runCatching {
                injectMember {
                    method { name = "waitingForDebugger"; emptyParam() }
                    beforeHook { result = false }
                }
            }
        }
    }

    private fun PackageParam.hookUsbDevicesInApp() {
        UsbManager::class.java.hook {
            runCatching {
                injectMember {
                    method { name = "getDeviceList"; emptyParam() }
                    beforeHook {
                        result = HashMap<String, UsbDevice>()
                    }
                }
            }
        }
    }

    // ---- 6a. Wi-Fi 周边扫描列表 ---------------------------------------------

    private fun PackageParam.hookWifiScanInApp(fields: Map<String, String>) {
        WifiManager::class.java.hook {
            runCatching {
                injectMember {
                    method { name = "getScanResults" }.all()
                    beforeHook {
                        result = buildSyntheticScanResults(fields)
                    }
                }
            }
            runCatching {
                injectMember {
                    method { name = "startScan" }.all()
                    beforeHook {
                        result = true
                    }
                }
            }
        }
    }

    fun buildSyntheticScanResults(fields: Map<String, String>): List<ScanResult> {
        val raw = fields.spoof(FieldKeys.WIFI_SCAN_RESULTS) ?: return emptyList()
        val nowUs = SystemClock.elapsedRealtime() * 1_000L
        val out = ArrayList<ScanResult>()

        // 若同时配置了当前连接 Wi-Fi SSID/BSSID，将其作为最强信号项排在首位以保持逻辑自洽
        val primarySsid = fields.spoof(FieldKeys.WIFI_SSID)?.removeSurrounding("\"")
        val primaryBssid = fields.spoof(FieldKeys.WIFI_BSSID)?.lowercase(Locale.US)
            ?.takeIf { MAC_REGEX.matches(it) }
        if (!primarySsid.isNullOrBlank() && primaryBssid != null) {
            createScanResult(primarySsid, primaryBssid, -46, 5180, nowUs)?.let { out.add(it) }
        }

        val channels = intArrayOf(2412, 2437, 2462, 5180, 5220, 5745)
        raw.split(';').map { it.trim() }.filter { it.isNotEmpty() }.forEachIndexed { idx, entry ->
            val parts = entry.split('|')
            val ssid = parts.getOrNull(0)?.trim()?.takeIf { it.isNotEmpty() } ?: "WIFI_${1000 + idx}"
            val bssid = parts.getOrNull(1)?.trim()?.lowercase(Locale.US)
                ?.takeIf { MAC_REGEX.matches(it) } ?: "02:1a:2b:3c:4d:${String.format(Locale.US, "%02x", idx + 10)}"
            val rssi = parts.getOrNull(2)?.trim()?.toIntOrNull()?.coerceIn(-98, -35) ?: (-58 - idx * 6)
            val freq = channels[idx % channels.size]
            createScanResult(ssid, bssid, rssi, freq, nowUs - idx * 120_000L)?.let { out.add(it) }
        }
        return out
    }

    @Suppress("DEPRECATION")
    private fun createScanResult(
        ssid: String,
        bssid: String,
        rssi: Int,
        frequency: Int,
        timestampUs: Long,
    ): ScanResult? = runCatching {
        val sr = ScanResult::class.java.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        sr.SSID = ssid
        sr.BSSID = bssid
        sr.capabilities = "[WPA2-PSK-CCMP][RSN-PSK-CCMP][ESS]"
        sr.level = rssi
        sr.frequency = frequency
        sr.timestamp = timestampUs
        runCatching {
            val wifiSsidCls = Class.forName("android.net.wifi.WifiSsid")
            val wifiSsid = runCatching {
                wifiSsidCls.getDeclaredMethod("fromBytes", ByteArray::class.java)
                    .invoke(null, ssid.toByteArray(Charsets.UTF_8))
            }.recoverCatching {
                wifiSsidCls.getDeclaredMethod("createFromAsciiEncoded", String::class.java)
                    .invoke(null, ssid)
            }.getOrNull()
            if (wifiSsid != null) {
                ScanResult::class.java.getDeclaredField("wifiSsid").apply {
                    isAccessible = true
                    set(sr, wifiSsid)
                }
            }
        }
        sr
    }.getOrNull()

    // ---- 6b. 蜂窝基站列表与邻区位置 -----------------------------------------

    private fun PackageParam.hookCellInfoInApp(fields: Map<String, String>) {
        TelephonyManager::class.java.hook {
            runCatching {
                injectMember {
                    method { name = "getAllCellInfo" }.all()
                    beforeHook {
                        result = buildSyntheticCellInfoList(fields)
                    }
                }
            }
            runCatching {
                injectMember {
                    method { name = "requestCellInfoUpdate" }.all()
                    beforeHook {
                        val executor = args.firstOrNull { it is Executor } as? Executor
                        val callback = args.firstOrNull {
                            it != null && it.javaClass.name.contains("CellInfoCallback")
                        }
                        if (executor != null && callback != null) {
                            val list = buildSyntheticCellInfoList(fields)
                            runCatching {
                                val onCellInfo = callback.javaClass.methods.firstOrNull { m ->
                                    m.name == "onCellInfo" && m.parameterCount == 1
                                }?.apply { isAccessible = true }
                                if (onCellInfo != null) {
                                    executor.execute {
                                        runCatching { onCellInfo.invoke(callback, list) }
                                    }
                                }
                            }
                        }
                        result = null
                    }
                }
            }
            runCatching {
                injectMember {
                    method { name = "getCellLocation" }.all()
                    beforeHook {
                        result = buildSyntheticGsmCellLocation(fields)
                    }
                }
            }
            runCatching {
                injectMember {
                    method { name = "getNeighboringCellInfo" }.all()
                    beforeHook {
                        result = emptyList<Any>()
                    }
                }
            }
        }
    }

    fun parseCellTriple(fields: Map<String, String>): Triple<Int, Int, Int>? {
        val raw = fields.spoof(FieldKeys.CELL_INFO) ?: return null
        val parts = raw.split(':', '|', ',')
        val tac = parts.getOrNull(0)?.trim()?.toIntOrNull()?.coerceIn(1, 65534) ?: 12345
        val eci = parts.getOrNull(1)?.trim()?.toIntOrNull()?.coerceIn(1, 268435454) ?: 28451201
        val pci = parts.getOrNull(2)?.trim()?.toIntOrNull()?.coerceIn(0, 503) ?: 128
        return Triple(tac, eci, pci)
    }

    @Suppress("DEPRECATION")
    fun buildSyntheticGsmCellLocation(fields: Map<String, String>): GsmCellLocation? {
        val (tac, eci, _) = parseCellTriple(fields) ?: return null
        return runCatching {
            GsmCellLocation().apply { setLacAndCid(tac, eci and 0xFFFF) }
        }.getOrNull()
    }

    fun buildSyntheticCellIdentityLte(fields: Map<String, String>): CellIdentityLte? {
        val (tac, eci, pci) = parseCellTriple(fields) ?: return null
        val op = fields.spoof(FieldKeys.NETWORK_OPERATOR).orEmpty()
        val mcc = op.take(3).takeIf { it.length == 3 && it.all(Char::isDigit) } ?: "460"
        val mnc = op.drop(3).takeIf { it.length in 2..3 && it.all(Char::isDigit) } ?: "00"

        return runCatching {
            val identity = CellIdentityLte::class.java.getDeclaredConstructor()
                .apply { isAccessible = true }
                .newInstance()
            setDeclaredField(identity, "mCi", eci)
            setDeclaredField(identity, "mPci", pci)
            setDeclaredField(identity, "mTac", tac)
            setDeclaredField(identity, "mEarfcn", 1650)
            setDeclaredField(identity, "mMccStr", mcc)
            setDeclaredField(identity, "mMncStr", mnc)
            identity
        }.getOrNull()
    }

    fun buildSyntheticCellInfoList(fields: Map<String, String>): List<CellInfo> {
        val identity = buildSyntheticCellIdentityLte(fields) ?: return emptyList()
        val cell = runCatching {
            val info = CellInfoLte::class.java.getDeclaredConstructor()
                .apply { isAccessible = true }
                .newInstance()
            setDeclaredField(info, "mRegistered", true)
            setDeclaredField(info, "mTimeStamp", SystemClock.elapsedRealtimeNanos())
            setDeclaredField(info, "mCellIdentityLte", identity)
            runCatching {
                val strength = CellSignalStrengthLte::class.java.getDeclaredConstructor()
                    .apply { isAccessible = true }
                    .newInstance()
                setDeclaredField(strength, "mRsrp", -92)
                setDeclaredField(strength, "mRsrq", -10)
                setDeclaredField(strength, "mRssnr", 16)
                setDeclaredField(info, "mCellSignalStrengthLte", strength)
            }
            info
        }.getOrNull()
        return if (cell != null) listOf(cell) else emptyList()
    }

    fun buildLegacyCellLocationBundle(fields: Map<String, String>): Bundle? {
        val loc = buildSyntheticGsmCellLocation(fields) ?: return null
        return Bundle().apply { loc.fillInNotifierBundle(this) }
    }

    // ---- 6c. 蓝牙与 BLE 周边扫描屏蔽 -----------------------------------

    fun parseBluetoothSpec(raw: String): Pair<String, String> {
        val parts = raw.split('|')
        val name = parts.getOrNull(0)?.trim()?.takeIf { it.isNotEmpty() } ?: "Wireless Audio"
        val mac = parts.getOrNull(1)?.trim()?.uppercase(Locale.US)
            ?.takeIf { MAC_REGEX.matches(it) } ?: "02:18:6A:4C:9E:10"
        return name to mac
    }

    private fun PackageParam.hookBluetoothInApp(rawBt: String) {
        val (btName, btMac) = parseBluetoothSpec(rawBt)

        BluetoothAdapter::class.java.hook {
            runCatching {
                injectMember {
                    method { name = "getAddress"; emptyParam() }
                    beforeHook { result = btMac }
                }
            }
            runCatching {
                injectMember {
                    method { name = "getBondedDevices"; emptyParam() }
                    beforeHook {
                        val adapter = instanceOrNull as? BluetoothAdapter
                        val fakeDev = runCatching { adapter?.getRemoteDevice(btMac) }.getOrNull()
                        result = if (fakeDev != null) setOf(fakeDev) else emptySet<BluetoothDevice>()
                    }
                }
            }
            listOf("startDiscovery", "startLeScan").forEach { m ->
                runCatching {
                    injectMember {
                        method { name = m }.all()
                        beforeHook { result = false }
                    }
                }
            }
        }

        BluetoothDevice::class.java.hook {
            listOf("getName", "getAlias").forEach { m ->
                runCatching {
                    injectMember {
                        method { name = m; emptyParam() }
                        beforeHook { result = btName }
                    }
                }
            }
        }

        "android.bluetooth.le.BluetoothLeScanner".toClassOrNull()?.hook {
            listOf("startScan", "startScanFromSource").forEach { m ->
                runCatching {
                    injectMember {
                        method { name = m }.all()
                        beforeHook {
                            result = if (method.returnType == Int::class.javaPrimitiveType) 0 else null
                        }
                    }
                }
            }
        }

        BluetoothManager::class.java.hook {
            listOf("getConnectedDevices", "getDevicesMatchingConnectionStates").forEach { m ->
                runCatching {
                    injectMember {
                        method { name = m }.all()
                        beforeHook { result = emptyList<BluetoothDevice>() }
                    }
                }
            }
        }
    }

    // ---- 8a. 输入外设枚举屏蔽与伪装 -----------------------------------------

    fun parseInputDeviceSpecs(raw: String): List<InputDeviceSpec> {
        val specs = raw.split(';').mapNotNull { item ->
            val trimmed = item.trim()
            if (trimmed.isEmpty()) return@mapNotNull null
            val parts = trimmed.split('|')
            val name = parts.getOrNull(0)?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val vidPid = parts.getOrNull(1)?.trim().orEmpty().split(':')
            val vid = vidPid.getOrNull(0)?.toIntOrNull(16) ?: 0x0001
            val pid = vidPid.getOrNull(1)?.toIntOrNull(16) ?: 0x0001
            val desc = parts.getOrNull(2)?.trim()?.takeIf { it.isNotEmpty() }
                ?: "a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4"
            InputDeviceSpec(name, vid, pid, desc)
        }
        return specs.ifEmpty {
            listOf(
                InputDeviceSpec("fts_ts", 0x0ded, 0x0102, "4f8a1c92b7e03d6154a902c8e7f13b6490d2a5c1"),
                InputDeviceSpec("gpio-keys", 0x0001, 0x0001, "1c9e4b70a2d58f3160b4e9c72a8d1f503b6e9a24"),
            )
        }
    }

    fun filterBuiltInInputIds(ids: IntArray, specs: List<InputDeviceSpec>): IntArray =
        ids.filter { it > 0 }.sorted().take(specs.size).toIntArray()

    fun patchInputDeviceIfAllowed(
        dev: InputDevice,
        allowedIds: IntArray?,
        specs: List<InputDeviceSpec>,
    ): InputDevice? {
        if (specs.isEmpty() || dev.id <= 0) return null
        val index = if (allowedIds != null && allowedIds.isNotEmpty()) {
            val idx = allowedIds.indexOf(dev.id)
            if (idx < 0) return null
            idx
        } else {
            if (dev.id > specs.size + 4) return null
            (dev.id - 1).coerceAtLeast(0) % specs.size
        }
        val spec = specs[index.coerceIn(0, specs.lastIndex)]
        setDeclaredField(dev, "mName", spec.name)
        setDeclaredField(dev, "mVendorId", spec.vendorId)
        setDeclaredField(dev, "mProductId", spec.productId)
        setDeclaredField(dev, "mDescriptor", spec.descriptor)
        setDeclaredField(dev, "mIsExternal", false)
        return dev
    }

    private fun PackageParam.hookInputDevicesInApp(rawInput: String) {
        val specs = parseInputDeviceSpecs(rawInput)
        var lastAllowedIds: IntArray? = null

        InputDevice::class.java.hook {
            runCatching {
                injectMember {
                    method { name = "getDeviceIds"; emptyParam() }
                    afterHook {
                        val orig = result as? IntArray ?: return@afterHook
                        val filtered = filterBuiltInInputIds(orig, specs)
                        lastAllowedIds = filtered
                        result = filtered
                    }
                }
            }
            runCatching {
                injectMember {
                    method { name = "getDevice"; paramCount = 1 }
                    afterHook {
                        val dev = result as? InputDevice ?: return@afterHook
                        result = patchInputDeviceIfAllowed(dev, lastAllowedIds, specs)
                    }
                }
            }
        }

        "android.hardware.input.InputManager".toClassOrNull()?.hook {
            runCatching {
                injectMember {
                    method { name = "getInputDeviceIds"; emptyParam() }
                    afterHook {
                        val orig = result as? IntArray ?: return@afterHook
                        val filtered = filterBuiltInInputIds(orig, specs)
                        lastAllowedIds = filtered
                        result = filtered
                    }
                }
            }
            runCatching {
                injectMember {
                    method { name = "getInputDevice"; paramCount = 1 }
                    afterHook {
                        val dev = result as? InputDevice ?: return@afterHook
                        result = patchInputDeviceIfAllowed(dev, lastAllowedIds, specs)
                    }
                }
            }
        }
    }

    // ---- 8b. 音频外设与虚拟录屏通道路由屏蔽 ---------------------------------

    private fun PackageParam.hookAudioDevicesInApp(audioModel: String) {
        AudioManager::class.java.hook {
            listOf("getDevices", "getDevicesStatic").forEach { m ->
                runCatching {
                    injectMember {
                        method { name = m; paramCount = 1 }
                        afterHook {
                            val orig = result as? Array<*> ?: return@afterHook
                            val filtered = orig.filterIsInstance<AudioDeviceInfo>()
                                .filter { it.type in ALLOWED_BUILTIN_AUDIO_TYPES }
                                .onEach { patchAudioDeviceInfo(it, audioModel) }
                                .toTypedArray()
                            result = filtered
                        }
                    }
                }
            }

            listOf("isWiredHeadsetOn", "isBluetoothA2dpOn", "isBluetoothScoOn").forEach { m ->
                runCatching {
                    injectMember {
                        method { name = m; emptyParam() }
                        beforeHook { result = false }
                    }
                }
            }
        }
    }

    private fun patchAudioDeviceInfo(info: AudioDeviceInfo, productName: String) {
        runCatching {
            val portField = AudioDeviceInfo::class.java.getDeclaredField("mPort").apply {
                isAccessible = true
            }
            val port = portField.get(info) ?: return
            setDeclaredField(port, "mName", productName)
            setDeclaredField(port, "mAddress", "")
        }
    }

    private fun setDeclaredField(target: Any, fieldName: String, value: Any?) {
        generateSequence<Class<*>>(target.javaClass) { it.superclass }.forEach { cls ->
            try {
                cls.getDeclaredField(fieldName).apply {
                    isAccessible = true
                    set(target, value)
                }
                return
            } catch (_: NoSuchFieldException) {
            } catch (_: Throwable) {
                return
            }
        }
    }
}
