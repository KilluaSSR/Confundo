package killua.dev.confundo.hooks.delegates

import android.app.AppOpsManager
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.location.Location
import android.system.ErrnoException
import android.system.OsConstants
import com.highcapable.yukihookapi.hook.param.PackageParam
import killua.dev.confundo.BuildConfig
import killua.dev.confundo.hooks.HookDelegate
import killua.dev.confundo.ui.pages.home.FieldKeys
import java.io.File

/**
 * 隐藏 Root、Hook 框架、模拟器、云手机/容器、模拟定位与敏感伴生应用痕迹。
 */
object EnvironmentHooks : HookDelegate {

    private const val OPSTR_MOCK_LOCATION = "android:mock_location"
    private const val OP_MOCK_LOCATION = 58

    val SENSITIVE_PACKAGES = setOf(
        BuildConfig.APPLICATION_ID,
        // Root 管理
        "com.topjohnwu.magisk",
        "io.github.vvb2060.magisk",
        "io.github.huskydg.magisk",
        "me.weishu.kernelsu",
        "com.rifsxd.ksunext",
        "me.bmax.apatch",
        "eu.chainfire.supersu",
        "com.noshufou.android.su",
        "com.koushikdutta.superuser",
        "com.thirdparty.superuser",
        // Xposed / Hook / 调试工具
        "org.lsposed.manager",
        "de.robv.android.xposed.installer",
        "org.meowcat.edxposed.manager",
        "com.solohsu.android.edxp.manager",
        "rikka.sui",
        "moe.shizuku.privileged.api",
        "re.frida.server",
        "com.saurik.substrate",
        "com.chelpus.lackypatch",
        "com.guoshi.httpcanary",
        "com.reqable.android",
        // 多开分身与虚拟相机
        "io.va.exposed",
        "io.va.exposed64",
        "com.lbe.parallel.intl",
        "com.parallel.space.lite",
        "com.excelliance.dualaid",
        "dkplugin.pke.nnp",
        "com.andriod.vcam",
        "com.example.vcam",
    )

    private val SENSITIVE_SCHEMES = setOf(
        "cydia",
        "sileo",
        "zbra",
        "filza",
        "magisk",
        "kernelsu",
        "lsposed",
    )

    private val SENSITIVE_EXACT_PATHS = setOf(
        "/sbin/su",
        "/system/bin/su",
        "/system/xbin/su",
        "/system/sbin/su",
        "/vendor/bin/su",
        "/product/bin/su",
        "/odm/bin/su",
        "/system_ext/bin/su",
        "/data/local/xbin/su",
        "/data/local/bin/su",
        "/data/local/su",
        "/su/bin/su",
        "/sbin/magisk",
        "/system/bin/magisk",
        "/data/adb/magisk",
        "/data/adb/ksu",
        "/data/adb/ksud",
        "/data/adb/apd",
        "/data/adb/ap",
        "/data/adb/lspd",
        "/data/adb/riru",
        "/data/adb/modules",
        "/system/app/Superuser.apk",
        "/system/app/SuperSU.apk",
        "/system/framework/XposedBridge.jar",
        "/system/framework/org.lineageos.platform.jar",
        "/system/framework/org.cyanogenmod.platform.jar",
        "/system/framework/org.mokee.platform.jar",
        "/dev/qemu_pipe",
        "/dev/qemu_trace",
        "/dev/socket/qemud",
        "/dev/socket/baseband_genyd",
        "/dev/bstmods",
        "/dev/vboxguest",
        "/dev/vboxuser",
        "/.dockerenv",
        "/acct/docker",
        "/dev/cpuset/docker",
    )

    private val SENSITIVE_PATH_FRAGMENTS = listOf(
        "/magisk",
        "/kernelsu",
        "/apatch",
        "/lsposed",
        "/edxposed",
        "/xposedbridge",
        "/zygisk",
        "/shamiko",
        "/frida",
        "redfinger",
        "haimawan",
        "longene",
        "anbox",
        "nox_property",
        "qemu_pipe",
    )

    private val READONLY_SYSTEM_PREFIXES = listOf(
        "/system",
        "/system_ext",
        "/vendor",
        "/product",
        "/odm",
    )

    fun isSensitivePath(rawPath: String?): Boolean {
        val p = rawPath?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() } ?: return false
        if (p in SENSITIVE_EXACT_PATHS) return true
        if (p.endsWith("/su")) {
            val dir = p.substringBeforeLast('/')
            if (dir.endsWith("/bin") || dir.endsWith("/xbin") || dir.endsWith("/sbin")) return true
        }
        val lower = p.lowercase()
        return SENSITIVE_PATH_FRAGMENTS.any { lower.contains(it) }
    }

    fun isReadOnlySystemPartition(rawPath: String?): Boolean {
        val p = rawPath?.trim()?.trimEnd('/') ?: return false
        return READONLY_SYSTEM_PREFIXES.any { prefix ->
            p == prefix || p.startsWith("$prefix/")
        }
    }

    override fun PackageParam.apply(fields: Map<String, String>) {
        val hideEnv = fields[FieldKeys.HIDE_ENV_TRACES]?.toBooleanStrictOrNull() == true
        val adbOff = fields[FieldKeys.ADB_ENABLED]?.toBooleanStrictOrNull() == false
        if (!hideEnv && !adbOff) return

        val selfPkg = packageName
        if (adbOff || hideEnv) {
            appInfo.flags = appInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE.inv()
        }

        if (!hideEnv) return

        hookFileAndPosixProbes()
        hookShellSuExecution()
        hookMockLocationSignals()
        hookSensitivePackagesAndSchemes(selfPkg)
    }

    private fun PackageParam.hookFileAndPosixProbes() {
        File::class.java.hook {
            listOf("exists", "isFile", "isDirectory", "canRead", "canExecute").forEach { m ->
                runCatching {
                    injectMember {
                        method { name = m; emptyParam() }
                        beforeHook {
                            val f = instanceOrNull as? File ?: return@beforeHook
                            if (isSensitivePath(f.path)) result = false
                        }
                    }
                }
            }
            runCatching {
                injectMember {
                    method { name = "canWrite"; emptyParam() }
                    beforeHook {
                        val f = instanceOrNull as? File ?: return@beforeHook
                        if (isSensitivePath(f.path) || isReadOnlySystemPartition(f.path)) {
                            result = false
                        }
                    }
                }
            }
        }

        val osClasses = listOfNotNull(
            "android.system.Os".toClassOrNull(),
            "libcore.io.Posix".toClassOrNull(),
            "libcore.io.ForwardingOs".toClassOrNull(),
        )
        osClasses.forEach { cls ->
            cls.hook {
                listOf("stat", "lstat").forEach { fn ->
                    runCatching {
                        injectMember {
                            method { name = fn; paramCount = 1 }
                            beforeHook {
                                val p = args.firstOrNull() as? String ?: return@beforeHook
                                if (isSensitivePath(p)) {
                                    throw ErrnoException(fn, OsConstants.ENOENT)
                                }
                            }
                        }
                    }
                }
                runCatching {
                    injectMember {
                        method { name = "access"; paramCount = 2 }
                        beforeHook {
                            val p = args.firstOrNull() as? String ?: return@beforeHook
                            val mode = args.getOrNull(1) as? Int ?: 0
                            if (isSensitivePath(p)) {
                                throw ErrnoException("access", OsConstants.ENOENT)
                            }
                            if ((mode and OsConstants.W_OK) != 0 && isReadOnlySystemPartition(p)) {
                                throw ErrnoException("access", OsConstants.EROFS)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun PackageParam.hookShellSuExecution() {
        fun isSuProbeCommand(tokens: List<String>): Boolean {
            if (tokens.isEmpty()) return false
            val joined = tokens.joinToString(" ").lowercase()
            val first = tokens.first().substringAfterLast('/').lowercase()
            if (first in setOf("su", "magisk", "ksud", "apd")) return true
            if ((first == "which" || first == "type" || first == "command") &&
                tokens.drop(1).any { it.substringAfterLast('/').lowercase() in setOf("su", "magisk", "busybox") }
            ) {
                return true
            }
            if (first == "busybox" && joined.contains("which") && joined.contains("su")) return true
            if ((first == "sh" || first == "bash") &&
                (joined.contains("which su") || joined.contains("command -v su") || Regex("""\bsu\b""").containsMatchIn(joined))
            ) {
                return true
            }
            return false
        }

        ProcessBuilder::class.java.hook {
            runCatching {
                injectMember {
                    method { name = "start"; emptyParam() }
                    beforeHook {
                        val pb = instanceOrNull as? ProcessBuilder ?: return@beforeHook
                        val cmd = pb.command() ?: return@beforeHook
                        if (isSuProbeCommand(cmd)) {
                            pb.command(listOf("/system/bin/sh", "-c", "exit 1"))
                        }
                    }
                }
            }
        }

        Runtime::class.java.hook {
            runCatching {
                injectMember {
                    method { name = "exec" }.all()
                    beforeHook {
                        val first = args.firstOrNull() ?: return@beforeHook
                        when (first) {
                            is String -> {
                                val tokens = first.trim().split(Regex("\\s+"))
                                if (isSuProbeCommand(tokens)) {
                                    args[0] = "/system/bin/false"
                                }
                            }
                            is Array<*> -> {
                                val tokens = first.filterIsInstance<String>()
                                if (isSuProbeCommand(tokens)) {
                                    args[0] = arrayOf("/system/bin/sh", "-c", "exit 1")
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun PackageParam.hookMockLocationSignals() {
        AppOpsManager::class.java.hook {
            listOf("checkOp", "checkOpNoThrow", "unsafeCheckOp", "unsafeCheckOpNoThrow").forEach { fn ->
                runCatching {
                    injectMember {
                        method { name = fn }.all()
                        beforeHook {
                            val op = args.firstOrNull()
                            if (op == OPSTR_MOCK_LOCATION || op == OP_MOCK_LOCATION) {
                                result = AppOpsManager.MODE_ERRORED
                            }
                        }
                    }
                }
            }
        }

        Location::class.java.hook {
            listOf("isFromMockProvider", "isMock").forEach { fn ->
                runCatching {
                    injectMember {
                        method { name = fn; emptyParam() }
                        beforeHook { result = false }
                    }
                }
            }
        }
    }

    private fun PackageParam.hookSensitivePackagesAndSchemes(selfPkg: String) {
        val pmCls = "android.app.ApplicationPackageManager".toClassOrNull() ?: return
        pmCls.hook {
            listOf("getPackageInfo", "getApplicationInfo", "getPackageGids", "getLaunchIntentForPackage").forEach { fn ->
                runCatching {
                    injectMember {
                        method { name = fn }.all()
                        beforeHook {
                            val pkg = args.firstOrNull() as? String ?: return@beforeHook
                            if (pkg != selfPkg && pkg in SENSITIVE_PACKAGES) {
                                if (fn == "getLaunchIntentForPackage") {
                                    result = null
                                } else {
                                    throw PackageManager.NameNotFoundException(pkg)
                                }
                            }
                        }
                        afterHook {
                            when (val r = result) {
                                is PackageInfo -> if (r.packageName == selfPkg) {
                                    r.applicationInfo?.let { ai ->
                                        ai.flags = ai.flags and ApplicationInfo.FLAG_DEBUGGABLE.inv()
                                    }
                                }
                                is ApplicationInfo -> if (r.packageName == selfPkg) {
                                    r.flags = r.flags and ApplicationInfo.FLAG_DEBUGGABLE.inv()
                                }
                            }
                        }
                    }
                }
            }

            runCatching {
                injectMember {
                    method { name = "getInstalledPackages" }.all()
                    afterHook {
                        @Suppress("UNCHECKED_CAST")
                        val list = result as? List<PackageInfo> ?: return@afterHook
                        result = list.filterNot { it.packageName != selfPkg && it.packageName in SENSITIVE_PACKAGES }
                    }
                }
            }

            runCatching {
                injectMember {
                    method { name = "getInstalledApplications" }.all()
                    afterHook {
                        @Suppress("UNCHECKED_CAST")
                        val list = result as? List<ApplicationInfo> ?: return@afterHook
                        result = list.filterNot { it.packageName != selfPkg && it.packageName in SENSITIVE_PACKAGES }
                    }
                }
            }

            listOf("queryIntentActivities", "queryIntentServices").forEach { fn ->
                runCatching {
                    injectMember {
                        method { name = fn }.all()
                        beforeHook {
                            val intent = args.firstOrNull() as? Intent ?: return@beforeHook
                            val scheme = intent.data?.scheme?.lowercase()
                            val targetPkg = intent.`package` ?: intent.component?.packageName
                            if ((scheme != null && scheme in SENSITIVE_SCHEMES) ||
                                (targetPkg != null && targetPkg != selfPkg && targetPkg in SENSITIVE_PACKAGES)
                            ) {
                                result = emptyList<ResolveInfo>()
                            }
                        }
                        afterHook {
                            @Suppress("UNCHECKED_CAST")
                            val list = result as? List<ResolveInfo> ?: return@afterHook
                            result = list.filterNot { ri ->
                                val p = ri.activityInfo?.packageName ?: ri.serviceInfo?.packageName
                                p != null && p != selfPkg && p in SENSITIVE_PACKAGES
                            }
                        }
                    }
                }
            }

            runCatching {
                injectMember {
                    method { name = "resolveActivity" }.all()
                    beforeHook {
                        val intent = args.firstOrNull() as? Intent ?: return@beforeHook
                        val scheme = intent.data?.scheme?.lowercase()
                        val targetPkg = intent.`package` ?: intent.component?.packageName
                        if ((scheme != null && scheme in SENSITIVE_SCHEMES) ||
                            (targetPkg != null && targetPkg != selfPkg && targetPkg in SENSITIVE_PACKAGES)
                        ) {
                            result = null
                        }
                    }
                }
            }
        }
    }
}
