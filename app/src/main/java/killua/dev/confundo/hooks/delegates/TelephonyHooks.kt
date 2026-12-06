package killua.dev.confundo.hooks.delegates

import com.highcapable.yukihookapi.hook.param.PackageParam
import killua.dev.confundo.hooks.HookDelegate
import killua.dev.confundo.hooks.spoof
import killua.dev.confundo.ui.pages.home.FieldKeys

object TelephonyHooks : HookDelegate {

    override fun PackageParam.apply(fields: Map<String, String>) {
        val tmClass = "android.telephony.TelephonyManager".toClassOrNull() ?: return
        val subInfoClass = "android.telephony.SubscriptionInfo".toClassOrNull()

        val deviceId = fields.spoof(FieldKeys.DEVICE_ID) ?: fields.spoof(FieldKeys.IMEI)
        val imei = fields.spoof(FieldKeys.IMEI) ?: fields.spoof(FieldKeys.DEVICE_ID)
        val simOperator = fields.spoof(FieldKeys.NETWORK_OPERATOR)
        val simOperatorName = fields.spoof(FieldKeys.NETWORK_OPERATOR_NAME)
        val carrierId = simOperator?.let(::carrierIdFor)

        tmClass.hook {
            deviceId?.let { value ->
                try {
                    injectMember { method { name = "getDeviceId" }; afterHook { result = value } }
                } catch (_: NoSuchMethodError) {
                } catch (_: Exception) {
                }
                try {
                    injectMember { method { name = "getDeviceId"; param(Int::class.java) }; afterHook { result = value } }
                } catch (_: NoSuchMethodError) {
                } catch (_: Exception) {
                }
            }

            imei?.let { value ->
                try {
                    injectMember { method { name = "getImei" }; afterHook { result = value } }
                } catch (_: NoSuchMethodError) {
                } catch (_: Exception) {
                }
                try {
                    injectMember { method { name = "getImei"; param(Int::class.java) }; afterHook { result = value } }
                } catch (_: NoSuchMethodError) {
                } catch (_: Exception) {
                }
            }

            fields.spoof(FieldKeys.MEID)?.let { meid ->
                try {
                    injectMember { method { name = "getMeid" }; afterHook { result = meid } }
                } catch (_: NoSuchMethodError) {
                } catch (_: Exception) {
                }
                try {
                    injectMember { method { name = "getMeid"; param(Int::class.java) }; afterHook { result = meid } }
                } catch (_: NoSuchMethodError) {
                } catch (_: Exception) {
                }
            }

            fields.spoof(FieldKeys.IMSI)?.let { imsi ->
                try {
                    injectMember { method { name = "getSubscriberId" }; afterHook { result = imsi } }
                } catch (_: NoSuchMethodError) {
                } catch (_: Exception) {
                }
                try {
                    injectMember { method { name = "getSubscriberId"; param(Int::class.java) }; afterHook { result = imsi } }
                } catch (_: NoSuchMethodError) {
                } catch (_: Exception) {
                }
            }

            fields.spoof(FieldKeys.PHONE_NUMBER)?.let { phone ->
                try {
                    injectMember { method { name = "getLine1Number" }; afterHook { result = phone } }
                } catch (_: NoSuchMethodError) {
                } catch (_: Exception) {
                }
                try {
                    injectMember { method { name = "getLine1Number"; param(Int::class.java) }; afterHook { result = phone } }
                } catch (_: NoSuchMethodError) {
                } catch (_: Exception) {
                }
            }

            fields.spoof(FieldKeys.ICCID)?.let { iccid ->
                try {
                    injectMember { method { name = "getSimSerialNumber" }; afterHook { result = iccid } }
                } catch (_: NoSuchMethodError) {
                } catch (_: Exception) {
                }
                try {
                    injectMember { method { name = "getSimSerialNumber"; param(Int::class.java) }; afterHook { result = iccid } }
                } catch (_: NoSuchMethodError) {
                } catch (_: Exception) {
                }
            }

            fields.spoof(FieldKeys.NETWORK_COUNTRY)?.let { country ->
                try {
                    injectMember { method { name = "getNetworkCountryIso" }; afterHook { result = country } }
                } catch (_: NoSuchMethodError) {
                } catch (_: Exception) {
                }
                try {
                    injectMember { method { name = "getNetworkCountryIso"; param(Int::class.java) }; afterHook { result = country } }
                } catch (_: NoSuchMethodError) {
                } catch (_: Exception) {
                }
            }

            fields.spoof(FieldKeys.NETWORK_OPERATOR)?.let { operator ->
                try {
                    injectMember { method { name = "getNetworkOperator" }; afterHook { result = operator } }
                } catch (_: NoSuchMethodError) {
                } catch (_: Exception) {
                }
                try {
                    injectMember { method { name = "getNetworkOperator"; param(Int::class.java) }; afterHook { result = operator } }
                } catch (_: NoSuchMethodError) {
                } catch (_: Exception) {
                }
            }

            fields.spoof(FieldKeys.NETWORK_OPERATOR_NAME)?.let { operatorName ->
                try {
                    injectMember { method { name = "getNetworkOperatorName" }; afterHook { result = operatorName } }
                } catch (_: NoSuchMethodError) {
                } catch (_: Exception) {
                }
                try {
                    injectMember {
                        method { name = "getNetworkOperatorName"; param(Int::class.java) }
                        afterHook { result = operatorName }
                    }
                } catch (_: NoSuchMethodError) {
                } catch (_: Exception) {
                }
            }

            fields.spoof(FieldKeys.SIM_COUNTRY)?.let { simCountry ->
                try {
                    injectMember { method { name = "getSimCountryIso" }; afterHook { result = simCountry } }
                } catch (_: NoSuchMethodError) {
                } catch (_: Exception) {
                }
                try {
                    injectMember { method { name = "getSimCountryIso"; param(Int::class.java) }; afterHook { result = simCountry } }
                } catch (_: NoSuchMethodError) {
                } catch (_: Exception) {
                }
            }

            simOperator?.let { operator ->
                try {
                    injectMember { method { name = "getSimOperator" }; afterHook { result = operator } }
                } catch (_: NoSuchMethodError) {
                } catch (_: Exception) {
                }
                try {
                    injectMember { method { name = "getSimOperator"; param(Int::class.java) }; afterHook { result = operator } }
                } catch (_: NoSuchMethodError) {
                } catch (_: Exception) {
                }
            }

            simOperatorName?.let { operatorName ->
                try {
                    injectMember { method { name = "getSimOperatorName" }; afterHook { result = operatorName } }
                } catch (_: NoSuchMethodError) {
                } catch (_: Exception) {
                }
                try {
                    injectMember {
                        method { name = "getSimOperatorName"; param(Int::class.java) }
                        afterHook { result = operatorName }
                    }
                } catch (_: NoSuchMethodError) {
                } catch (_: Exception) {
                }
                try {
                    injectMember { method { name = "getSimCarrierIdName" }; afterHook { result = operatorName } }
                } catch (_: NoSuchMethodError) {
                } catch (_: Exception) {
                }
            }

            carrierId?.let { id ->
                try {
                    injectMember { method { name = "getSimCarrierId" }; afterHook { result = id } }
                } catch (_: NoSuchMethodError) {
                } catch (_: Exception) {
                }
                try {
                    injectMember { method { name = "getSimSpecificCarrierId" }; afterHook { result = id } }
                } catch (_: NoSuchMethodError) {
                } catch (_: Exception) {
                }
            }

            val hasSimSpoof = listOf(
                FieldKeys.NETWORK_OPERATOR,
                FieldKeys.NETWORK_OPERATOR_NAME,
                FieldKeys.SIM_COUNTRY,
                FieldKeys.IMSI,
                FieldKeys.ICCID,
                FieldKeys.PHONE_NUMBER,
            ).any { fields.spoof(it) != null }
            if (hasSimSpoof) {
                runCatching {
                    injectMember {
                        method { name = "getSimState"; emptyParam() }
                        beforeHook { result = android.telephony.TelephonyManager.SIM_STATE_READY }
                    }
                }
                runCatching {
                    injectMember {
                        method { name = "getSimState"; param(Int::class.java) }
                        afterHook {
                            val slot = args.firstOrNull() as? Int ?: 0
                            if (slot == 0) result = android.telephony.TelephonyManager.SIM_STATE_READY
                        }
                    }
                }
                runCatching {
                    injectMember {
                        method { name = "hasIccCard"; emptyParam() }
                        beforeHook { result = true }
                    }
                }
                runCatching {
                    injectMember {
                        method { name = "hasIccCard"; param(Int::class.java) }
                        afterHook {
                            val slot = args.firstOrNull() as? Int ?: 0
                            if (slot == 0) result = true
                        }
                    }
                }
                listOf("getPhoneCount", "getActiveModemCount").forEach { countMethod ->
                    runCatching {
                        injectMember {
                            method { name = countMethod; emptyParam() }
                            afterHook {
                                val cur = result as? Int ?: 0
                                if (cur < 1) result = 1
                            }
                        }
                    }
                }
            }
        }

        if (listOf(
                FieldKeys.NETWORK_OPERATOR,
                FieldKeys.NETWORK_OPERATOR_NAME,
                FieldKeys.SIM_COUNTRY,
                FieldKeys.IMSI,
                FieldKeys.ICCID,
                FieldKeys.PHONE_NUMBER,
            ).any { fields.spoof(it) != null }
        ) {
            "android.telephony.SubscriptionManager".toClassOrNull()?.hook {
                runCatching {
                    injectMember {
                        method { name = "getActiveSubscriptionInfoCount"; emptyParam() }
                        afterHook {
                            val cur = result as? Int ?: 0
                            if (cur < 1) result = 1
                        }
                    }
                }
            }
        }

        subInfoClass?.hook {
            fields.spoof(FieldKeys.PHONE_NUMBER)?.let { phone ->
                try {
                    injectMember { method { name = "getNumber" }; afterHook { result = phone } }
                } catch (_: NoSuchMethodError) {
                } catch (_: Exception) {
                }
            }

            fields.spoof(FieldKeys.ICCID)?.let { iccid ->
                try {
                    injectMember { method { name = "getIccId" }; afterHook { result = iccid } }
                } catch (_: NoSuchMethodError) {
                } catch (_: Exception) {
                }
            }

            fields.spoof(FieldKeys.NETWORK_OPERATOR_NAME)?.let { carrierName ->
                try {
                    injectMember { method { name = "getCarrierName" }; afterHook { result = carrierName } }
                } catch (_: NoSuchMethodError) {
                } catch (_: Exception) {
                }
            }
        }
    }

    /** AOSP carrier_list.textpb 中的 canonical carrier id。 */
    private fun carrierIdFor(numeric: String): Int = when (numeric) {
        "46000" -> 1435
        "46001" -> 1436
        "46011" -> 2237
        "310260" -> 1
        "310410" -> 1187
        "44010" -> 850
        "44020" -> 1894
        "45005" -> 1891
        "46692" -> 1884
        "52501" -> 31
        "23410" -> 1492
        "26201" -> 3
        else -> -1
    }
}
