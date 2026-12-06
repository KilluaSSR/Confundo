package killua.dev.confundo.hooks.delegates

import android.os.StatFs
import com.highcapable.yukihookapi.hook.param.PackageParam
import killua.dev.confundo.hooks.HookDelegate
import killua.dev.confundo.hooks.spoof
import killua.dev.confundo.ui.pages.home.FieldKeys
import java.io.File

object HardwareHooks : HookDelegate {
    private const val BLOCK_SIZE = 4096L

    override fun PackageParam.apply(fields: Map<String, String>) {
        CPUHooks(fields)
        MemoryHooks(fields)
        StorageHooks(fields)
    }

    private fun PackageParam.CPUHooks(fields: Map<String, String>) {
        val cpuCores = fields.spoof(FieldKeys.CPU_CORES)?.toIntOrNull()?.takeIf { it > 0 }
        if (cpuCores != null) {
            Runtime.getRuntime().javaClass.hook {
                try {
                    injectMember {
                        method { name = "availableProcessors" }
                        afterHook { result = cpuCores }
                    }
                } catch (_: NoSuchMethodError) {}
            }

            // Java 层回退：过滤 /sys/devices/system/cpu/cpuN 目录枚举与 possible/present/online 范围文件
            val cpuDirPath = "/sys/devices/system/cpu"
            val cpuNodeRegex = Regex("^cpu(\\d+)$")
            File::class.java.hook {
                runCatching {
                    injectMember {
                        method { name = "list"; emptyParam() }
                        afterHook {
                            val dir = instanceOrNull as? File ?: return@afterHook
                            if (dir.path != cpuDirPath) return@afterHook
                            @Suppress("UNCHECKED_CAST")
                            val names = result as? Array<String> ?: return@afterHook
                            result = names.filter { entry ->
                                val idx = cpuNodeRegex.matchEntire(entry)?.groupValues?.getOrNull(1)?.toIntOrNull()
                                idx == null || idx < cpuCores
                            }.toTypedArray()
                        }
                    }
                }
                runCatching {
                    injectMember {
                        method { name = "listFiles" }.all()
                        afterHook {
                            val dir = instanceOrNull as? File ?: return@afterHook
                            if (dir.path != cpuDirPath) return@afterHook
                            @Suppress("UNCHECKED_CAST")
                            val files = result as? Array<File> ?: return@afterHook
                            result = files.filter { file ->
                                val idx = cpuNodeRegex.matchEntire(file.name)?.groupValues?.getOrNull(1)?.toIntOrNull()
                                idx == null || idx < cpuCores
                            }.toTypedArray()
                        }
                    }
                }
            }

            val cpuRangeContent = if (cpuCores <= 1) "0\n" else "0-${cpuCores - 1}\n"
            val cpuRangePaths = setOf(
                "/sys/devices/system/cpu/possible",
                "/sys/devices/system/cpu/present",
                "/sys/devices/system/cpu/online",
            )
            "libcore.io.IoBridge".toClassOrNull()?.hook {
                runCatching {
                    injectMember {
                        method { name = "open" }.all()
                        beforeHook {
                            val p = args.firstOrNull() as? String ?: return@beforeHook
                            if (p in cpuRangePaths) {
                                val tmp = File.createTempFile("cfd_cpurange_", null).apply {
                                    deleteOnExit()
                                    writeText(cpuRangeContent)
                                }
                                args[0] = tmp.absolutePath
                            }
                        }
                    }
                }
            }
        }
    }

    private fun PackageParam.MemoryHooks(fields: Map<String, String>) {
        val ram = fields.spoof(FieldKeys.RAM) ?: return
        val ramGb = ram.replace(Regex("[^0-9.]"), "").toDoubleOrNull() ?: return
        val totalMem = (ramGb * 1024 * 1024 * 1024).toLong()

        "android.app.ActivityManager".toClassOrNull()?.hook {
            try {
                injectMember {
                    method {
                        name = "getMemoryInfo"
                        param("android.app.ActivityManager\$MemoryInfo")
                    }
                    afterHook {
                        val info = args[0] as? android.app.ActivityManager.MemoryInfo ?: return@afterHook
                        val origTotal = info.totalMem
                        val availRatio = if (origTotal > 0L) {
                            (info.availMem.toDouble() / origTotal.toDouble()).coerceIn(0.22, 0.68)
                        } else {
                            0.45
                        }
                        info.totalMem = totalMem
                        info.availMem = (totalMem * availRatio).toLong().coerceIn(
                            64L * 1024 * 1024,
                            (totalMem * 85L) / 100L,
                        )
                        info.threshold = (totalMem / 10L).coerceAtLeast(64L * 1024 * 1024)
                        info.lowMemory = info.availMem <= info.threshold
                    }
                }
            } catch (_: NoSuchMethodError) {}
        }
    }

    private fun PackageParam.StorageHooks(fields: Map<String, String>) {
        val storage = fields.spoof(FieldKeys.STORAGE) ?: return
        val sizeGb = storage.replace(Regex("[^0-9.]"), "").toDoubleOrNull() ?: return
        val usedPercentStr = fields.spoof(FieldKeys.STORAGE_USED_PERCENT)
        val usedPercent = usedPercentStr?.replace(Regex("[^0-9.]"), "")?.toDoubleOrNull()?.coerceIn(0.0, 100.0) ?: 0.0
        val totalBytes = (sizeGb * 1000 * 1000 * 1000).toLong()
        val freeBytes = (totalBytes * ((100.0 - usedPercent) / 100.0)).toLong()

        val blockCount = totalBytes / BLOCK_SIZE
        val freeBlocks = freeBytes / BLOCK_SIZE

        StatFs::class.java.hook {
            try {
                injectMember {
                    method { name = "getTotalBytes" }
                    afterHook { result = totalBytes }
                }
            } catch (_: NoSuchMethodError) {}
            try {
                injectMember {
                    method { name = "getFreeBytes" }
                    afterHook { result = freeBytes }
                }
            } catch (_: NoSuchMethodError) {}
            try {
                injectMember {
                    method { name = "getAvailableBytes" }
                    afterHook { result = freeBytes }
                }
            } catch (_: NoSuchMethodError) {}
            try {
                injectMember {
                    method { name = "getBlockCountLong" }
                    afterHook { result = blockCount }
                }
            } catch (_: NoSuchMethodError) {}
            try {
                injectMember {
                    method { name = "getBlockSizeLong" }
                    afterHook { result = BLOCK_SIZE }
                }
            } catch (_: NoSuchMethodError) {}
            try {
                injectMember {
                    method { name = "getFreeBlocksLong" }
                    afterHook { result = freeBlocks }
                }
            } catch (_: NoSuchMethodError) {}
            try {
                injectMember {
                    method { name = "getAvailableBlocksLong" }
                    afterHook { result = freeBlocks }
                }
            } catch (_: NoSuchMethodError) {}
        }

        File::class.java.hook {
            try {
                injectMember {
                    method { name = "getTotalSpace" }
                    afterHook {
                        val path = instance<File>().path
                        if (shouldSpoofStoragePath(path)) {
                            result = totalBytes
                        }
                    }
                }
            } catch (_: NoSuchMethodError) {}
            try {
                injectMember {
                    method { name = "getFreeSpace" }
                    afterHook {
                        val path = instance<File>().path
                        if (shouldSpoofStoragePath(path)) {
                            result = freeBytes
                        }
                    }
                }
            } catch (_: NoSuchMethodError) {}
            try {
                injectMember {
                    method { name = "getUsableSpace" }
                    afterHook {
                        val path = instance<File>().path
                        if (shouldSpoofStoragePath(path)) {
                            result = freeBytes
                        }
                    }
                }
            } catch (_: NoSuchMethodError) {}
        }

        "android.app.usage.StorageStatsManager".toClassOrNull()?.hook {
            try {
                injectMember {
                    method { name = "getTotalBytes"; paramCount = 1 }
                    afterHook { result = totalBytes }
                }
                injectMember {
                    method { name = "getFreeBytes"; paramCount = 1 }
                    afterHook { result = freeBytes }
                }
            } catch (_: NoSuchMethodError) {}
        }
    }

    private fun shouldSpoofStoragePath(path: String): Boolean {
        return path.startsWith("/storage/emulated/") ||
                path.startsWith("/storage/") ||
                path.startsWith("/data/")
    }
}
