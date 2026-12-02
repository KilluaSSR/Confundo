package killua.dev.confundo.hooks.delegates

import android.os.Bundle
import com.highcapable.yukihookapi.hook.param.PackageParam
import killua.dev.confundo.hooks.HookDelegate
import killua.dev.confundo.hooks.spoof
import killua.dev.confundo.ui.pages.home.FieldKeys

object PhoneProcessHooks : HookDelegate {

    private val serviceClasses = listOf(
        "com.android.phone.PhoneInterfaceManager",
        "com.android.internal.telephony.PhoneSubInfoController",
    )

    private val methodFields = listOf(
        "getDeviceId" to FieldKeys.DEVICE_ID,
        "getDeviceIdWithFeature" to FieldKeys.DEVICE_ID,
        "getDeviceIdForPhone" to FieldKeys.DEVICE_ID,
        "getImeiForSlot" to FieldKeys.IMEI,
        "getImeiForSubscriber" to FieldKeys.IMEI,
        "getMeidForSlot" to FieldKeys.MEID,
        "getLine1Number" to FieldKeys.PHONE_NUMBER,
        "getLine1NumberForDisplay" to FieldKeys.PHONE_NUMBER,
        "getLine1NumberForSubscriber" to FieldKeys.PHONE_NUMBER,
        "getIccSerialNumber" to FieldKeys.ICCID,
        "getIccSerialNumberWithFeature" to FieldKeys.ICCID,
        "getIccSerialNumberForSubscriber" to FieldKeys.ICCID,
        "getNetworkCountryIsoForPhone" to FieldKeys.NETWORK_COUNTRY,
    )

    override fun PackageParam.apply(fields: Map<String, String>) {
        val param = this
        serviceClasses.forEach { className ->
            val clazz = className.toClassOrNull() ?: return@forEach
            clazz.hook {
                methodFields.forEach { (methodName, fieldKey) ->
                    runCatching {
                        injectMember {
                            method { name = methodName }.all()
                            afterHook {
                                if (hasThrowable == true || result !is String) return@afterHook
                                val caller = with(SystemCaller) { param.callerFields() } ?: return@afterHook
                                resolve(caller, fieldKey)?.let { result = it }
                            }
                        }
                    }
                }

                runCatching {
                    injectMember {
                        method { name = "getAllCellInfo" }.all()
                        afterHook {
                            if (hasThrowable == true) return@afterHook
                            val caller = with(SystemCaller) { param.callerFields() } ?: return@afterHook
                            if (caller.spoof(FieldKeys.CELL_INFO) == null) return@afterHook
                            val list = WirelessAndPeripheralHooks.buildSyntheticCellInfoList(caller)
                            result = SystemServerHooks.wrapListForReturnType(list, method.returnType)
                        }
                    }
                }

                runCatching {
                    injectMember {
                        method { name = "getCellLocation" }.all()
                        afterHook {
                            if (hasThrowable == true) return@afterHook
                            val caller = with(SystemCaller) { param.callerFields() } ?: return@afterHook
                            if (caller.spoof(FieldKeys.CELL_INFO) == null) return@afterHook
                            val retName = method.returnType.name
                            when {
                                retName.contains("CellIdentity") -> {
                                    WirelessAndPeripheralHooks.buildSyntheticCellIdentityLte(caller)
                                        ?.let { result = it }
                                }
                                method.returnType == Bundle::class.java -> {
                                    WirelessAndPeripheralHooks.buildLegacyCellLocationBundle(caller)
                                        ?.let { result = it }
                                }
                            }
                        }
                    }
                }

                runCatching {
                    injectMember {
                        method { name = "getNeighboringCellInfo" }.all()
                        afterHook {
                            if (hasThrowable == true) return@afterHook
                            val caller = with(SystemCaller) { param.callerFields() } ?: return@afterHook
                            if (caller.spoof(FieldKeys.CELL_INFO) == null) return@afterHook
                            result = SystemServerHooks.wrapListForReturnType(
                                emptyList<Any>(),
                                method.returnType,
                            )
                        }
                    }
                }
            }
        }
    }

    private fun resolve(fields: Map<String, String>, key: String): String? = when (key) {
        FieldKeys.DEVICE_ID -> fields.spoof(FieldKeys.DEVICE_ID) ?: fields.spoof(FieldKeys.IMEI)
        FieldKeys.IMEI -> fields.spoof(FieldKeys.IMEI) ?: fields.spoof(FieldKeys.DEVICE_ID)
        else -> fields.spoof(key)
    }
}
