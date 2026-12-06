package killua.dev.confundo.hooks.delegates

import android.content.pm.PackageInfo
import com.highcapable.yukihookapi.hook.param.PackageParam
import killua.dev.confundo.hooks.HookDelegate
import killua.dev.confundo.hooks.spoof
import killua.dev.confundo.ui.pages.home.FieldKeys

/**
 * Google 广告 ID / GMS 版本 / Play Store 版本 Hook。
 */
object GoogleHooks : HookDelegate {

    private const val PKG_GMS = "com.google.android.gms"
    private const val PKG_VENDING = "com.android.vending"
    private const val FLAGS_CLASS = "android.content.pm.PackageManager\$PackageInfoFlags"

    override fun PackageParam.apply(fields: Map<String, String>) {
        adIdHook(fields)
        val gms = fields.spoof(FieldKeys.GMS_VERSION)
        val play = fields.spoof(FieldKeys.PLAY_STORE_VERSION)
        val installSource = fields.spoof(FieldKeys.INSTALL_SOURCE)
        if (gms != null || play != null || installSource != null) {
            packageVersionAndInstallSourceHook(gms, play, installSource)
        }
    }

    private fun PackageParam.adIdHook(fields: Map<String, String>) {
        val adId = fields.spoof(FieldKeys.GOOGLE_AD_ID) ?: return
        "com.google.android.gms.ads.identifier.AdvertisingIdClient\$Info".toClassOrNull()?.hook {
            try {
                injectMember {
                    method { name = "getId" }
                    afterHook { result = adId }
                }
            } catch (_: NoSuchMethodError) {}
        }
    }

    private fun PackageParam.packageVersionAndInstallSourceHook(
        gmsVersion: String?,
        playVersion: String?,
        installSource: String?,
    ) {
        val pm = "android.app.ApplicationPackageManager".toClassOrNull() ?: return
        val hasFlagsClass = FLAGS_CLASS.toClassOrNull() != null
        val selfPkg = packageName

        fun applyVersion(pi: PackageInfo, version: String) {
            @Suppress("DEPRECATION")
            val realCode = pi.longVersionCode
            val derived = version.replace(Regex("[^0-9]"), "").take(9).toLongOrNull() ?: 0L
            val code = maxOf(derived, realCode)
            pi.versionName = version
            pi.longVersionCode = code
            @Suppress("DEPRECATION")
            pi.versionCode = code.toInt()
        }

        fun YukiAfter(pkgName: String?, result: Any?) {
            val pi = result as? PackageInfo ?: return
            when (pkgName) {
                PKG_GMS -> gmsVersion?.let { applyVersion(pi, it) }
                PKG_VENDING -> playVersion?.let { applyVersion(pi, it) }
            }
        }

        pm.hook {
            if (gmsVersion != null || playVersion != null) {
                try {
                    injectMember {
                        method { name = "getPackageInfo"; param(String::class.java, Int::class.java) }
                        afterHook { YukiAfter(args[0] as? String, result) }
                    }
                } catch (_: NoSuchMethodError) {}

                if (hasFlagsClass) {
                    try {
                        injectMember {
                            method { name = "getPackageInfo"; param(String::class.java, FLAGS_CLASS) }
                            afterHook { YukiAfter(args[0] as? String, result) }
                        }
                    } catch (_: NoSuchMethodError) {}
                }
            }

            if (installSource != null) {
                runCatching {
                    injectMember {
                        method { name = "getInstallerPackageName"; paramCount = 1 }
                        beforeHook {
                            val target = args.firstOrNull() as? String
                            if (target == null || target == selfPkg) {
                                result = installSource
                            }
                        }
                    }
                }
                runCatching {
                    injectMember {
                        method { name = "getInstallSourceInfo"; paramCount = 1 }
                        afterHook {
                            val target = args.firstOrNull() as? String
                            if (target != null && target != selfPkg) return@afterHook
                            buildInstallSourceInfo(installSource, result)?.let { result = it }
                        }
                    }
                }
            }
        }
    }

    internal fun buildInstallSourceInfo(installer: String, original: Any?): Any? = runCatching {
        val cls = Class.forName("android.content.pm.InstallSourceInfo")
        if (original != null && cls.isInstance(original)) {
            for (fieldName in listOf(
                "mInitiatingPackageName",
                "mInstallingPackageName",
                "mOriginatingPackageName",
                "mUpdateOwnerPackageName",
            )) {
                runCatching {
                    cls.getDeclaredField(fieldName).apply {
                        isAccessible = true
                        set(original, if (fieldName == "mOriginatingPackageName") null else installer)
                    }
                }
            }
            return original
        }
        cls.constructors.firstOrNull { it.parameterCount == 4 }?.let { ctor ->
            ctor.isAccessible = true
            return ctor.newInstance(installer, null, null, installer)
        }
        cls.constructors.firstOrNull { it.parameterCount == 3 }?.let { ctor ->
            ctor.isAccessible = true
            return ctor.newInstance(installer, null, installer)
        }
        original
    }.getOrDefault(original)
}
