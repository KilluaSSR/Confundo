package killua.dev.confundo.hooks.delegates

import android.os.SystemClock
import android.text.format.DateFormat
import com.highcapable.yukihookapi.hook.param.PackageParam
import killua.dev.confundo.hooks.HookDelegate
import killua.dev.confundo.hooks.spoof
import killua.dev.confundo.ui.pages.home.FieldKeys

/**
 * 内核版本 (`os.version`) / 开机时间 (`elapsedRealtime`) / 24 小时制 Hook。
 */
object SystemHooks : HookDelegate {

    /**
     * 计算欺骗后的 `elapsedRealtime` 与真实 `elapsedRealtime` 的毫秒差值，
     * 同时保证 `spoofedElapsedRealtime > SystemClock.uptimeMillis() > 0`（不触碰 `uptimeMillis` 单调时钟）。
     */
    fun computeBootOffsetMs(fields: Map<String, String>): Long {
        val bootTime = fields.spoof(FieldKeys.BOOT_TIME)?.toLongOrNull() ?: return 0L
        val realElapsedAtInit = SystemClock.elapsedRealtime()
        val realUptimeAtInit = SystemClock.uptimeMillis()
        val requestedElapsed = (System.currentTimeMillis() - bootTime).coerceAtLeast(1_000L)
        val safeElapsed = maxOf(requestedElapsed, realUptimeAtInit + 60_000L)
        return safeElapsed - realElapsedAtInit
    }

    override fun PackageParam.apply(fields: Map<String, String>) {
        hookKernel(fields)
        hookBootTime(fields)
        hook24Hour(fields)
    }

    private fun PackageParam.hookKernel(fields: Map<String, String>) {
        val kernel = fields.spoof(FieldKeys.KERNEL) ?: return
        System::class.java.hook {
            runCatching {
                injectMember {
                    method { name = "getProperty"; paramCount = 1 }
                    beforeHook {
                        if (args.firstOrNull() == "os.version") result = kernel
                    }
                }
            }
            runCatching {
                injectMember {
                    method { name = "getProperty"; paramCount = 2 }
                    beforeHook {
                        if (args.firstOrNull() == "os.version") result = kernel
                    }
                }
            }
        }
    }

    private fun PackageParam.hookBootTime(fields: Map<String, String>) {
        val bootOffsetMs = computeBootOffsetMs(fields)
        if (bootOffsetMs == 0L) return
        val bootOffsetNs = bootOffsetMs * 1_000_000L

        SystemClock::class.java.hook {
            runCatching {
                injectMember {
                    method { name = "elapsedRealtime"; emptyParam() }
                    afterHook {
                        val real = (result as? Long) ?: return@afterHook
                        result = (real + bootOffsetMs).coerceAtLeast(1_000L)
                    }
                }
            }
            runCatching {
                injectMember {
                    method { name = "elapsedRealtimeNanos"; emptyParam() }
                    afterHook {
                        val real = (result as? Long) ?: return@afterHook
                        result = (real + bootOffsetNs).coerceAtLeast(1_000_000_000L)
                    }
                }
            }
        }
    }

    private fun PackageParam.hook24Hour(fields: Map<String, String>) {
        val is24 = fields.spoof(FieldKeys.IS_24H)?.toBooleanStrictOrNull() ?: return
        DateFormat::class.java.hook {
            runCatching {
                injectMember {
                    method { name = "is24HourFormat" }.all()
                    beforeHook { result = is24 }
                }
            }
        }
    }
}
