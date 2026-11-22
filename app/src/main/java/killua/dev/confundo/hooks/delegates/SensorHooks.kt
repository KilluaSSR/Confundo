package killua.dev.confundo.hooks.delegates

import android.hardware.Sensor
import com.highcapable.yukihookapi.hook.log.YLog
import com.highcapable.yukihookapi.hook.param.PackageParam
import killua.dev.confundo.hooks.HookDelegate
import killua.dev.confundo.hooks.spoof
import killua.dev.confundo.ui.pages.home.FieldKeys

/**
 * 传感器 Hook：仅篡改 [Sensor] 的厂商字符串（私有字段 `mVendor`），
 */
object SensorHooks : HookDelegate {

    @Volatile
    private var vendorFieldMissingLogged = false

    /** 最近一次 getSensorList(TYPE_ALL) 允许暴露的传感器 type；null 表示尚未计算。 */
    @Volatile
    private var allowedTypes: Set<Int>? = null

    override fun PackageParam.apply(fields: Map<String, String>) {
        val vendor = fields.spoof(FieldKeys.SENSOR_VENDOR)
        val count = fields.spoof(FieldKeys.SENSOR_COUNT)?.toIntOrNull()?.coerceAtLeast(0)
        if (vendor == null && count == null) return

        "android.hardware.SensorManager".toClassOrNull()?.hook {
            try {
                injectMember {
                    method { name = "getSensorList"; param(Int::class.java) }
                    afterHook {
                        val sensors = (result as? List<*>)?.filterIsInstance<Sensor>() ?: return@afterHook
                        val type = args[0] as? Int
                        val filtered = filterSensors(sensors, type, count)
                        filtered.forEach { patchVendor(it, vendor) }
                        if (count != null) result = filtered
                    }
                }
            } catch (_: NoSuchMethodError) {}

            try {
                injectMember {
                    method { name = "getDefaultSensor"; param(Int::class.java) }
                    afterHook {
                        val sensor = result as? Sensor ?: return@afterHook
                        val allowed = allowedTypes
                        if (count != null && allowed != null && sensor.type !in allowed) {
                            result = null
                            return@afterHook
                        }
                        patchVendor(sensor, vendor)
                    }
                }
            } catch (_: NoSuchMethodError) {}

            try {
                injectMember {
                    method { name = "getDynamicSensorList"; param(Int::class.java) }
                    afterHook {
                        (result as? List<*>)?.forEach { s ->
                            (s as? Sensor)?.let { patchVendor(it, vendor) }
                        }
                    }
                }
            } catch (_: NoSuchMethodError) {}
        }
    }

    private fun filterSensors(sensors: List<Sensor>, type: Int?, count: Int?): List<Sensor> {
        if (count == null) return sensors
        if (type != Sensor.TYPE_ALL) {
            val allowed = allowedTypes ?: return sensors
            return sensors.filter { it.type in allowed }
        }
        val target = if (count >= sensors.size) (sensors.size - 1).coerceAtLeast(0) else count
        val selected = sensors.take(target)
        allowedTypes = selected.map { it.type }.toSet()
        return selected
    }

    /** 反射改写 Sensor.mVendor；字段缺失安全跳过。 */
    private fun patchVendor(sensor: Sensor, vendor: String?) {
        if (vendor == null) return
        try {
            Sensor::class.java.getDeclaredField("mVendor").apply {
                isAccessible = true
                set(sensor, vendor)
            }
        } catch (_: NoSuchFieldException) {
            if (!vendorFieldMissingLogged) {
                vendorFieldMissingLogged = true
                YLog.warn("Sensor.mVendor not found, skip sensor vendor spoof")
            }
        } catch (_: Exception) {
        }
    }
}
