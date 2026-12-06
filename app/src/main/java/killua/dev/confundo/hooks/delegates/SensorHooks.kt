package killua.dev.confundo.hooks.delegates

import android.hardware.Sensor
import android.hardware.SensorManager
import com.highcapable.yukihookapi.hook.param.PackageParam
import killua.dev.confundo.hooks.HookDelegate
import killua.dev.confundo.hooks.spoof
import killua.dev.confundo.ui.pages.home.FieldKeys

object SensorHooks : HookDelegate {

    private val realisticVendors = listOf(
        "STMicroelectronics",
        "Bosch",
        "AKM",
        "ams-OSRAM",
        "TDK-Invensense",
        "Qualcomm",
    )

    override fun PackageParam.apply(fields: Map<String, String>) {
        val targetCount = fields.spoof(FieldKeys.SENSOR_COUNT)?.toIntOrNull()?.takeIf { it > 0 }
        val brandSeed = (fields.spoof(FieldKeys.BRAND) ?: fields.spoof(FieldKeys.MODEL) ?: "").hashCode()

        val sensorVendorField = runCatching {
            Sensor::class.java.getDeclaredField("mVendor").apply { isAccessible = true }
        }.getOrNull()
        val sensorNameField = runCatching {
            Sensor::class.java.getDeclaredField("mName").apply { isAccessible = true }
        }.getOrNull()

        if (targetCount != null || brandSeed != 0) {
            SensorManager::class.java.hook {
                runCatching {
                    injectMember {
                        method {
                            name = "getSensorList"
                            param(Int::class.javaPrimitiveType!!)
                        }
                        afterHook {
                            @Suppress("UNCHECKED_CAST")
                            val orig = result as? List<Sensor> ?: return@afterHook
                            val type = args.firstOrNull() as? Int ?: Sensor.TYPE_ALL
                            if (brandSeed != 0) {
                                orig.forEachIndexed { idx, s ->
                                    val (vendor, modelName) = realisticChipForSensor(s, idx, brandSeed)
                                    if (sensorVendorField != null) {
                                        runCatching { sensorVendorField.set(s, vendor) }
                                    }
                                    if (sensorNameField != null) {
                                        runCatching { sensorNameField.set(s, modelName) }
                                    }
                                }
                            }
                            if (targetCount != null && type == Sensor.TYPE_ALL && orig.size > targetCount) {
                                result = orig.take(targetCount)
                            }
                        }
                    }
                }
                runCatching {
                    injectMember {
                        method { name = "getDefaultSensor" }.all()
                        afterHook {
                            val s = result as? Sensor ?: return@afterHook
                            if (brandSeed != 0) {
                                val (vendor, modelName) = realisticChipForSensor(s, s.type, brandSeed)
                                if (sensorVendorField != null) {
                                    runCatching { sensorVendorField.set(s, vendor) }
                                }
                                if (sensorNameField != null) {
                                    runCatching { sensorNameField.set(s, modelName) }
                                }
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
                            Sensor.TYPE_PRESSURE -> if (barometerHpa != null) values[0] = barometerHpa
                        }
                    }
                }
            }
        }
    }

    private fun realisticChipForSensor(sensor: Sensor, index: Int, seed: Int): Pair<String, String> {
        val pickAlt = ((index + kotlin.math.abs(seed)) % 2) == 1
        return when (sensor.type) {
            Sensor.TYPE_ACCELEROMETER -> if (pickAlt) {
                "Bosch" to "BMI323 Accelerometer"
            } else {
                "STMicroelectronics" to "LSM6DSO Accelerometer"
            }
            Sensor.TYPE_GYROSCOPE, Sensor.TYPE_GYROSCOPE_UNCALIBRATED -> if (pickAlt) {
                "Bosch" to "BMI323 Gyroscope"
            } else {
                "STMicroelectronics" to "LSM6DSO Gyroscope"
            }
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
        val mgrField = q.javaClass.superclass?.getDeclaredField("mManager")
            ?: q.javaClass.getDeclaredField("mManager")
        mgrField.isAccessible = true
        val mgr = mgrField.get(q) ?: return null
        val mapField = mgr.javaClass.getDeclaredField("mHandleToSensor").apply { isAccessible = true }
        val map = mapField.get(mgr)
        when (map) {
            is Map<*, *> -> map[handle] as? Sensor
            is android.util.SparseArray<*> -> map.get(handle) as? Sensor
            else -> null
        }
    }.getOrNull()
}
