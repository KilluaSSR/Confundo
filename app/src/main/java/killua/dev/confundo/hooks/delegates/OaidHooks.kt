package killua.dev.confundo.hooks.delegates

import android.content.ComponentName
import android.content.ContentResolver
import android.content.ContextWrapper
import android.content.ServiceConnection
import android.database.MatrixCursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.IInterface
import android.os.Parcel
import com.highcapable.yukihookapi.hook.param.PackageParam
import killua.dev.confundo.hooks.HookDelegate
import killua.dev.confundo.hooks.spoof
import killua.dev.confundo.ui.pages.home.FieldKeys
import java.io.FileDescriptor
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap

object OaidHooks : HookDelegate {

    private const val DESC_HMS_OAID = "com.uodis.opendevice.aidl.OpenDeviceIdentifierService"
    private const val DESC_HONOR_OAID = "com.hihonor.cloudservice.oaid.IOAIDService"
    private const val DESC_HONOR_CALLBACK = "com.hihonor.cloudservice.oaid.IOAIDCallBack"
    private const val DESC_HEYTAP_OPENID = "com.heytap.openid.IOpenID"
    private const val DESC_OPLUS_STDID = "com.oplus.stdid.IStdID"
    private const val DESC_SAMSUNG_DID = "com.samsung.android.deviceidservice.IDeviceIdService"
    private const val DESC_ZUI_DID = "com.zui.deviceidservice.IDeviceidInterface"
    private const val DESC_ASUS_DID = "com.asus.msa.SupplementaryDID.IDidAidlInterface"
    private const val DESC_COOLPAD_DID = "com.coolpad.deviceidsupport.IDeviceIdManager"
    private const val DESC_MSA_DID = "com.bun.lib.MsaIdInterface"
    private const val DESC_FREEME_DID = "com.android.creator.IdsSupplier"

    private val OAID_SERVICE_DESCRIPTORS = setOf(
        DESC_HMS_OAID,
        DESC_HONOR_OAID,
        DESC_HEYTAP_OPENID,
        DESC_OPLUS_STDID,
        DESC_SAMSUNG_DID,
        DESC_ZUI_DID,
        DESC_ASUS_DID,
        DESC_COOLPAD_DID,
        DESC_MSA_DID,
        DESC_FREEME_DID,
    )

    private val hookedConnClasses: MutableSet<Class<*>> = ConcurrentHashMap.newKeySet()
    private val hookedMsaListenerClasses: MutableSet<Class<*>> = ConcurrentHashMap.newKeySet()

    override fun PackageParam.apply(fields: Map<String, String>) {
        val oaid = fields.spoof(FieldKeys.OAID)
        val vaid = fields.spoof(FieldKeys.VAID)
        val aaid = fields.spoof(FieldKeys.AAID)
        if (oaid == null && vaid == null && aaid == null) return

        hookDirectVendorSdkClasses(oaid, vaid, aaid)
        hookVendorContentResolvers(oaid, vaid, aaid)
        hookVendorBinderConnections(oaid, vaid, aaid)
    }

    /**
     * 1. 框架内置或应用内打包的直接 Java SDK 类（若当前 ROM / App 不存在该类，自动静默跳过）。
     */
    private fun PackageParam.hookDirectVendorSdkClasses(
        oaid: String?,
        vaid: String?,
        aaid: String?,
    ) {
        // 小米 MIUI / HyperOS 系统内置 IdProviderImpl
        hookOptionalMethods(
            className = "com.android.id.impl.IdProviderImpl",
            replacements = mapOf(
                "getOAID" to oaid,
                "getUDID" to oaid,
                "getVAID" to vaid,
                "getAAID" to aaid,
            ),
        )

        // 华为 HMS Ads Identifier SDK Info
        "com.huawei.hms.ads.identifier.AdvertisingIdClient\$Info".toClassOrNull()?.hook {
            if (oaid != null) {
                runCatching {
                    injectMember {
                        method { name = "getId"; emptyParam() }
                        beforeHook { result = oaid }
                    }
                }
                runCatching {
                    injectMember {
                        method { name = "isLimitAdTrackingEnabled"; emptyParam() }
                        beforeHook { result = false }
                    }
                }
            }
        }

        // 荣耀 Ads Identifier SDK Info
        "com.hihonor.ads.identifier.AdvertisingIdClient\$Info".toClassOrNull()?.hook {
            if (oaid != null) {
                runCatching {
                    injectMember {
                        method { name = "getId"; emptyParam() }
                        beforeHook { result = oaid }
                    }
                }
                runCatching {
                    injectMember {
                        method { name = "isLimit"; emptyParam() }
                        beforeHook { result = false }
                    }
                }
            }
        }

        // 移动安全联盟 MSA SDK & 开源 Android_CN_OAID 聚合库（若目标应用内置且未混淆该接口实现）
        listOf(
            "com.vivo.identifier.IdentifierIdClient",
            "com.meizu.flyme.openidsdk.OpenIdHelper",
        ).forEach { clsName ->
            hookOptionalMethods(
                className = clsName,
                replacements = mapOf(
                    "getOAID" to oaid,
                    "getVAID" to vaid,
                    "getAAID" to aaid,
                ),
            )
        }

        "com.github.gzuliyujiang.oaid.DeviceIdentifier".toClassOrNull()?.hook {
            if (oaid != null) {
                runCatching {
                    injectMember {
                        method { name = "getOAID" }.all()
                        beforeHook { result = oaid }
                    }
                }
            }
        }

        // MSA 移动安全联盟 SDK (1.x / 2.x, 含 libmsaoaidsec.so 原生壳版本)：拦截 InitSdk 回调的 IdSupplier
        val param = this
        listOf(
            "com.bun.miitmdid.core.MdidSdkHelper",
            "com.bun.miitmdid.interfaces.MdidSdkHelper",
        ).forEach { helperName ->
            helperName.toClassOrNull()?.hook {
                runCatching {
                    injectMember {
                        method { name = "InitSdk" }.all()
                        beforeHook {
                            val listener = args.lastOrNull { it != null && it !is Boolean && it !is String }
                                ?: return@beforeHook
                            with(param) {
                                hookMsaListenerClass(listener.javaClass, oaid, vaid, aaid)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun PackageParam.hookMsaListenerClass(
        listenerClass: Class<*>,
        oaid: String?,
        vaid: String?,
        aaid: String?,
    ) {
        if (!hookedMsaListenerClasses.add(listenerClass)) return
        listenerClass.hook {
            listOf("OnSupport", "onSupport").forEach { cbName ->
                runCatching {
                    injectMember {
                        method { name = cbName }.all()
                        beforeHook {
                            for (i in args.indices) {
                                val arg = args[i] ?: continue
                                if (arg is Boolean && oaid != null) {
                                    args[i] = true
                                    continue
                                }
                                val supplierIface = arg.javaClass.interfaces.firstOrNull {
                                    it.simpleName == "IdSupplier"
                                } ?: continue
                                args[i] = wrapIdSupplier(arg, supplierIface, oaid, vaid, aaid)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun wrapIdSupplier(
        delegate: Any,
        supplierInterface: Class<*>,
        oaid: String?,
        vaid: String?,
        aaid: String?,
    ): Any = runCatching {
        Proxy.newProxyInstance(
            supplierInterface.classLoader,
            arrayOf(supplierInterface),
        ) { _, method, mArgs ->
            when (method.name) {
                "getOAID" -> oaid ?: method.invoke(delegate, *(mArgs ?: emptyArray()))
                "getVAID" -> vaid ?: method.invoke(delegate, *(mArgs ?: emptyArray()))
                "getAAID" -> aaid ?: method.invoke(delegate, *(mArgs ?: emptyArray()))
                "isSupported" -> if (oaid != null) true else method.invoke(delegate, *(mArgs ?: emptyArray()))
                "isLimited" -> if (oaid != null) false else method.invoke(delegate, *(mArgs ?: emptyArray()))
                else -> method.invoke(delegate, *(mArgs ?: emptyArray()))
            }
        }
    }.getOrDefault(delegate)

    private fun PackageParam.hookOptionalMethods(
        className: String,
        replacements: Map<String, String?>,
    ) {
        val active = replacements.filterValues { it != null }
        if (active.isEmpty()) return
        val cls = className.toClassOrNull() ?: return
        cls.hook {
            active.forEach { (methodName, spoofedValue) ->
                runCatching {
                    injectMember {
                        method { name = methodName }.all()
                        beforeHook {
                            if (spoofedValue != null) {
                                result = spoofedValue
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * 2. ContentProvider 通道（vivo `com.vivo.vms.IdProvider`、魅族 `com.meizu.flyme.openidsdk`、努比亚 `cn.nubia.identity`）。
     */
    private fun PackageParam.hookVendorContentResolvers(
        oaid: String?,
        vaid: String?,
        aaid: String?,
    ) {
        ContentResolver::class.java.hook {
            runCatching {
                injectMember {
                    method { name = "query" }.all()
                    beforeHook {
                        val uri = args.firstOrNull() as? Uri ?: return@beforeHook
                        val authority = uri.authority ?: return@beforeHook
                        when (authority) {
                            "com.vivo.vms.IdProvider" -> {
                                val seg = uri.pathSegments?.getOrNull(1).orEmpty()
                                val value = when {
                                    seg.equals("OAID", ignoreCase = true) -> oaid
                                    seg.startsWith("VAID", ignoreCase = true) -> vaid
                                    seg.startsWith("AAID", ignoreCase = true) -> aaid
                                    seg.equals("OAIDSTATUS", ignoreCase = true) && oaid != null -> "0"
                                    else -> null
                                } ?: return@beforeHook
                                result = MatrixCursor(arrayOf("value"), 1).apply {
                                    addRow(arrayOf<Any?>(value))
                                }
                            }
                            "com.meizu.flyme.openidsdk" -> {
                                val typeArg = (args.getOrNull(3) as? Array<*>)
                                    ?.firstOrNull() as? String ?: "oaid"
                                val value = when {
                                    typeArg.equals("oaid", ignoreCase = true) -> oaid
                                    typeArg.equals("vaid", ignoreCase = true) -> vaid
                                    typeArg.equals("aaid", ignoreCase = true) -> aaid
                                    else -> null
                                } ?: return@beforeHook
                                result = MatrixCursor(arrayOf("value", "code", "expired"), 1).apply {
                                    addRow(arrayOf<Any?>(value, 1000, Long.MAX_VALUE))
                                }
                            }
                        }
                    }
                }
            }

            runCatching {
                injectMember {
                    method { name = "call" }.all()
                    beforeHook {
                        val isNubia = args.any { arg ->
                            (arg is Uri && arg.authority == "cn.nubia.identity") ||
                                arg == "cn.nubia.identity"
                        }
                        if (!isNubia) return@beforeHook
                        val methodName = args.filterIsInstance<String>()
                            .firstOrNull { it.startsWith("get") } ?: return@beforeHook
                        val value = when {
                            methodName.contains("OAID", ignoreCase = true) -> oaid
                            methodName.contains("VAID", ignoreCase = true) -> vaid
                            methodName.contains("AAID", ignoreCase = true) -> aaid
                            else -> null
                        } ?: return@beforeHook
                        result = Bundle().apply {
                            putInt("code", 0)
                            putString("id", value)
                        }
                    }
                }
            }
        }
    }

    /**
     * 3. 通用 AIDL Binder 通道（华为 HMS、荣耀、OPPO/OnePlus/Realme、三星、联想/Moto ZUI、华硕、酷派、中兴/MSA、Freeme）。
     * 通过拦截 `ServiceConnection.onServiceConnected` 并按远程 `IBinder.interfaceDescriptor` 精确包裹，
     * 既不替换 `ServiceConnection` 实例（从而 100% 兼容 `unbindService`），也不依赖任何厂商本地 SDK 类名。
     */
    private fun PackageParam.hookVendorBinderConnections(
        oaid: String?,
        vaid: String?,
        aaid: String?,
    ) {
        val param = this
        ContextWrapper::class.java.hook {
            listOf("bindService", "bindServiceAsUser", "bindIsolatedService").forEach { mName ->
                runCatching {
                    injectMember {
                        method { name = mName }.all()
                        beforeHook {
                            val conn = args.firstOrNull { it is ServiceConnection } as? ServiceConnection
                                ?: return@beforeHook
                            with(param) {
                                ensureServiceConnectionHooked(conn.javaClass, oaid, vaid, aaid)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun PackageParam.ensureServiceConnectionHooked(
        connClass: Class<*>,
        oaid: String?,
        vaid: String?,
        aaid: String?,
    ) {
        val declaring = generateSequence<Class<*>>(connClass) { it.superclass }
            .firstOrNull { cls ->
                runCatching {
                    cls.getDeclaredMethod(
                        "onServiceConnected",
                        ComponentName::class.java,
                        IBinder::class.java,
                    )
                }.isSuccess
            } ?: return

        if (!hookedConnClasses.add(declaring)) return

        declaring.hook {
            runCatching {
                injectMember {
                    method {
                        name = "onServiceConnected"
                        paramCount = 2
                    }
                    beforeHook {
                        val binder = args.getOrNull(1) as? IBinder ?: return@beforeHook
                        if (binder is OaidBinderProxy) return@beforeHook
                        val descriptor = runCatching { binder.interfaceDescriptor }.getOrNull()
                            ?: return@beforeHook
                        if (descriptor in OAID_SERVICE_DESCRIPTORS) {
                            args[1] = OaidBinderProxy(binder, descriptor, oaid, vaid, aaid)
                        }
                    }
                }
            }
        }
    }

    private class OaidBinderProxy(
        private val delegate: IBinder,
        private val descriptor: String,
        private val oaid: String?,
        private val vaid: String?,
        private val aaid: String?,
    ) : Binder() {

        override fun getInterfaceDescriptor(): String = descriptor
        override fun queryLocalInterface(descriptor: String): IInterface? = null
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
                reply?.writeString(descriptor)
                return true
            }

            if (reply != null && handleSpoofTransact(code, data, reply)) {
                return true
            }

            data.setDataPosition(0)
            return delegate.transact(code, data, reply, flags)
        }

        private fun handleSpoofTransact(code: Int, data: Parcel, reply: Parcel): Boolean =
            runCatching {
                val tx = code - IBinder.FIRST_CALL_TRANSACTION + 1
                when (descriptor) {
                    DESC_HMS_OAID -> when (tx) {
                        1 -> replyString(data, reply, oaid)
                        2 -> if (oaid != null) replyBool(data, reply, false) else false
                        else -> false
                    }

                    DESC_HONOR_OAID -> {
                        if (oaid == null || tx !in 1..3) return false
                        data.setDataPosition(0)
                        data.enforceInterface(descriptor)
                        val callback = data.readStrongBinder() ?: return false
                        dispatchHonorCallback(callback, oaid)
                        reply.writeNoException()
                        true
                    }

                    DESC_HEYTAP_OPENID, DESC_OPLUS_STDID -> {
                        if (tx != 1) return false
                        data.setDataPosition(0)
                        data.enforceInterface(descriptor)
                        data.readString() // pkgName
                        data.readString() // sign
                        val idType = data.readString().orEmpty()
                        val target = when {
                            idType.equals("OUID", ignoreCase = true) ||
                                idType.equals("GUID", ignoreCase = true) -> oaid
                            idType.equals("DUID", ignoreCase = true) -> vaid
                            idType.equals("AUID", ignoreCase = true) -> aaid
                            else -> null
                        } ?: return false
                        reply.writeNoException()
                        reply.writeString(target)
                        true
                    }

                    DESC_SAMSUNG_DID -> when (tx) {
                        1 -> replyString(data, reply, oaid)
                        2 -> replyString(data, reply, vaid)
                        3 -> replyString(data, reply, aaid)
                        else -> false
                    }

                    DESC_ZUI_DID -> when (tx) {
                        1 -> replyString(data, reply, oaid)
                        3 -> if (oaid != null) replyBool(data, reply, true) else false
                        4 -> replyString(data, reply, vaid)
                        5 -> replyString(data, reply, aaid)
                        else -> false
                    }

                    DESC_ASUS_DID -> when (tx) {
                        1 -> if (oaid != null) replyBool(data, reply, true) else false
                        3 -> replyString(data, reply, oaid)
                        4 -> replyString(data, reply, vaid)
                        5 -> replyString(data, reply, aaid)
                        else -> false
                    }

                    DESC_COOLPAD_DID -> when (tx) {
                        2 -> replyString(data, reply, oaid)
                        3 -> replyString(data, reply, vaid)
                        4 -> replyString(data, reply, aaid)
                        else -> false
                    }

                    DESC_MSA_DID -> when (tx) {
                        1, 6 -> if (oaid != null) replyBool(data, reply, true) else false
                        2 -> if (oaid != null) replyBool(data, reply, false) else false
                        3 -> replyString(data, reply, oaid)
                        4 -> replyString(data, reply, vaid)
                        5 -> replyString(data, reply, aaid)
                        else -> false
                    }

                    DESC_FREEME_DID -> when (tx) {
                        1 -> if (oaid != null) replyBool(data, reply, true) else false
                        2 -> replyString(data, reply, aaid)
                        3 -> replyString(data, reply, oaid)
                        4 -> replyString(data, reply, vaid)
                        else -> false
                    }

                    else -> false
                }
            }.getOrDefault(false)

        private fun replyString(data: Parcel, reply: Parcel, value: String?): Boolean {
            if (value == null) return false
            data.setDataPosition(0)
            data.enforceInterface(descriptor)
            reply.writeNoException()
            reply.writeString(value)
            return true
        }

        private fun replyBool(data: Parcel, reply: Parcel, value: Boolean): Boolean {
            data.setDataPosition(0)
            data.enforceInterface(descriptor)
            reply.writeNoException()
            reply.writeInt(if (value) 1 else 0)
            return true
        }

        private fun dispatchHonorCallback(callback: IBinder, spoofedOaid: String) {
            val cbData = Parcel.obtain()
            val cbReply = Parcel.obtain()
            try {
                val bundle = Bundle().apply {
                    putString("oa_id_flag", spoofedOaid)
                    putBoolean("oa_id_limit_state", false)
                }
                cbData.writeInterfaceToken(DESC_HONOR_CALLBACK)
                cbData.writeInt(0)
                cbData.writeInt(1)
                bundle.writeToParcel(cbData, 0)
                callback.transact(IBinder.FIRST_CALL_TRANSACTION + 1, cbData, cbReply, 0)
            } finally {
                cbData.recycle()
                cbReply.recycle()
            }
        }
    }
}
