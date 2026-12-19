package killua.dev.confundo.hooks

/**
 * 与 native 层通信的桥接。
 */
object NativeBridge {

    @JvmStatic
    external fun nativeInstall(
        keys: Array<String>,
        values: Array<String>,
        cacheDir: String,
        kernel: String,
        kernelVersion: String,
        cpuCores: Int,
        cpuMaxFreqKhz: Long,
        cpuModel: String,
        memTotalBytes: Long,
        storageTotalBytes: Long,
        storageFreeBytes: Long,
        vulkanDeviceName: String,
        glVendor: String,
        glRenderer: String,
        glVersion: String,
        bootOffsetMs: Long,
        hideVpn: Boolean,
        hideEnvTraces: Boolean,
    ): Boolean

    @JvmStatic
    external fun nativeInstallScreenCaptureBlock(
        cacheDir: String,
        enabled: Boolean,
    ): Boolean
}
