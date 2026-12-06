package killua.dev.confundo.data

data class DeviceProfile(
    val brand: String,
    val manufacturer: String,
    val model: String,
    val device: String,
    val product: String,
    val hardware: String,
    /** 兼容的 RAM 选项（GB），用于在合理范围内抖动。 */
    val ramOptionsGb: List<Int>,
    /** 兼容的 ROM 选项（GB）。 */
    val romOptionsGb: List<Int>,
    val cpuCores: Int,
    /** Android 大版本号字符串，如 "14"。 */
    val androidVersion: String,
    /** 对应的 SDK_INT。必须与 [androidVersion] 匹配。 */
    val sdkInt: Int,
    /** 与 SDK 年代相符的内核版本池。 */
    val kernelOptions: List<String>,
    val refreshRates: List<Int>,
    val glRenderer: String,
    val glVendor: String,
    val openglVersion: String,
    val sensorVendor: String,
    /** 基带版本串；为空时按型号自动生成。 */
    val radio: String = "",
    /** ro.boot.baseband；为空时按硬件/品牌推导。 */
    val baseband: String = "",
    /** CPU 最大频率 (MHz)；0 表示随机生成。 */
    val maxFreqMhz: Int = 0,
    /** 传感器目标数量；0 表示随机生成。 */
    val sensorCount: Int = 0,
    /** 相机 CMOS 硬件规格描述；为空时按品牌型号派生。 */
    val cameraSpec: String = "",
) {
    fun buildFingerprint(buildId: String, incremental: String): String =
        "$brand/$product/$device:$androidVersion/$buildId/$incremental:user/release-keys"

    fun defaultCameraSpec(): String = cameraSpec.ifBlank {
        when {
            model.contains("Pixel 9") -> "back:8160x6120|9.80x7.35|6.90,2.23,18.00|1.68,1.70,2.80;front:4032x3024|4.80x3.60|2.45|2.20"
            model.contains("Pixel 8") -> "back:8160x6120|9.60x7.20|6.90,2.00|1.68,2.20;front:3840x2880|3.84x2.88|2.60|2.20"
            model.contains("Pixel 7") -> "back:8160x6120|9.60x7.20|6.81,2.22|1.85,2.20;front:3840x2880|3.92x2.94|2.65|2.20"
            model.contains("SM-S928") || model.contains("SM-S918") -> "back:8160x6120|9.80x7.35|6.30,2.20,7.90,19.40|1.70,2.20,2.40,3.40;front:4000x3000|4.48x3.36|3.20|2.20"
            hardware.startsWith("mt") -> "back:8192x6144|8.80x6.60|6.78,2.15,14.20|1.75,2.20,2.60;front:6528x4896|5.22x3.92|3.10|2.40"
            glRenderer.contains("750") || glRenderer.contains("740") -> "back:8192x6144|9.20x6.90|6.72,2.18,12.50|1.62,2.20,2.00;front:6528x4896|5.12x3.84|3.05|2.00"
            else -> "back:8000x6000|6.40x4.80|4.75,1.95|1.88,2.20;front:4608x3456|3.68x2.76|2.85|2.40"
        }
    }
}

object DeviceProfiles {

    val all: List<DeviceProfile> = listOf(
        DeviceProfile(
            brand = "google", manufacturer = "Google",
            model = "Pixel 9 Pro", device = "caiman", product = "caiman", hardware = "zuma",
            ramOptionsGb = listOf(16), romOptionsGb = listOf(128, 256, 512),
            cpuCores = 8, androidVersion = "15", sdkInt = 35,
            kernelOptions = listOf("6.1.75", "6.1.90"),
            refreshRates = listOf(120), glRenderer = "Mali-G715-Immortalis MC12",
            glVendor = "ARM", openglVersion = "OpenGL ES 3.2", sensorVendor = "STMicroelectronics",
        ),
        DeviceProfile(
            brand = "google", manufacturer = "Google",
            model = "Pixel 8", device = "shiba", product = "shiba", hardware = "zuma",
            ramOptionsGb = listOf(8), romOptionsGb = listOf(128, 256),
            cpuCores = 8, androidVersion = "14", sdkInt = 34,
            kernelOptions = listOf("5.15.137", "5.15.148"),
            refreshRates = listOf(120), glRenderer = "Mali-G715-Immortalis MC10",
            glVendor = "ARM", openglVersion = "OpenGL ES 3.2", sensorVendor = "STMicroelectronics",
        ),
        DeviceProfile(
            brand = "samsung", manufacturer = "samsung",
            model = "SM-S928B", device = "e3q", product = "e3qxeea", hardware = "qcom",
            ramOptionsGb = listOf(12), romOptionsGb = listOf(256, 512, 1024),
            cpuCores = 8, androidVersion = "14", sdkInt = 34,
            kernelOptions = listOf("5.15.137", "5.15.149"),
            refreshRates = listOf(120), glRenderer = "Adreno (TM) 750",
            glVendor = "Qualcomm", openglVersion = "OpenGL ES 3.2", sensorVendor = "STMicroelectronics",
        ),
        DeviceProfile(
            brand = "samsung", manufacturer = "samsung",
            model = "SM-S918B", device = "dm3q", product = "dm3qxeea", hardware = "qcom",
            ramOptionsGb = listOf(8, 12), romOptionsGb = listOf(256, 512),
            cpuCores = 8, androidVersion = "14", sdkInt = 34,
            kernelOptions = listOf("5.15.94", "5.15.137"),
            refreshRates = listOf(120), glRenderer = "Adreno (TM) 740",
            glVendor = "Qualcomm", openglVersion = "OpenGL ES 3.2", sensorVendor = "STMicroelectronics",
        ),
        DeviceProfile(
            brand = "Xiaomi", manufacturer = "Xiaomi",
            model = "24031PN0DC", device = "shennong", product = "shennong", hardware = "qcom",
            ramOptionsGb = listOf(12, 16), romOptionsGb = listOf(256, 512),
            cpuCores = 8, androidVersion = "14", sdkInt = 34,
            kernelOptions = listOf("5.15.123", "5.15.149"),
            refreshRates = listOf(120), glRenderer = "Adreno (TM) 750",
            glVendor = "Qualcomm", openglVersion = "OpenGL ES 3.2", sensorVendor = "Bosch",
        ),
        DeviceProfile(
            brand = "OnePlus", manufacturer = "OnePlus",
            model = "PJD110", device = "OP5929L1", product = "PJD110", hardware = "qcom",
            ramOptionsGb = listOf(12, 16), romOptionsGb = listOf(256, 512),
            cpuCores = 8, androidVersion = "14", sdkInt = 34,
            kernelOptions = listOf("5.15.137", "6.1.57"),
            refreshRates = listOf(120), glRenderer = "Adreno (TM) 750",
            glVendor = "Qualcomm", openglVersion = "OpenGL ES 3.2", sensorVendor = "Bosch",
        ),
        DeviceProfile(
            brand = "vivo", manufacturer = "vivo",
            model = "V2324A", device = "PD2324", product = "PD2324", hardware = "mt6989",
            ramOptionsGb = listOf(12, 16), romOptionsGb = listOf(256, 512),
            cpuCores = 8, androidVersion = "14", sdkInt = 34,
            kernelOptions = listOf("5.15.137", "6.1.57"),
            refreshRates = listOf(120), glRenderer = "Mali-G720-Immortalis MC12",
            glVendor = "ARM", openglVersion = "OpenGL ES 3.2", sensorVendor = "TDK-Invensense",
        ),
        DeviceProfile(
            brand = "OPPO", manufacturer = "OPPO",
            model = "PHZ110", device = "OP5D2F", product = "PHZ110", hardware = "mt6989",
            ramOptionsGb = listOf(12, 16), romOptionsGb = listOf(256, 512),
            cpuCores = 8, androidVersion = "14", sdkInt = 34,
            kernelOptions = listOf("5.15.137", "6.1.57"),
            refreshRates = listOf(120), glRenderer = "Mali-G720-Immortalis MC12",
            glVendor = "ARM", openglVersion = "OpenGL ES 3.2", sensorVendor = "Bosch",
        ),
        DeviceProfile(
            brand = "samsung", manufacturer = "samsung",
            model = "SM-S711B", device = "r11q", product = "r11qxeea", hardware = "qcom",
            ramOptionsGb = listOf(8), romOptionsGb = listOf(128, 256),
            cpuCores = 8, androidVersion = "13", sdkInt = 33,
            kernelOptions = listOf("5.10.177", "5.10.198"),
            refreshRates = listOf(120), glRenderer = "Adreno (TM) 730",
            glVendor = "Qualcomm", openglVersion = "OpenGL ES 3.2", sensorVendor = "STMicroelectronics",
        ),
        DeviceProfile(
            brand = "Xiaomi", manufacturer = "Xiaomi",
            model = "2210132C", device = "fuxi", product = "fuxi", hardware = "qcom",
            ramOptionsGb = listOf(8, 12), romOptionsGb = listOf(128, 256),
            cpuCores = 8, androidVersion = "13", sdkInt = 33,
            kernelOptions = listOf("5.15.78", "5.15.94"),
            refreshRates = listOf(120), glRenderer = "Adreno (TM) 740",
            glVendor = "Qualcomm", openglVersion = "OpenGL ES 3.2", sensorVendor = "Bosch",
        ),
        DeviceProfile(
            brand = "motorola", manufacturer = "motorola",
            model = "moto g84 5G", device = "bangkk", product = "bangkk_retail", hardware = "qcom",
            ramOptionsGb = listOf(8, 12), romOptionsGb = listOf(128, 256),
            cpuCores = 8, androidVersion = "14", sdkInt = 34,
            kernelOptions = listOf("5.4.210", "5.10.149"),
            refreshRates = listOf(120), glRenderer = "Adreno (TM) 619",
            glVendor = "Qualcomm", openglVersion = "OpenGL ES 3.2", sensorVendor = "Bosch",
        ),
        DeviceProfile(
            brand = "google", manufacturer = "Google",
            model = "Pixel 7", device = "panther", product = "panther", hardware = "gs201",
            ramOptionsGb = listOf(8), romOptionsGb = listOf(128, 256),
            cpuCores = 8, androidVersion = "13", sdkInt = 33,
            kernelOptions = listOf("5.10.157", "5.10.177"),
            refreshRates = listOf(90), glRenderer = "Mali-G710 MC10",
            glVendor = "ARM", openglVersion = "OpenGL ES 3.2", sensorVendor = "STMicroelectronics",
        ),
    )

    fun random(): DeviceProfile {
        require(all.isNotEmpty()) { "DeviceProfiles is empty" }
        return all.random()
    }
}
