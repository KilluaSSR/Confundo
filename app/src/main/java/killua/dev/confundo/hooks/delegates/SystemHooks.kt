package killua.dev.confundo.hooks.delegates

import android.os.SystemClock
import android.text.format.DateFormat
import com.highcapable.yukihookapi.hook.param.PackageParam
import killua.dev.confundo.hooks.HookDelegate
import killua.dev.confundo.hooks.spoof
import killua.dev.confundo.ui.pages.home.FieldKeys

object SystemHooks : HookDelegate {

    /**
     * 计算欺骗后的 `elapsedRealtime` 与真实 `elapsedRealtime` 的毫秒差值，
     * 同时保证 `spoofedElapsedRealtime > SystemClock.uptimeMillis() > 0`。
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
        val bootOffsetMs = computeBootOffsetMs(fields)
        if (bootOffsetMs != 0L) {
            SystemClock::class.java.hook {
                runCatching {
                    injectMember {
                        method { name = "elapsedRealtime"; emptyParam() }
                        afterHook {
                            result = ((result as? Long) ?: 0L) + bootOffsetMs
                        }
                    }
                }
                runCatching {
                    injectMember {
                        method { name = "elapsedRealtimeNanos"; emptyParam() }
                        afterHook {
                            result = ((result as? Long) ?: 0L) + bootOffsetMs * 1_000_000L
                        }
                    }
                }
            }
        }

        fields[FieldKeys.IS_24H]?.toBooleanStrictOrNull()?.let { is24 ->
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
}
