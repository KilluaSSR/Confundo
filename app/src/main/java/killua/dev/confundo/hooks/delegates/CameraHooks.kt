package killua.dev.confundo.hooks.delegates

import android.graphics.Rect
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.util.Size
import android.util.SizeF
import com.highcapable.yukihookapi.hook.param.PackageParam
import killua.dev.confundo.hooks.HookDelegate
import killua.dev.confundo.hooks.spoof
import killua.dev.confundo.ui.pages.home.FieldKeys

/**
 * Camera2 相机硬件规格伪装与外置/虚拟摄像头屏蔽。
 *
 * 仅覆写 `CameraCharacteristics` 中的 CMOS 物理尺寸、像素阵列、等效焦距与光圈元数据，
 */
object CameraHooks : HookDelegate {

    data class LensSpec(
        val pixelWidth: Int,
        val pixelHeight: Int,
        val physicalWidthMm: Float,
        val physicalHeightMm: Float,
        val focalLengths: FloatArray,
        val apertures: FloatArray,
    )

    data class ParsedCameraSpecs(
        val back: LensSpec?,
        val front: LensSpec?,
    )

    fun parseCameraSpecs(raw: String?): ParsedCameraSpecs? {
        val text = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        var back: LensSpec? = null
        var front: LensSpec? = null
        text.split(';').forEach { entry ->
            val kv = entry.trim().split(':', limit = 2)
            if (kv.size != 2) return@forEach
            val role = kv[0].trim().lowercase()
            val spec = parseSingleLens(kv[1].trim()) ?: return@forEach
            when (role) {
                "back", "rear" -> back = spec
                "front" -> front = spec
            }
        }
        if (back == null && front == null) return null
        return ParsedCameraSpecs(back = back, front = front)
    }

    private fun parseSingleLens(body: String): LensSpec? {
        val parts = body.split('|')
        if (parts.size < 4) return null
        val px = parts[0].lowercase().split('x')
        val pw = px.getOrNull(0)?.trim()?.toIntOrNull()?.coerceIn(640, 20000) ?: return null
        val ph = px.getOrNull(1)?.trim()?.toIntOrNull()?.coerceIn(480, 20000) ?: return null
        val mm = parts[1].lowercase().split('x')
        val mw = mm.getOrNull(0)?.trim()?.toFloatOrNull()?.coerceIn(1.0f, 36.0f) ?: return null
        val mh = mm.getOrNull(1)?.trim()?.toFloatOrNull()?.coerceIn(1.0f, 36.0f) ?: return null
        val focals = parts[2].split(',').mapNotNull { it.trim().toFloatOrNull() }.toFloatArray()
            .takeIf { it.isNotEmpty() } ?: floatArrayOf(4.75f)
        val apertures = parts[3].split(',').mapNotNull { it.trim().toFloatOrNull() }.toFloatArray()
            .takeIf { it.isNotEmpty() } ?: floatArrayOf(1.8f)
        return LensSpec(pw, ph, mw, mh, focals, apertures)
    }

    override fun PackageParam.apply(fields: Map<String, String>) {
        val parsed = parseCameraSpecs(fields.spoof(FieldKeys.CAMERA_SPEC))
        val hideEnv = fields[FieldKeys.HIDE_ENV_TRACES]?.toBooleanStrictOrNull() == true
        if (parsed == null && !hideEnv) return

        // 1. 屏蔽 LENS_FACING_EXTERNAL (USB 采集卡 / 虚拟摄像头)
        CameraManager::class.java.hook {
            runCatching {
                injectMember {
                    method { name = "getCameraIdList"; emptyParam() }
                    afterHook {
                        val mgr = instanceOrNull as? CameraManager ?: return@afterHook
                        @Suppress("UNCHECKED_CAST")
                        val ids = result as? Array<String> ?: return@afterHook
                        val filtered = ids.filter { id ->
                            val facing = runCatching {
                                mgr.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING)
                            }.getOrNull()
                            facing != CameraCharacteristics.LENS_FACING_EXTERNAL
                        }.toTypedArray()
                        if (filtered.isNotEmpty()) {
                            result = filtered
                        }
                    }
                }
            }
        }

        if (parsed == null) return

        val spoofedKeys = setOf(
            CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE,
            CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE,
            CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE,
            CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS,
            CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES,
        )
        val inInternalLookup = ThreadLocal.withInitial { false }

        CameraCharacteristics::class.java.hook {
            runCatching {
                injectMember {
                    method { name = "get"; paramCount = 1 }
                    afterHook {
                        if (inInternalLookup.get() == true) return@afterHook
                        val key = args.firstOrNull() as? CameraCharacteristics.Key<*> ?: return@afterHook
                        if (key !in spoofedKeys) return@afterHook
                        val chars = instanceOrNull as? CameraCharacteristics ?: return@afterHook
                        val facing = try {
                            inInternalLookup.set(true)
                            chars.get(CameraCharacteristics.LENS_FACING)
                        } finally {
                            inInternalLookup.set(false)
                        }
                        val spec = when (facing) {
                            CameraCharacteristics.LENS_FACING_BACK -> parsed.back
                            CameraCharacteristics.LENS_FACING_FRONT -> parsed.front
                            else -> null
                        } ?: return@afterHook

                        when (key) {
                            CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE ->
                                result = SizeF(spec.physicalWidthMm, spec.physicalHeightMm)
                            CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE ->
                                result = Size(spec.pixelWidth, spec.pixelHeight)
                            CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE ->
                                result = Rect(0, 0, spec.pixelWidth, spec.pixelHeight)
                            CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS ->
                                result = spec.focalLengths.clone()
                            CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES ->
                                result = spec.apertures.clone()
                        }
                    }
                }
            }
        }
    }
}
