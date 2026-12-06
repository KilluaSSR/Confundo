package killua.dev.confundo.hooks.delegates

import android.hardware.Sensor
import android.os.Binder
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import com.highcapable.yukihookapi.hook.log.YLog
import com.highcapable.yukihookapi.hook.param.PackageParam
import killua.dev.confundo.hooks.delegates.SystemCaller.isGravityBlockedForPkg
import killua.dev.confundo.hooks.delegates.SystemCaller.isGravityBlockedForUid
import killua.dev.confundo.hooks.delegates.SystemCaller.isLightBlockedForPkg
import killua.dev.confundo.hooks.delegates.SystemCaller.isLightBlockedForUid
import killua.dev.confundo.hooks.delegates.SystemCaller.isMagneticBlockedForPkg
import killua.dev.confundo.hooks.delegates.SystemCaller.isMagneticBlockedForUid
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ThreadLocalRandom
import kotlin.concurrent.thread

/**
 * 运动姿态、地磁与光线传感器隐私拦截：
 *
 * 主链路位于 `system_server`（`android.gui.BitTube.writeToParcel` 中继 `ASensorEvent` 数据包），
 * 应用层同步挂载 `SystemSensorManager$SensorEventQueue.dispatchSensorEvent` 拦截。
 * 注入符合物理传感器本底热噪（MEMS 热噪 / 室内环境光微弱波动）的零均值微抖动，
 * 避免 `min == max` / `jitter_rate == 0` 暴露静态假值。
 */
object GravityPrivacyHooks {

    private const val ASENSOR_EVENT_SIZE = 104
    private const val OFFSET_TYPE = 8
    private const val OFFSET_DATA = 24
    private const val GRAVITY_EARTH = 9.80665f
    private const val MAG_NORTH_UT = 25.0f
    private const val MAG_DOWN_UT = -40.0f
    private const val DEFAULT_INDOOR_LUX = 185.0f

    private const val TYPE_ACCELEROMETER = Sensor.TYPE_ACCELEROMETER
    private const val TYPE_MAGNETIC_FIELD = Sensor.TYPE_MAGNETIC_FIELD
    private const val TYPE_ORIENTATION = 3
    private const val TYPE_GYROSCOPE = Sensor.TYPE_GYROSCOPE
    private const val TYPE_LIGHT = Sensor.TYPE_LIGHT
    private const val TYPE_GRAVITY = Sensor.TYPE_GRAVITY
    private const val TYPE_LINEAR_ACCELERATION = Sensor.TYPE_LINEAR_ACCELERATION
    private const val TYPE_ROTATION_VECTOR = Sensor.TYPE_ROTATION_VECTOR
    private const val TYPE_MAGNETIC_FIELD_UNCALIBRATED = Sensor.TYPE_MAGNETIC_FIELD_UNCALIBRATED
    private const val TYPE_GAME_ROTATION_VECTOR = Sensor.TYPE_GAME_ROTATION_VECTOR
    private const val TYPE_GYROSCOPE_UNCALIBRATED = Sensor.TYPE_GYROSCOPE_UNCALIBRATED
    private const val TYPE_SIGNIFICANT_MOTION = Sensor.TYPE_SIGNIFICANT_MOTION
    private const val TYPE_GEOMAGNETIC_ROTATION_VECTOR = Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR
    private const val TYPE_TILT_DETECTOR = 22
    private const val TYPE_PICK_UP_GESTURE = 25
    private const val TYPE_DEVICE_ORIENTATION = 27
    private const val TYPE_STATIONARY_DETECT = 29
    private const val TYPE_MOTION_DETECT = 30
    private const val TYPE_ACCELEROMETER_UNCALIBRATED = 35
    private const val TYPE_HINGE_ANGLE = 36

    private val relayedConnections = Collections.synchronizedSet(
        Collections.newSetFromMap(WeakHashMap<Any, Boolean>()),
    )

    private fun jitter(halfRange: Float): Float =
        (ThreadLocalRandom.current().nextDouble(-1.0, 1.0) * halfRange).toFloat()

    /**
     * 在 `system_server` 内挂载 `android.gui.BitTube.writeToParcel` 中继。
     */
    fun PackageParam.applySystem() {
        val bitTubeCls = "android.gui.BitTube".toClassOrNull() ?: return
        val sendFdField = runCatching {
            bitTubeCls.declaredFields.firstOrNull {
                it.type == ParcelFileDescriptor::class.java || it.type == FileDescriptor::class.java ||
                    it.name.contains("SendFd", ignoreCase = true) || it.name == "mSendFd"
            }?.apply { isAccessible = true }
        }.getOrNull() ?: return

        val param = this
        bitTubeCls.hook {
            runCatching {
                injectMember {
                    method { name = "writeToParcel" }.all()
                    beforeHook {
                        val uid = Binder.getCallingUid()
                        if (uid % 100_000 < 10_000) return@beforeHook
                        val tube = instanceOrNull ?: return@beforeHook
                        if (!relayedConnections.add(tube)) return@beforeHook
                        runCatching {
                            with(param) { installSocketRelay(tube, sendFdField, uid) }
                        }.onFailure {
                            YLog.warn("Confundo: BitTube relay failed for uid=$uid: ${it.message}")
                        }
                    }
                }
            }
        }
    }

    private fun PackageParam.installSocketRelay(
        tube: Any,
        sendFdField: java.lang.reflect.Field,
        clientUid: Int,
    ) {
        val raw = sendFdField.get(tube) ?: return
        val realPfd: ParcelFileDescriptor = when (raw) {
            is ParcelFileDescriptor -> raw.dup()
            is FileDescriptor -> ParcelFileDescriptor.dup(raw)
            else -> return
        }

        val fds = arrayOf(FileDescriptor(), FileDescriptor())
        Os.socketpair(OsConstants.AF_UNIX, OsConstants.SOCK_SEQPACKET, 0, fds[0], fds[1])
        val relayWriteFd = ParcelFileDescriptor.dup(fds[0])
        val clientReadPfd = ParcelFileDescriptor.dup(fds[1])
        runCatching { Os.close(fds[0]) }
        runCatching { Os.close(fds[1]) }

        when (raw) {
            is ParcelFileDescriptor -> {
                sendFdField.set(tube, clientReadPfd)
                runCatching { raw.close() }
            }
            is FileDescriptor -> {
                sendFdField.set(tube, clientReadPfd.fileDescriptor)
                runCatching { Os.close(raw) }
            }
        }

        thread(name = "cfd-sensor-$clientUid", isDaemon = true) {
            val buf = ByteArray(ASENSOR_EVENT_SIZE * 16)
            val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
            try {
                val inFd = realPfd.fileDescriptor
                val outFd = relayWriteFd.fileDescriptor
                while (true) {
                    val n = Os.read(inFd, buf, 0, buf.size)
                    if (n <= 0) break
                    val blockGravity = isGravityBlockedForUid(clientUid)
                    val blockMagnetic = isMagneticBlockedForUid(clientUid)
                    val blockLight = isLightBlockedForUid(clientUid)
                    var outLen = n
                    if ((blockGravity || blockMagnetic || blockLight) && n >= ASENSOR_EVENT_SIZE) {
                        outLen = filterAndSpoofBuffer(
                            buf = buf,
                            bb = bb,
                            len = n,
                            blockGravity = blockGravity,
                            blockMagnetic = blockMagnetic,
                            blockLight = blockLight,
                        )
                    }
                    if (outLen > 0) {
                        Os.write(outFd, buf, 0, outLen)
                    }
                }
            } catch (_: Throwable) {
            } finally {
                runCatching { realPfd.close() }
                runCatching { relayWriteFd.close() }
            }
        }
    }

    private fun filterAndSpoofBuffer(
        buf: ByteArray,
        bb: ByteBuffer,
        len: Int,
        blockGravity: Boolean,
        blockMagnetic: Boolean,
        blockLight: Boolean,
    ): Int {
        val count = len / ASENSOR_EVENT_SIZE
        var writeIdx = 0
        for (i in 0 until count) {
            val base = i * ASENSOR_EVENT_SIZE
            val type = bb.getInt(base + OFFSET_TYPE)
            if (blockGravity && isDropOnlyMotionEvent(type)) {
                continue
            }
            spoofPacketInPlace(bb, base, type, blockGravity, blockMagnetic, blockLight)
            if (writeIdx != base) {
                System.arraycopy(buf, base, buf, writeIdx, ASENSOR_EVENT_SIZE)
            }
            writeIdx += ASENSOR_EVENT_SIZE
        }
        return writeIdx
    }

    private fun isDropOnlyMotionEvent(type: Int): Boolean = when (type) {
        TYPE_SIGNIFICANT_MOTION,
        TYPE_TILT_DETECTOR,
        TYPE_PICK_UP_GESTURE,
        TYPE_MOTION_DETECT -> true
        else -> false
    }

    private fun spoofPacketInPlace(
        bb: ByteBuffer,
        base: Int,
        type: Int,
        blockGravity: Boolean,
        blockMagnetic: Boolean,
        blockLight: Boolean,
    ) {
        val d = base + OFFSET_DATA
        if (blockGravity) {
            when (type) {
                TYPE_ACCELEROMETER, TYPE_GRAVITY -> {
                    bb.putFloat(d, jitter(0.002f))
                    bb.putFloat(d + 4, GRAVITY_EARTH + jitter(0.002f))
                    bb.putFloat(d + 8, jitter(0.002f))
                }
                TYPE_ACCELEROMETER_UNCALIBRATED -> {
                    bb.putFloat(d, jitter(0.002f))
                    bb.putFloat(d + 4, GRAVITY_EARTH + jitter(0.002f))
                    bb.putFloat(d + 8, jitter(0.002f))
                    bb.putFloat(d + 12, 0f)
                    bb.putFloat(d + 16, 0f)
                    bb.putFloat(d + 20, 0f)
                }
                TYPE_LINEAR_ACCELERATION -> {
                    bb.putFloat(d, jitter(0.0015f))
                    bb.putFloat(d + 4, jitter(0.0015f))
                    bb.putFloat(d + 8, jitter(0.0015f))
                }
                TYPE_GYROSCOPE -> {
                    bb.putFloat(d, jitter(0.00035f))
                    bb.putFloat(d + 4, jitter(0.00035f))
                    bb.putFloat(d + 8, jitter(0.00035f))
                }
                TYPE_GYROSCOPE_UNCALIBRATED -> {
                    bb.putFloat(d, jitter(0.00035f))
                    bb.putFloat(d + 4, jitter(0.00035f))
                    bb.putFloat(d + 8, jitter(0.00035f))
                    for (k in 3 until 6) bb.putFloat(d + k * 4, 0f)
                }
                TYPE_ROTATION_VECTOR, TYPE_GAME_ROTATION_VECTOR, TYPE_GEOMAGNETIC_ROTATION_VECTOR -> {
                    bb.putFloat(d, jitter(0.0003f))
                    bb.putFloat(d + 4, jitter(0.0003f))
                    bb.putFloat(d + 8, jitter(0.0003f))
                    bb.putFloat(d + 12, 1f)
                    bb.putFloat(d + 16, 0f)
                }
                TYPE_ORIENTATION -> {
                    bb.putFloat(d, jitter(0.02f))
                    bb.putFloat(d + 4, jitter(0.02f))
                    bb.putFloat(d + 8, jitter(0.02f))
                }
                TYPE_DEVICE_ORIENTATION -> bb.putFloat(d, 0f)
                TYPE_STATIONARY_DETECT -> bb.putFloat(d, 1f)
                TYPE_HINGE_ANGLE -> bb.putFloat(d, 180f)
            }
        }
        if (blockMagnetic) {
            when (type) {
                TYPE_MAGNETIC_FIELD -> {
                    bb.putFloat(d, jitter(0.03f))
                    bb.putFloat(d + 4, MAG_NORTH_UT + jitter(0.03f))
                    bb.putFloat(d + 8, MAG_DOWN_UT + jitter(0.03f))
                }
                TYPE_MAGNETIC_FIELD_UNCALIBRATED -> {
                    bb.putFloat(d, jitter(0.03f))
                    bb.putFloat(d + 4, MAG_NORTH_UT + jitter(0.03f))
                    bb.putFloat(d + 8, MAG_DOWN_UT + jitter(0.03f))
                    bb.putFloat(d + 12, 0f)
                    bb.putFloat(d + 16, 0f)
                    bb.putFloat(d + 20, 0f)
                }
                TYPE_ORIENTATION -> if (!blockGravity) {
                    bb.putFloat(d, jitter(0.02f))
                }
                TYPE_GEOMAGNETIC_ROTATION_VECTOR -> if (!blockGravity) {
                    bb.putFloat(d, jitter(0.0003f))
                    bb.putFloat(d + 4, jitter(0.0003f))
                    bb.putFloat(d + 8, jitter(0.0003f))
                    bb.putFloat(d + 12, 1f)
                    bb.putFloat(d + 16, 0f)
                }
            }
        }
        if (blockLight && type == TYPE_LIGHT) {
            bb.putFloat(d, DEFAULT_INDOOR_LUX + jitter(1.8f))
        }
    }

    /**
     * 应用进程侧 Java 分发拦截。
     */
    fun PackageParam.applyInApp(pkg: String) {
        val param = this
        "android.hardware.SystemSensorManager\$SensorEventQueue".toClassOrNull()?.hook {
            runCatching {
                injectMember {
                    method { name = "dispatchSensorEvent" }.all()
                    beforeHook {
                        val blockGravity = with(param) { isGravityBlockedForPkg(pkg) }
                        val blockMagnetic = with(param) { isMagneticBlockedForPkg(pkg) }
                        val blockLight = with(param) { isLightBlockedForPkg(pkg) }
                        if (!blockGravity && !blockMagnetic && !blockLight) return@beforeHook
                        val handle = args.getOrNull(0) as? Int ?: return@beforeHook
                        val values = args.getOrNull(1) as? FloatArray ?: return@beforeHook
                        val sensor = resolveSensor(instanceOrNull, handle) ?: return@beforeHook
                        val type = sensor.type
                        if (blockGravity && isDropOnlyMotionEvent(type)) {
                            result = null
                            return@beforeHook
                        }
                        if (blockGravity) {
                            when (type) {
                                TYPE_ACCELEROMETER, TYPE_GRAVITY -> if (values.size >= 3) {
                                    values[0] = jitter(0.002f)
                                    values[1] = GRAVITY_EARTH + jitter(0.002f)
                                    values[2] = jitter(0.002f)
                                }
                                TYPE_ACCELEROMETER_UNCALIBRATED -> if (values.size >= 3) {
                                    values[0] = jitter(0.002f)
                                    values[1] = GRAVITY_EARTH + jitter(0.002f)
                                    values[2] = jitter(0.002f)
                                    for (k in 3 until values.size) values[k] = 0f
                                }
                                TYPE_LINEAR_ACCELERATION -> {
                                    for (k in 0 until minOf(3, values.size)) values[k] = jitter(0.0015f)
                                }
                                TYPE_GYROSCOPE -> {
                                    for (k in 0 until minOf(3, values.size)) values[k] = jitter(0.00035f)
                                }
                                TYPE_GYROSCOPE_UNCALIBRATED -> {
                                    for (k in 0 until minOf(3, values.size)) values[k] = jitter(0.00035f)
                                    for (k in 3 until values.size) values[k] = 0f
                                }
                                TYPE_ORIENTATION -> {
                                    for (k in 0 until minOf(3, values.size)) values[k] = jitter(0.02f)
                                }
                                TYPE_ROTATION_VECTOR, TYPE_GAME_ROTATION_VECTOR, TYPE_GEOMAGNETIC_ROTATION_VECTOR -> {
                                    if (values.size >= 4) {
                                        values[0] = jitter(0.0003f)
                                        values[1] = jitter(0.0003f)
                                        values[2] = jitter(0.0003f)
                                        values[3] = 1f
                                        if (values.size >= 5) values[4] = 0f
                                    }
                                }
                                TYPE_DEVICE_ORIENTATION -> if (values.isNotEmpty()) values[0] = 0f
                                TYPE_STATIONARY_DETECT -> if (values.isNotEmpty()) values[0] = 1f
                                TYPE_HINGE_ANGLE -> if (values.isNotEmpty()) values[0] = 180f
                            }
                        }
                        if (blockMagnetic) {
                            when (type) {
                                TYPE_MAGNETIC_FIELD -> if (values.size >= 3) {
                                    values[0] = jitter(0.03f)
                                    values[1] = MAG_NORTH_UT + jitter(0.03f)
                                    values[2] = MAG_DOWN_UT + jitter(0.03f)
                                }
                                TYPE_MAGNETIC_FIELD_UNCALIBRATED -> if (values.size >= 3) {
                                    values[0] = jitter(0.03f)
                                    values[1] = MAG_NORTH_UT + jitter(0.03f)
                                    values[2] = MAG_DOWN_UT + jitter(0.03f)
                                    for (k in 3 until values.size) values[k] = 0f
                                }
                                TYPE_ORIENTATION -> if (!blockGravity && values.isNotEmpty()) {
                                    values[0] = jitter(0.02f)
                                }
                                TYPE_GEOMAGNETIC_ROTATION_VECTOR -> if (!blockGravity && values.size >= 4) {
                                    values[0] = jitter(0.0003f)
                                    values[1] = jitter(0.0003f)
                                    values[2] = jitter(0.0003f)
                                    values[3] = 1f
                                    if (values.size >= 5) values[4] = 0f
                                }
                            }
                        }
                        if (blockLight && type == TYPE_LIGHT && values.isNotEmpty()) {
                            values[0] = DEFAULT_INDOOR_LUX + jitter(1.8f)
                        }
                    }
                }
            }
        }
    }

    private fun resolveSensor(queueInstance: Any?, handle: Int): Sensor? = runCatching {
        val q = queueInstance ?: return null
        val mgrField = q.javaClass.superclass?.getDeclaredField("mManager")
            ?: q.javaClass.getDeclaredField("mManager")
        mgrField.isAccessible = true
        val mgr = mgrField.get(q) ?: return null
        val mapField = mgr.javaClass.getDeclaredField("mHandleToSensor").apply { isAccessible = true }
        when (val map = mapField.get(mgr)) {
            is Map<*, *> -> map[handle] as? Sensor
            is android.util.SparseArray<*> -> map.get(handle) as? Sensor
            else -> null
        }
    }.getOrNull()
}
