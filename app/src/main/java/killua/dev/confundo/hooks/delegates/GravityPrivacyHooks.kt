package killua.dev.confundo.hooks.delegates

import android.hardware.Sensor
import android.os.Binder
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.MessageQueue
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.SparseArray
import com.highcapable.yukihookapi.hook.log.YLog
import com.highcapable.yukihookapi.hook.param.PackageParam
import java.io.Closeable
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Arrays
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 重力与姿态传感器隐私拦截
 */
object GravityPrivacyHooks {

    private const val SERVICE_SENSOR = "sensorservice"
    private const val SERVER_DESCRIPTOR = "android.gui.SensorServer"
    private const val CONN_DESCRIPTOR = "android.gui.SensorEventConnection"

    private const val TRANSACTION_CREATE_SENSOR_EVENT_CONNECTION = IBinder.FIRST_CALL_TRANSACTION + 1
    private const val TRANSACTION_CREATE_SENSOR_DIRECT_CONNECTION = IBinder.FIRST_CALL_TRANSACTION + 4

    private const val TRANSACTION_GET_SENSOR_CHANNEL = IBinder.FIRST_CALL_TRANSACTION
    private const val TRANSACTION_DESTROY = IBinder.FIRST_CALL_TRANSACTION + 5

    private const val ASENSOR_EVENT_MIN_SIZE = 88
    private const val ASENSOR_EVENT_DEFAULT_SIZE = 104
    private const val OFFSET_VERSION = 0
    private const val OFFSET_TYPE = 8
    private const val OFFSET_DATA = 24
    private const val DATA_FLOAT_COUNT = 16
    private const val DEFAULT_SOCKET_BUF = 64 * 1024

    private val MSG_DONTWAIT_FLAG: Int by lazy {
        runCatching { OsConstants::class.java.getField("MSG_DONTWAIT").getInt(null) }
            .getOrDefault(0x40)
    }
    private val MSG_NOSIGNAL_FLAG: Int by lazy {
        runCatching { OsConstants::class.java.getField("MSG_NOSIGNAL").getInt(null) }
            .getOrDefault(0x4000)
    }

    @Volatile
    private var proxyInstalled = false

    private val relayThread: HandlerThread by lazy {
        HandlerThread("ConfundoSensorRelay").apply {
            isDaemon = true
            start()
        }
    }
    private val relayHandler: Handler by lazy { Handler(relayThread.looper) }

    private const val SENSOR_TYPE_PRESSURE = 6
    private const val SENSOR_TYPE_STEP_DETECTOR = 18
    private const val SENSOR_TYPE_STEP_COUNTER = 19

    private fun isGravityType(type: Int): Boolean = when (type) {
        1, 4, 9, 10, 11, 15, 16, 35 -> true
        else -> false
    }

    private fun isMagneticType(type: Int): Boolean = when (type) {
        2, 3, 14, 20 -> true
        else -> false
    }

    fun spoofGravityValues(type: Int, values: FloatArray) {
        when (type) {
            1, 9 -> {
                if (values.size >= 3) {
                    values[0] = 0.0f
                    values[1] = 9.81f
                    values[2] = 0.0f
                }
            }
            35 -> {
                if (values.size >= 3) {
                    values[0] = 0.0f
                    values[1] = 9.81f
                    values[2] = 0.0f
                }
                if (values.size >= 6) {
                    Arrays.fill(values, 3, values.size, 0.0f)
                }
            }
            4, 10, 16 -> Arrays.fill(values, 0.0f)
            11, 15 -> {
                Arrays.fill(values, 0.0f)
                if (values.size >= 4) {
                    values[3] = 1.0f
                }
            }
        }
    }

    /**
     * 地磁传感器恒定北向静默向量 `[0, 25, -40]` µT（与重力 `[0, 9.81, 0]` 正交分量非零，
     * 保证 `SensorManager.getRotationMatrix` 叉积校验正常通过而不暴露真实空间磁场）。
     */
    fun spoofMagneticValues(type: Int, values: FloatArray) {
        when (type) {
            2 -> {
                if (values.size >= 3) {
                    values[0] = 0.0f
                    values[1] = 25.0f
                    values[2] = -40.0f
                }
            }
            14 -> {
                if (values.size >= 3) {
                    values[0] = 0.0f
                    values[1] = 25.0f
                    values[2] = -40.0f
                }
                if (values.size > 3) {
                    Arrays.fill(values, 3, values.size, 0.0f)
                }
            }
            20 -> {
                Arrays.fill(values, 0.0f)
                if (values.size >= 4) {
                    values[3] = 1.0f
                }
            }
            3 -> Arrays.fill(values, 0.0f)
        }
    }

    /**
     * 直接改写 `ASensorEvent` 字节包中的传感器联合体载荷（小端序）。
     * 注意：`SENSOR_TYPE_STEP_COUNTER (19)` 在底层 `ASensorEvent` 中使用 `uint64_t u64.step_counter`
     * 存储在 `OFFSET_DATA (24)`，其余浮点型传感器使用 `float data[16]`。
     */
    private fun spoofPacketInPlace(
        packet: ByteArray,
        length: Int,
        blockGravity: Boolean,
        blockMagnetic: Boolean,
        overrides: SystemCaller.SensorValueOverrides?,
    ) {
        if (length < ASENSOR_EVENT_MIN_SIZE) return
        val buf = ByteBuffer.wrap(packet, 0, length).order(ByteOrder.LITTLE_ENDIAN)
        val firstVersion = buf.getInt(OFFSET_VERSION)
        val stride = when {
            firstVersion >= ASENSOR_EVENT_MIN_SIZE && length % firstVersion == 0 -> firstVersion
            length % ASENSOR_EVENT_DEFAULT_SIZE == 0 -> ASENSOR_EVENT_DEFAULT_SIZE
            else -> return
        }

        var base = 0
        while (base + stride <= length) {
            val type = buf.getInt(base + OFFSET_TYPE)
            val dataPos = base + OFFSET_DATA
            when {
                blockGravity && isGravityType(type) -> {
                    clearDataUnion(buf, dataPos)
                    when (type) {
                        1, 9, 35 -> buf.putFloat(dataPos + 4, 9.81f)
                        11, 15 -> buf.putFloat(dataPos + 12, 1.0f)
                    }
                }
                blockMagnetic && isMagneticType(type) -> {
                    clearDataUnion(buf, dataPos)
                    when (type) {
                        2, 14 -> {
                            buf.putFloat(dataPos + 4, 25.0f)
                            buf.putFloat(dataPos + 8, -40.0f)
                        }
                        20 -> buf.putFloat(dataPos + 12, 1.0f)
                    }
                }
                type == SENSOR_TYPE_STEP_COUNTER && overrides?.stepCount != null -> {
                    clearDataUnion(buf, dataPos)
                    buf.putLong(dataPos, overrides.stepCount)
                }
                type == SENSOR_TYPE_STEP_DETECTOR && overrides?.stepCount == 0L -> {
                    clearDataUnion(buf, dataPos)
                }
                type == SENSOR_TYPE_PRESSURE && overrides?.barometerHpa != null -> {
                    clearDataUnion(buf, dataPos)
                    buf.putFloat(dataPos, overrides.barometerHpa)
                }
            }
            base += stride
        }
    }

    private fun clearDataUnion(buf: ByteBuffer, dataPos: Int) {
        for (i in 0 until DATA_FLOAT_COUNT) {
            buf.putFloat(dataPos + i * 4, 0.0f)
        }
    }

    // ---- system_server hook ------------------------------------------------

    fun PackageParam.applySystem() {
        val param = this
        val smClass = "android.os.ServiceManager".toClassOrNull() ?: return

        // 拦截后续 ServiceManager.addService("sensorservice", ...) 注册
        smClass.hook {
            (2..4).forEach { count ->
                try {
                    injectMember {
                        method { name = "addService"; paramCount = count }
                        beforeHook {
                            val name = args[0] as? String ?: return@beforeHook
                            val binder = args[1] as? IBinder ?: return@beforeHook
                            if (name == SERVICE_SENSOR && binder !is SensorServerProxyBinder) {
                                proxyInstalled = true
                                args[1] = SensorServerProxyBinder(binder, param)
                                YLog.info("Confundo wrapped sensorservice during addService")
                            }
                        }
                    }
                } catch (_: Throwable) {
                }
            }
        }

        // 若 sensorservice 已在模块加载前或异步线程池中注册，轮询检查并覆盖绑定
        Thread({
            for (attempt in 0 until 50) {
                if (proxyInstalled) return@Thread
                val current = runCatching {
                    smClass.getDeclaredMethod("checkService", String::class.java)
                        .invoke(null, SERVICE_SENSOR) as? IBinder
                }.getOrNull()
                if (current != null) {
                    if (current is SensorServerProxyBinder) {
                        proxyInstalled = true
                        return@Thread
                    }
                    val proxy = SensorServerProxyBinder(current, param)
                    val replaced = replaceSensorService(smClass, proxy)
                    if (replaced) {
                        proxyInstalled = true
                        YLog.info("Confundo replaced sensorservice binder in ServiceManager")
                        return@Thread
                    }
                }
                runCatching { Thread.sleep(200L) }
            }
        }, "ConfundoSensorBootstrap").apply {
            isDaemon = true
            start()
        }
    }

    private fun replaceSensorService(smClass: Class<*>, proxy: IBinder): Boolean = runCatching {
        val add4 = smClass.methods.firstOrNull {
            it.name == "addService" && it.parameterCount == 4
        }
        if (add4 != null) {
            add4.invoke(null, SERVICE_SENSOR, proxy, false, 1)
        } else {
            smClass.getDeclaredMethod("addService", String::class.java, IBinder::class.java)
                .invoke(null, SERVICE_SENSOR, proxy)
        }
        true
    }.onFailure {
        YLog.error("Confundo failed to register SensorServerProxyBinder", it)
    }.getOrDefault(false)

    private class SensorServerProxyBinder(
        private val delegate: IBinder,
        private val param: PackageParam,
    ) : Binder() {

        override fun getInterfaceDescriptor(): String = SERVER_DESCRIPTOR
        override fun isBinderAlive(): Boolean = delegate.isBinderAlive
        override fun pingBinder(): Boolean = delegate.pingBinder()

        override fun dump(fd: FileDescriptor, args: Array<out String>?) {
            runCatching { delegate.dump(fd, args) }
        }

        override fun dumpAsync(fd: FileDescriptor, args: Array<out String>?) {
            runCatching { delegate.dumpAsync(fd, args) }
        }

        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == INTERFACE_TRANSACTION) {
                reply?.writeString(SERVER_DESCRIPTOR)
                return true
            }

            val callingUid = getCallingUid()
            val intercept = with(SystemCaller) {
                param.isGravityBlockedForUid(callingUid) ||
                    param.isMagneticBlockedForUid(callingUid) ||
                    param.callerSensorOverridesForUid(callingUid) != null
            }

            if (intercept && code == TRANSACTION_CREATE_SENSOR_DIRECT_CONNECTION) {
                reply?.writeStrongBinder(null)
                return true
            }

            if (intercept && code == TRANSACTION_CREATE_SENSOR_EVENT_CONNECTION && reply != null) {
                val tempReply = Parcel.obtain()
                try {
                    data.setDataPosition(0)
                    val ok = delegate.transact(code, data, tempReply, flags)
                    if (!ok) return false
                    tempReply.setDataPosition(0)
                    val realConn = tempReply.readStrongBinder()
                    if (realConn == null) {
                        reply.writeStrongBinder(null)
                        return true
                    }
                    reply.writeStrongBinder(
                        SensorConnectionProxyBinder(realConn, callingUid, param),
                    )
                    return true
                } finally {
                    tempReply.recycle()
                }
            }

            data.setDataPosition(0)
            return delegate.transact(code, data, reply, flags)
        }
    }

    private class SensorConnectionProxyBinder(
        private val delegate: IBinder,
        private val clientUid: Int,
        private val param: PackageParam,
    ) : Binder() {

        @Volatile
        private var relay: SensorChannelRelay? = null

        init {
            runCatching {
                delegate.linkToDeath({ relay?.close() }, 0)
            }
        }

        override fun getInterfaceDescriptor(): String = CONN_DESCRIPTOR
        override fun isBinderAlive(): Boolean = delegate.isBinderAlive
        override fun pingBinder(): Boolean = delegate.pingBinder()

        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == INTERFACE_TRANSACTION) {
                reply?.writeString(CONN_DESCRIPTOR)
                return true
            }

            if (code == TRANSACTION_GET_SENSOR_CHANNEL && reply != null) {
                val tempReply = Parcel.obtain()
                try {
                    data.setDataPosition(0)
                    val ok = delegate.transact(code, data, tempReply, flags)
                    if (!ok) return false
                    tempReply.setDataPosition(0)
                    val realPfd = tempReply.readFileDescriptor() ?: return true
                    val hooked = createRelayedChannel(realPfd, reply)
                    if (!hooked) {
                        // 创建中继失败时回退原始通道，保证客户端永不崩溃
                        reply.setDataPosition(0)
                        reply.writeFileDescriptor(realPfd.fileDescriptor)
                        runCatching { realPfd.close() }
                    }
                    return true
                } finally {
                    tempReply.recycle()
                }
            }

            if (code == TRANSACTION_DESTROY) {
                relay?.close()
                relay = null
            }

            data.setDataPosition(0)
            return delegate.transact(code, data, reply, flags)
        }

        private fun createRelayedChannel(
            realPfd: ParcelFileDescriptor,
            reply: Parcel,
        ): Boolean {
            val clientEnd = FileDescriptor()
            val proxyEnd = FileDescriptor()
            return try {
                Os.socketpair(OsConstants.AF_UNIX, OsConstants.SOCK_SEQPACKET, 0, clientEnd, proxyEnd)
                setNonBlocking(clientEnd)
                setNonBlocking(proxyEnd)
                runCatching {
                    Os.setsockoptInt(
                        clientEnd,
                        OsConstants.SOL_SOCKET,
                        OsConstants.SO_RCVBUF,
                        DEFAULT_SOCKET_BUF,
                    )
                    Os.setsockoptInt(
                        proxyEnd,
                        OsConstants.SOL_SOCKET,
                        OsConstants.SO_SNDBUF,
                        DEFAULT_SOCKET_BUF,
                    )
                }

                reply.writeFileDescriptor(clientEnd)
                runCatching { Os.close(clientEnd) }

                val proxyPfd = ParcelFileDescriptor.dup(proxyEnd)
                runCatching { Os.close(proxyEnd) }

                relay?.close()
                val newRelay = SensorChannelRelay(realPfd, proxyPfd, clientUid, param)
                relay = newRelay
                newRelay.start()
                true
            } catch (t: Throwable) {
                YLog.warn("Confundo sensor socketpair fallback: ${t.message}")
                runCatching { if (clientEnd.valid()) Os.close(clientEnd) }
                runCatching { if (proxyEnd.valid()) Os.close(proxyEnd) }
                false
            }
        }
    }

    private class SensorChannelRelay(
        private val realPfd: ParcelFileDescriptor,
        private val proxyPfd: ParcelFileDescriptor,
        private val clientUid: Int,
        private val param: PackageParam,
    ) : Closeable {

        private val closed = AtomicBoolean(false)
        private val eventBuffer = ByteArray(64 * 1024)
        private val ackBuffer = ByteArray(256)

        fun start() {
            relayHandler.post {
                if (closed.get()) return@post
                val queue = relayThread.looper.queue
                val mask = MessageQueue.OnFileDescriptorEventListener.EVENT_INPUT or
                    MessageQueue.OnFileDescriptorEventListener.EVENT_ERROR

                runCatching {
                    queue.addOnFileDescriptorEventListener(realPfd.fileDescriptor, mask) { _, ev ->
                        onRealEvents(ev)
                    }
                    queue.addOnFileDescriptorEventListener(proxyPfd.fileDescriptor, mask) { _, ev ->
                        onClientAck(ev)
                    }
                }.onFailure {
                    close()
                }
            }
        }

        private fun onRealEvents(events: Int): Int {
            if (closed.get()) return 0
            val realFd = realPfd.fileDescriptor
            val proxyFd = proxyPfd.fileDescriptor
            if (!realFd.valid() || !proxyFd.valid()) {
                close()
                return 0
            }

            val blockGravity = with(SystemCaller) { param.isGravityBlockedForUid(clientUid) }
            val blockMagnetic = with(SystemCaller) { param.isMagneticBlockedForUid(clientUid) }
            val overrides = with(SystemCaller) { param.callerSensorOverridesForUid(clientUid) }
            val shouldSpoof = blockGravity || blockMagnetic || overrides != null
            while (true) {
                val n = try {
                    Os.recvfrom(realFd, eventBuffer, 0, eventBuffer.size, MSG_DONTWAIT_FLAG, null)
                } catch (e: ErrnoException) {
                    if (e.errno == OsConstants.EINTR) continue
                    if (e.errno == OsConstants.EAGAIN) break
                    close()
                    return 0
                } catch (_: Throwable) {
                    close()
                    return 0
                }

                if (n <= 0) {
                    close()
                    return 0
                }

                if (shouldSpoof) {
                    spoofPacketInPlace(eventBuffer, n, blockGravity, blockMagnetic, overrides)
                }

                try {
                    Os.sendto(
                        proxyFd,
                        eventBuffer,
                        0,
                        n,
                        MSG_DONTWAIT_FLAG or MSG_NOSIGNAL_FLAG,
                        null,
                    )
                } catch (e: ErrnoException) {
                    if (e.errno == OsConstants.EAGAIN) {
                        // 客户端缓冲暂时满时丢弃本帧，与 SensorEventConnection 行为一致
                        continue
                    }
                    close()
                    return 0
                } catch (_: Throwable) {
                    close()
                    return 0
                }
            }

            if ((events and MessageQueue.OnFileDescriptorEventListener.EVENT_ERROR) != 0) {
                close()
                return 0
            }
            return MessageQueue.OnFileDescriptorEventListener.EVENT_INPUT or
                MessageQueue.OnFileDescriptorEventListener.EVENT_ERROR
        }

        private fun onClientAck(events: Int): Int {
            if (closed.get()) return 0
            val proxyFd = proxyPfd.fileDescriptor
            val realFd = realPfd.fileDescriptor
            if (!proxyFd.valid() || !realFd.valid()) {
                close()
                return 0
            }

            while (true) {
                val n = try {
                    Os.recvfrom(proxyFd, ackBuffer, 0, ackBuffer.size, MSG_DONTWAIT_FLAG, null)
                } catch (e: ErrnoException) {
                    if (e.errno == OsConstants.EINTR) continue
                    if (e.errno == OsConstants.EAGAIN) break
                    close()
                    return 0
                } catch (_: Throwable) {
                    close()
                    return 0
                }

                if (n <= 0) {
                    close()
                    return 0
                }

                runCatching {
                    Os.sendto(realFd, ackBuffer, 0, n, MSG_DONTWAIT_FLAG or MSG_NOSIGNAL_FLAG, null)
                }
            }

            if ((events and MessageQueue.OnFileDescriptorEventListener.EVENT_ERROR) != 0) {
                close()
                return 0
            }
            return MessageQueue.OnFileDescriptorEventListener.EVENT_INPUT or
                MessageQueue.OnFileDescriptorEventListener.EVENT_ERROR
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            relayHandler.post {
                val queue = relayThread.looper.queue
                runCatching {
                    if (realPfd.fileDescriptor.valid()) {
                        queue.removeOnFileDescriptorEventListener(realPfd.fileDescriptor)
                    }
                }
                runCatching {
                    if (proxyPfd.fileDescriptor.valid()) {
                        queue.removeOnFileDescriptorEventListener(proxyPfd.fileDescriptor)
                    }
                }
                runCatching { realPfd.close() }
                runCatching { proxyPfd.close() }
            }
        }
    }

    private fun setNonBlocking(fd: FileDescriptor) {
        runCatching {
            val fcntl = Os::class.java.getMethod(
                "fcntlInt",
                FileDescriptor::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            )
            val flags = fcntl.invoke(null, fd, OsConstants.F_GETFL, 0) as Int
            fcntl.invoke(null, fd, OsConstants.F_SETFL, flags or OsConstants.O_NONBLOCK)
        }
    }

    fun PackageParam.applyInApp(pkg: String) {
        val param = this
        val queueClass = "android.hardware.SystemSensorManager\$SensorEventQueue".toClassOrNull()
            ?: return
        queueClass.hook {
            runCatching {
                injectMember {
                    method { name = "dispatchSensorEvent" }.all()
                    beforeHook {
                        val blockGravity = with(SystemCaller) { param.isGravityBlockedForPkg(pkg) }
                        val blockMagnetic = with(SystemCaller) { param.isMagneticBlockedForPkg(pkg) }
                        val overrides = with(SystemCaller) { param.sensorOverridesForPkg(pkg) }
                        if (!blockGravity && !blockMagnetic && overrides == null) return@beforeHook
                        val handle = args.getOrNull(0) as? Int ?: return@beforeHook
                        val values = args.getOrNull(1) as? FloatArray ?: return@beforeHook
                        if (values.isEmpty()) return@beforeHook
                        val queue = instanceOrNull ?: return@beforeHook
                        val type = resolveSensorType(queue, handle) ?: return@beforeHook
                        when {
                            blockGravity && isGravityType(type) -> spoofGravityValues(type, values)
                            blockMagnetic && isMagneticType(type) -> spoofMagneticValues(type, values)
                            type == SENSOR_TYPE_STEP_COUNTER && overrides?.stepCount != null -> {
                                values[0] = overrides.stepCount.toFloat()
                            }
                            type == SENSOR_TYPE_STEP_DETECTOR && overrides?.stepCount == 0L -> {
                                values[0] = 0.0f
                            }
                            type == SENSOR_TYPE_PRESSURE && overrides?.barometerHpa != null -> {
                                values[0] = overrides.barometerHpa
                            }
                        }
                    }
                }
            }
        }
    }

    private fun resolveSensorType(queue: Any, handle: Int): Int? = runCatching {
        val mgrField = generateSequence<Class<*>>(queue.javaClass) { it.superclass }
            .mapNotNull { cls -> runCatching { cls.getDeclaredField("mManager") }.getOrNull() }
            .firstOrNull()?.apply { isAccessible = true } ?: return null
        val manager = mgrField.get(queue) ?: return null
        var cur: Class<*>? = manager.javaClass
        while (cur != null && cur != Any::class.java) {
            for (field in cur.declaredFields) {
                if (SparseArray::class.java.isAssignableFrom(field.type)) {
                    field.isAccessible = true
                    val sa = field.get(manager) as? SparseArray<*>
                    val s = sa?.get(handle) as? Sensor
                    if (s != null) return s.type
                } else if (Map::class.java.isAssignableFrom(field.type)) {
                    field.isAccessible = true
                    val map = field.get(manager) as? Map<*, *>
                    val s = map?.get(handle) as? Sensor
                    if (s != null) return s.type
                }
            }
            cur = cur.superclass
        }
        null
    }.getOrNull()
}
