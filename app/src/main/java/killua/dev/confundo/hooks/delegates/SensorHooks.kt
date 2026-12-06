package killua.dev.confundo.hooks.delegates

import android.hardware.Sensor
import android.hardware.SensorManager
import android.util.SparseArray
import com.highcapable.yukihookapi.hook.log.YLog
import com.highcapable.yukihookapi.hook.param.PackageParam
import killua.dev.confundo.hooks.HookDelegate
import killua.dev.confundo.hooks.spoof
import killua.dev.confundo.ui.pages.home.FieldKeys

/**
 * 传感器元数据与计步/气压读数 Hook：
 * - 改写 [Sensor] 的 `mVendor` 与 `mName`（优先兼容用户自定义 `SENSOR_VENDOR`，同时把旧配置中的手机品牌名自动映射为真实 MEMS/光学芯片厂商与型号，消除模拟器 `Goldfish` 等痕迹）。
 * - 按 `SENSOR_COUNT` 裁剪传感器列表（优先保留加速度、陀螺仪、地磁、光线、距离、重力、旋转矢量等核心传感器），并在 `getSensorList(type)` / `getDefaultSensor(type)` / `getDynamicSensorList` 间保持一致。
 */
object SensorHooks : HookDelegate {

    @Volatile
    private var vendorFieldMissingLogged = false

    /** 最近一次 `getSensorList(TYPE_ALL)` 允许暴露的传感器 type；null 表示尚未计算。 */
    @Volatile
    private var allowedTypes: Set<Int>? = null

    private val legacyOemNames = setOf(
        "google", "samsung", "xiaomi", "oneplus", "mtk", "motorola", "vivo", "oppo", "huawei", "honor",
    )

    private val standardImuVendors = setOf(
        "STMicroelectronics", "Bosch", "TDK-Invensense",
    )

    private val realisticVendors = listOf(
        "STMicroelectronics",
        "Bosch",
        "AKM",
        "ams-OSRAM",
        "TDK-Invensense",
        "Qualcomm",
    )

    private val prioritySensorTypes = setOf(
        Sensor.TYPE_ACCELEROMETER,
        Sensor.TYPE_GYROSCOPE,
        Sensor.TYPE_MAGNETIC_FIELD,
        Sensor.TYPE_LIGHT,
        Sensor.TYPE_PROXIMITY,
        Sensor.TYPE_GRAVITY,
        Sensor.TYPE_LINEAR_ACCELERATION,
        Sensor.TYPE_ROTATION_VECTOR,
        Sensor.TYPE_GAME_ROTATION_VECTOR,
        Sensor.TYPE_PRESSURE,
        Sensor.TYPE_STEP_COUNTER,
        Sensor.TYPE_STEP_DETECTOR,
    )

    override fun PackageParam.apply(fields: Map<String, String>) {
        val explicitVendor = fields.spoof(FieldKeys.SENSOR_VENDOR)
        val count = fields.spoof(FieldKeys.SENSOR_COUNT)?.toIntOrNull()?.coerceAtLeast(0)
        val brandSeed = (fields.spoof(FieldKeys.BRAND) ?: fields.spoof(FieldKeys.MODEL) ?: explicitVendor ?: "").hashCode()

        if (explicitVendor != null || count != null || brandSeed != 0) {
            SensorManager::class.java.hook {
                runCatching {
                    injectMember {
                        method { name = "getSensorList"; param(Int::class.javaPrimitiveType!!) }
                        afterHook {
                            val sensors = (result as? List<*>)?.filterIsInstance<Sensor>() ?: return@afterHook
                            val type = args.firstOrNull() as? Int
                            val filtered = filterSensors(sensors, type, count)
                            filtered.forEachIndexed { idx, s ->
                                patchSensor(s, idx, explicitVendor, brandSeed)
                            }
                            if (count != null) result = filtered
                        }
                    }
                }

                runCatching {
                    injectMember {
                        method { name = "getDefaultSensor" }.all()
                        afterHook {
                            val sensor = result as? Sensor ?: return@afterHook
                            val allowed = allowedTypes
                            if (count != null && allowed != null && sensor.type !in allowed) {
                                result = null
                                return@afterHook
                            }
                            patchSensor(sensor, sensor.type, explicitVendor, brandSeed)
                        }
                    }
                }

                runCatching {
                    injectMember {
                        method { name = "getDynamicSensorList"; param(Int::class.javaPrimitiveType!!) }
                        afterHook {
                            (result as? List<*>)?.forEachIndexed { idx, s ->
                                (s as? Sensor)?.let { patchSensor(it, idx, explicitVendor, brandSeed) }
                            }
                        }
                    }
                }
            }
        }

        val stepCount = fields.spoof(FieldKeys.STEP_COUNT)?.toFloatOrNull()
        val barometerHpa = fields.spoof(FieldKeys.BAROMETER)
            ?.replace(Regex("[^0-9.]"), "")
            ?.toFloatOrNull()
        if (stepCount == null && barometerHpa == null) return

        "android.hardware.SystemSensorManager\$SensorEventQueue".toClassOrNull()?.hook {
            runCatching {
                injectMember {
                    method { name = "dispatchSensorEvent" }.all()
                    beforeHook {
                        val values = args.getOrNull(1) as? FloatArray ?: return@beforeHook
                        if (values.isEmpty()) return@beforeHook
                        val handle = args.getOrNull(0) as? Int ?: return@beforeHook
                        val sensor = resolveSensorByHandle(instanceOrNull, handle) ?: return@beforeHook
                        when (sensor.type) {
                            Sensor.TYPE_STEP_COUNTER -> if (stepCount != null) values[0] = stepCount
                            Sensor.TYPE_STEP_DETECTOR -> if (stepCount == 0f) values[0] = 0f
                            Sensor.TYPE_PRESSURE -> if (barometerHpa != null) values[0] = barometerHpa
                        }
                    }
                }
            }
        }
    }

    private fun filterSensors(sensors: List<Sensor>, type: Int?, count: Int?): List<Sensor> {
        if (count == null) return sensors
        if (type != Sensor.TYPE_ALL) {
            val allowed = allowedTypes ?: return sensors
            return sensors.filter { it.type in allowed }
        }
        val target = if (count >= sensors.size) sensors.size else count
        val prioritized = sensors.sortedBy { if (it.type in prioritySensorTypes) 0 else 1 }
        val selected = prioritized.take(target)
        allowedTypes = selected.map { it.type }.toSet()
        return selected
    }

    private fun patchSensor(sensor: Sensor, index: Int, explicitVendor: String?, seed: Int) {
        val (autoVendor, modelName) = realisticChipForSensor(sensor, index, explicitVendor, seed)
        val finalVendor = when {
            explicitVendor == null -> autoVendor
            explicitVendor.lowercase() in legacyOemNames -> autoVendor
            explicitVendor in standardImuVendors -> autoVendor
            else -> explicitVendor
        }
        try {
            Sensor::class.java.getDeclaredField("mVendor").apply {
                isAccessible = true
                set(sensor, finalVendor)
            }
        } catch (_: NoSuchFieldException) {
            if (!vendorFieldMissingLogged) {
                vendorFieldMissingLogged = true
                YLog.warn("Sensor.mVendor not found, skip sensor vendor spoof")
            }
        } catch (_: Exception) {
        }

        runCatching {
            Sensor::class.java.getDeclaredField("mName").apply {
                isAccessible = true
                set(sensor, modelName)
            }
        }
    }

    private fun realisticChipForSensor(
        sensor: Sensor,
        index: Int,
        explicitVendor: String?,
        seed: Int,
    ): Pair<String, String> {
        val imuVendor = when (explicitVendor) {
            "Bosch" -> "Bosch"
            "TDK-Invensense" -> "TDK-Invensense"
            "STMicroelectronics" -> "STMicroelectronics"
            else -> if (((index + kotlin.math.abs(seed)) % 2) == 1) "Bosch" else "STMicroelectronics"
        }
        val imuModelPrefix = when (imuVendor) {
            "Bosch" -> "BMI323"
            "TDK-Invensense" -> "ICM-42688-P"
            else -> "LSM6DSO"
        }
        val pickAlt = ((index + kotlin.math.abs(seed)) % 2) == 1

        return when (sensor.type) {
            Sensor.TYPE_ACCELEROMETER, 35 -> imuVendor to "$imuModelPrefix Accelerometer"
            Sensor.TYPE_GYROSCOPE, Sensor.TYPE_GYROSCOPE_UNCALIBRATED -> imuVendor to "$imuModelPrefix Gyroscope"
            Sensor.TYPE_MAGNETIC_FIELD, Sensor.TYPE_MAGNETIC_FIELD_UNCALIBRATED ->
                "AKM" to "AK09918 Magnetometer"
            Sensor.TYPE_LIGHT -> if (pickAlt) {
                "Sensortek" to "STK33562 Ambient Light Sensor"
            } else {
                "ams-OSRAM" to "TCS3701 Ambient Light Sensor"
            }
            Sensor.TYPE_PROXIMITY -> "ams-OSRAM" to "TCS3701 Proximity Sensor"
            Sensor.TYPE_PRESSURE -> "Bosch" to "BMP580 Pressure Sensor"
            Sensor.TYPE_GRAVITY -> "Qualcomm" to "gravity"
            Sensor.TYPE_LINEAR_ACCELERATION -> "Qualcomm" to "linear_acceleration"
            Sensor.TYPE_ROTATION_VECTOR -> "Qualcomm" to "rotation_vector"
            Sensor.TYPE_GAME_ROTATION_VECTOR -> "Qualcomm" to "game_rotation_vector"
            Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR -> "Qualcomm" to "geomagnetic_rotation_vector"
            Sensor.TYPE_STEP_COUNTER -> "Qualcomm" to "step_counter"
            Sensor.TYPE_STEP_DETECTOR -> "Qualcomm" to "step_detector"
            else -> {
                val v = realisticVendors[kotlin.math.abs(index + seed) % realisticVendors.size]
                val cleanName = sensor.name
                    .replace(Regex("(?i)goldfish|ranchu|qemu|virtual|android"), "")
                    .trim()
                    .ifBlank { "oem_sensor_${sensor.type}" }
                v to cleanName
            }
        }
    }

    private fun resolveSensorByHandle(queueInstance: Any?, handle: Int): Sensor? = runCatching {
        val q = queueInstance ?: return null
        val mgrField = generateSequence<Class<*>>(q.javaClass) { it.superclass }
            .mapNotNull { cls -> runCatching { cls.getDeclaredField("mManager") }.getOrNull() }
            .firstOrNull()?.apply { isAccessible = true } ?: return null
        val manager = mgrField.get(q) ?: return null
        var cur: Class<*>? = manager.javaClass
        while (cur != null && cur != Any::class.java) {
            for (field in cur.declaredFields) {
                if (SparseArray::class.java.isAssignableFrom(field.type)) {
                    field.isAccessible = true
                    val sa = field.get(manager) as? SparseArray<*>
                    val s = sa?.get(handle) as? Sensor
                    if (s != null) return s
                } else if (Map::class.java.isAssignableFrom(field.type)) {
                    field.isAccessible = true
                    val map = field.get(manager) as? Map<*, *>
                    val s = map?.get(handle) as? Sensor
                    if (s != null) return s
                }
            }
            cur = cur.superclass
        }
        null
    }.getOrNull()
}
