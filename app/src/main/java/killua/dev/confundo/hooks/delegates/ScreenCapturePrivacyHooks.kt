package killua.dev.confundo.hooks.delegates

import android.app.Activity
import android.content.ComponentName
import android.content.ContentResolver
import android.content.ContextWrapper
import android.content.IntentFilter
import android.database.ContentObserver
import android.hardware.display.DisplayManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.media.MediaRouter
import android.net.Uri
import android.os.Binder
import android.os.IBinder
import android.os.Process
import android.view.Display
import android.view.KeyEvent
import android.view.SurfaceView
import android.view.Window
import android.view.WindowManager
import com.highcapable.yukihookapi.hook.param.PackageParam
import java.io.File
import java.lang.reflect.Field
import java.util.Collections
import java.util.Locale
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap

/**
 * 截屏、录屏限制绕过与行为/状态全链路屏蔽（Java + system_server + Native）：
 *
 * - `system_server` 主链路（无需目标应用进入作用域即可覆盖全部用户/系统应用）：
 *   1. `WindowState` / `WindowManagerService`：绕过 `FLAG_SECURE`（`isSecureLocked`、`addWindow`、
 *      `relayoutWindow`、`setAttrs`、`captureDisplay`/`captureLayers`、`setRecentsScreenshotEnabled`）。
 *   2. `ActivityTaskManagerService` / `ActivityClientController` / `ActivityRecord` /
 *      `WindowManagerService.notifyScreenshotListeners`：拦截 Android 14+ 截屏回调注册与分发。
 *   3. `WindowManagerService` / `ScreenRecordingCallbackController`：拦截 Android 15+ 录屏状态查询与回调。
 *   4. `DisplayManagerService`：向受限应用隐藏非自身创建的虚拟显示（`TYPE_VIRTUAL` / `TYPE_WIFI` / `TYPE_OVERLAY`）
 *      并拦截其增删改事件通知。
 *   5. `ContentService`：拦截 `content://media`（含 `userId@media`，排除 `/audio`）的 `ContentObserver` 变更分发，
 *      保留正常相册查询。
 *   6. `MediaProjectionManagerService`：隐藏当前活跃录屏/投屏会话信息与状态监听。
 *   7. `AudioService`（在 `SystemServerHooks.hookAudio` 中协同）：过滤 `REMOTE_SUBMIX` 内录会话。
 *
 * - 应用进程侧（目标应用在作用域内时同步挂载 `Window`/`SurfaceView`/`SurfaceControl` 绕过、
 *   Java `FileObserver`/`ContentObserver`/回调兜底与 Native `inotify`/属性/进程探测屏蔽）。
 */
object ScreenCapturePrivacyHooks {

    private const val SERVICE_ACTIVITY_TASK = "activity_task"
    private const val SERVICE_WINDOW = "window"
    private const val SERVICE_DISPLAY = "display"
    private const val SERVICE_MEDIA_PROJECTION = "media_projection"

    private const val DISPLAY_TYPE_INTERNAL = 1
    private const val DISPLAY_TYPE_WIFI = 3
    private const val DISPLAY_TYPE_OVERLAY = 4
    private const val DISPLAY_TYPE_VIRTUAL = 5
    private const val SCREEN_RECORDING_STATE_NOT_VISIBLE = 0
    private const val SURFACE_CONTROL_SECURE = 0x00000080

    private val CAPTURE_PATH_TOKENS = listOf(
        "screenshot",
        "screen_shot",
        "screen-shot",
        "screenrecord",
        "screen_record",
        "screen-record",
        "screencap",
        "screen_capture",
        "screencapture",
        "screen recording",
        "截屏",
        "录屏",
    )

    private val CAPTURE_DISPLAY_NAME_TOKENS = listOf(
        "screenrecord",
        "screen_record",
        "screenshot",
        "mediaprojection",
        "scrcpy",
        "miracast",
        "virtualdisplay",
        "presentation",
        "mirror",
        "cast",
    )

    private val CAPTURE_BROADCAST_TOKENS = listOf(
        "screenshot",
        "screen_shot",
        "screen_capture",
        "screencapture",
        "screenrecord",
        "screen_record",
        "media_projection",
    )

    internal val SCREEN_CAPTURE_PROPS = mapOf(
        "init.svc.screenrecord" to "stopped",
        "init.svc.wfdservice" to "stopped",
        "sys.screenrecord.running" to "0",
        "persist.sys.screenrecord" to "0",
        "sys.oplus.screenrecorder" to "0",
        "sys.miui.screenrecorder" to "0",
        "sys.screen_recording" to "0",
        "sys.display.wfd" to "0",
    )

    private val displayInfoBypassTl = ThreadLocal.withInitial { false }
    private val hiddenDisplayOwners = ConcurrentHashMap<Int, Int>()
    private val mediaObservers: MutableSet<Any> =
        Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))
    private val fileObserverPaths = ConcurrentHashMap<Int, String>()

    @Volatile
    private var displayBinderService: Any? = null

    private val displayInfoTypeField: Field? by lazy { findField("android.view.DisplayInfo", "type") }
    private val displayInfoOwnerUidField: Field? by lazy { findField("android.view.DisplayInfo", "ownerUid") }
    private val displayInfoNameField: Field? by lazy { findField("android.view.DisplayInfo", "name") }

    // ---- 1. system_server hooks --------------------------------------------

    fun PackageParam.applySystem() {
        val param = this
        with(SystemServerHooks) {
            whenServiceReady(SERVICE_ACTIVITY_TASK) { clazz ->
                with(param) { hookActivityTaskManager(clazz) }
            }
            whenServiceReady(SERVICE_WINDOW) { clazz ->
                with(param) { hookWindowManager(clazz) }
            }
            whenServiceReady(SERVICE_DISPLAY) { clazz ->
                with(param) { hookDisplayManager(clazz) }
            }
            whenServiceReady(SERVICE_MEDIA_PROJECTION) { clazz ->
                with(param) { hookMediaProjection(clazz) }
            }
        }
        hookWindowStateSecurity()
        hookActivityRecordAndClientController()
        hookScreenRecordingController()
        hookDisplayCallbackRecord()
        hookContentObserverDispatch()
    }

    private fun PackageParam.hookActivityTaskManager(clazz: Class<*>) {
        val param = this
        clazz.hook {
            listOf("registerScreenCaptureObserver", "unregisterScreenCaptureObserver").forEach { m ->
                runCatching {
                    injectMember {
                        method { name = m }.all()
                        beforeHook {
                            val uid = Binder.getCallingUid()
                            if (with(param) { with(SystemCaller) { isScreenCaptureBlockedForUid(uid) } }) {
                                result = null
                            }
                        }
                    }
                }
            }
        }
    }

    private fun PackageParam.hookActivityRecordAndClientController() {
        val param = this
        "com.android.server.wm.ActivityClientController".toClassOrNull()?.hook {
            listOf("registerScreenCaptureObserver", "unregisterScreenCaptureObserver").forEach { m ->
                runCatching {
                    injectMember {
                        method { name = m }.all()
                        beforeHook {
                            val uid = Binder.getCallingUid()
                            if (with(param) { with(SystemCaller) { isScreenCaptureBlockedForUid(uid) } }) {
                                result = null
                            }
                        }
                    }
                }
            }
        }

        "com.android.server.wm.ActivityRecord".toClassOrNull()?.hook {
            runCatching {
                injectMember {
                    method { name = "registerScreenCaptureObserver" }.all()
                    beforeHook {
                        val uid = resolveActivityRecordUid(instanceOrNull) ?: return@beforeHook
                        if (with(param) { with(SystemCaller) { isScreenCaptureBlockedForUid(uid) } }) {
                            result = null
                        }
                    }
                }
            }
            runCatching {
                injectMember {
                    method { name = "getScreenCaptureObservers"; emptyParam() }
                    afterHook {
                        val uid = resolveActivityRecordUid(instanceOrNull) ?: return@afterHook
                        if (with(param) { with(SystemCaller) { isScreenCaptureBlockedForUid(uid) } }) {
                            result = Collections.emptySet<Any>()
                        }
                    }
                }
            }
            runCatching {
                injectMember {
                    method { name = "setRecentsScreenshotEnabled"; paramCount = 1 }
                    beforeHook {
                        if (args.firstOrNull() != false) return@beforeHook
                        val uid = resolveActivityRecordUid(instanceOrNull) ?: return@beforeHook
                        if (with(param) { with(SystemCaller) { isScreenCaptureBlockedForUid(uid) } }) {
                            args[0] = true
                        }
                    }
                }
            }
        }
    }

    private fun PackageParam.hookWindowStateSecurity() {
        val param = this
        "com.android.server.wm.WindowState".toClassOrNull()?.hook {
            runCatching {
                injectMember {
                    method { name = "isSecureLocked"; emptyParam() }
                    afterHook {
                        if (result != true) return@afterHook
                        val uid = resolveWindowStateUid(instanceOrNull) ?: return@afterHook
                        if (with(param) { with(SystemCaller) { isScreenCaptureBlockedForUid(uid) } }) {
                            result = false
                        }
                    }
                }
            }
            runCatching {
                injectMember {
                    method { name = "setAttrs" }.all()
                    beforeHook {
                        val lp = args.firstOrNull { it is WindowManager.LayoutParams } as? WindowManager.LayoutParams
                            ?: return@beforeHook
                        if ((lp.flags and WindowManager.LayoutParams.FLAG_SECURE) == 0) return@beforeHook
                        val uid = resolveWindowStateUid(instanceOrNull) ?: return@beforeHook
                        if (with(param) { with(SystemCaller) { isScreenCaptureBlockedForUid(uid) } }) {
                            lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_SECURE.inv()
                        }
                    }
                }
            }
        }
        "com.android.server.wm.WindowSurfaceController".toClassOrNull()?.hook {
            runCatching {
                injectMember {
                    method { name = "setSecure"; paramCount = 1 }
                    beforeHook {
                        if (args.firstOrNull() != true) return@beforeHook
                        val animator = instanceOrNull?.let { readObjectField(it, "mAnimator") }
                        val win = animator?.let { readObjectField(it, "mWin") }
                        val uid = resolveWindowStateUid(win) ?: return@beforeHook
                        if (with(param) { with(SystemCaller) { isScreenCaptureBlockedForUid(uid) } }) {
                            args[0] = false
                        }
                    }
                }
            }
        }
    }

    private fun PackageParam.hookWindowManager(clazz: Class<*>) {
        val param = this
        clazz.hook {
            runCatching {
                injectMember {
                    method { name = "isSecureLocked" }.all()
                    afterHook {
                        if (result != true) return@afterHook
                        val win = args.firstOrNull() ?: return@afterHook
                        val uid = resolveWindowStateUid(win) ?: return@afterHook
                        if (with(param) { with(SystemCaller) { isScreenCaptureBlockedForUid(uid) } }) {
                            result = false
                        }
                    }
                }
            }
            listOf("addWindow", "relayoutWindow").forEach { m ->
                runCatching {
                    injectMember {
                        method { name = m }.all()
                        beforeHook {
                            val lp = args.firstOrNull { it is WindowManager.LayoutParams } as? WindowManager.LayoutParams
                                ?: return@beforeHook
                            if ((lp.flags and WindowManager.LayoutParams.FLAG_SECURE) == 0) return@beforeHook
                            val uid = args.firstOrNull()?.let { readIntField(it, "mUid") }
                                ?: Binder.getCallingUid()
                            if (with(param) { with(SystemCaller) { isScreenCaptureBlockedForUid(uid) } }) {
                                lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_SECURE.inv()
                            }
                        }
                    }
                }
            }
            listOf("captureDisplay", "captureLayers").forEach { m ->
                runCatching {
                    injectMember {
                        method { name = m }.all()
                        beforeHook {
                            if (!with(param) { with(SystemCaller) { hasAnyScreenCaptureBlockEnabled() } }) {
                                return@beforeHook
                            }
                            for (arg in args) {
                                if (arg != null && arg.javaClass.name.contains("CaptureArgs")) {
                                    setBooleanField(arg, "mCaptureSecureLayers", true)
                                    setBooleanField(arg, "mAllowProtected", true)
                                }
                            }
                        }
                    }
                }
            }
            runCatching {
                injectMember {
                    method { name = "notifyScreenshotListeners" }.all()
                    afterHook {
                        val list = result as? List<*> ?: return@afterHook
                        if (list.isEmpty()) return@afterHook
                        val filtered = list.filterNot { item ->
                            val pkg = (item as? ComponentName)?.packageName ?: return@filterNot false
                            with(param) { with(SystemCaller) { isScreenCaptureBlockedForPkg(pkg) } }
                        }
                        if (filtered.size != list.size) {
                            result = ArrayList(filtered)
                        }
                    }
                }
            }
            runCatching {
                injectMember {
                    method { name = "registerScreenRecordingCallback" }.all()
                    beforeHook {
                        val uid = Binder.getCallingUid()
                        if (with(param) { with(SystemCaller) { isScreenCaptureBlockedForUid(uid) } }) {
                            result = false
                        }
                    }
                }
            }
            runCatching {
                injectMember {
                    method { name = "unregisterScreenRecordingCallback" }.all()
                    beforeHook {
                        val uid = Binder.getCallingUid()
                        if (with(param) { with(SystemCaller) { isScreenCaptureBlockedForUid(uid) } }) {
                            result = null
                        }
                    }
                }
            }
        }
    }

    private fun PackageParam.hookScreenRecordingController() {
        val param = this
        "com.android.server.wm.ScreenRecordingCallbackController".toClassOrNull()?.hook {
            runCatching {
                injectMember {
                    method { name = "register" }.all()
                    beforeHook {
                        val uid = Binder.getCallingUid()
                        if (with(param) { with(SystemCaller) { isScreenCaptureBlockedForUid(uid) } }) {
                            result = false
                        }
                    }
                }
            }
            runCatching {
                injectMember {
                    method { name = "unregister" }.all()
                    beforeHook {
                        val uid = Binder.getCallingUid()
                        if (with(param) { with(SystemCaller) { isScreenCaptureBlockedForUid(uid) } }) {
                            result = null
                        }
                    }
                }
            }
            runCatching {
                injectMember {
                    method { name = "dispatchCallbacks" }.all()
                    beforeHook {
                        val visible = args.firstOrNull { it is Boolean } as? Boolean ?: return@beforeHook
                        if (!visible) return@beforeHook
                        val callbacks = args.firstOrNull { it is MutableList<*> } as? MutableList<*>
                            ?: return@beforeHook
                        val controller = instanceOrNull ?: return@beforeHook
                        val map = readObjectField(controller, "mCallbacks") as? Map<*, *> ?: return@beforeHook
                        for (i in callbacks.indices.reversed()) {
                            val cb = callbacks[i] ?: continue
                            val binder = runCatching {
                                cb.javaClass.getMethod("asBinder").invoke(cb)
                            }.getOrNull() ?: continue
                            val entry = map[binder] ?: continue
                            val uid = readIntField(entry, "mUid") ?: continue
                            if (with(param) { with(SystemCaller) { isScreenCaptureBlockedForUid(uid) } }) {
                                callbacks.removeAt(i)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun PackageParam.hookDisplayManager(clazz: Class<*>) {
        val param = this
        clazz.hook {
            runCatching {
                injectMember {
                    method { name = "getDisplayIds" }.all()
                    afterHook {
                        val svc = instanceOrNull
                        if (svc != null) displayBinderService = svc
                        val uid = Binder.getCallingUid()
                        if (!with(param) { with(SystemCaller) { isScreenCaptureBlockedForUid(uid) } }) {
                            return@afterHook
                        }
                        val ids = result as? IntArray ?: return@afterHook
                        if (ids.size <= 1) return@afterHook
                        val filtered = ids.filter { id ->
                            id == Display.DEFAULT_DISPLAY || !isDisplayHiddenForUid(svc, id, uid)
                        }
                        if (filtered.size != ids.size) {
                            result = filtered.toIntArray()
                        }
                    }
                }
            }
            runCatching {
                injectMember {
                    method { name = "getDisplayInfo"; paramCount = 1 }
                    afterHook {
                        if (displayInfoBypassTl.get() == true) return@afterHook
                        val svc = instanceOrNull
                        if (svc != null) displayBinderService = svc
                        val displayId = args.firstOrNull() as? Int ?: return@afterHook
                        if (displayId == Display.DEFAULT_DISPLAY) return@afterHook
                        val uid = Binder.getCallingUid()
                        if (!with(param) { with(SystemCaller) { isScreenCaptureBlockedForUid(uid) } }) {
                            return@afterHook
                        }
                        val info = result ?: return@afterHook
                        if (inspectAndTrackDisplayInfo(info, displayId, uid)) {
                            result = null
                        }
                    }
                }
            }
        }
    }

    private fun PackageParam.hookDisplayCallbackRecord() {
        val param = this
        "com.android.server.display.DisplayManagerService\$CallbackRecord".toClassOrNull()?.hook {
            runCatching {
                injectMember {
                    method { name = "notifyDisplayEventAsync" }.all()
                    beforeHook {
                        val displayId = args.firstOrNull() as? Int ?: return@beforeHook
                        if (displayId == Display.DEFAULT_DISPLAY) return@beforeHook
                        val record = instanceOrNull ?: return@beforeHook
                        val targetUid = readIntField(record, "mUid") ?: return@beforeHook
                        if (!with(param) { with(SystemCaller) { isScreenCaptureBlockedForUid(targetUid) } }) {
                            return@beforeHook
                        }
                        val svc = displayBinderService ?: runCatching {
                            Class.forName("android.os.ServiceManager")
                                .getDeclaredMethod("checkService", String::class.java)
                                .invoke(null, SERVICE_DISPLAY)
                        }.getOrNull()?.also { displayBinderService = it }
                        val hidden = if (svc != null) {
                            isDisplayHiddenForUid(svc, displayId, targetUid)
                        } else {
                            val cachedOwner = hiddenDisplayOwners[displayId]
                            cachedOwner != null && cachedOwner != targetUid
                        }
                        if (hidden) {
                            result = null
                        }
                    }
                }
            }
        }
    }

    private fun PackageParam.hookContentObserverDispatch() {
        val param = this
        // Android 11+ (API 30+): ContentService$ObserverCollector.collect + dispatch 兜底
        "com.android.server.content.ContentService\$ObserverCollector".toClassOrNull()?.hook {
            runCatching {
                injectMember {
                    method { name = "collect" }.all()
                    beforeHook {
                        val uid = args.getOrNull(1) as? Int ?: return@beforeHook
                        val uri = args.firstOrNull { it is Uri } as? Uri ?: return@beforeHook
                        if (!isMediaCaptureObservationUri(uri)) return@beforeHook
                        if (with(param) { with(SystemCaller) { isScreenCaptureBlockedForUid(uid) } }) {
                            result = null
                        }
                    }
                }
            }
            runCatching {
                injectMember {
                    method { name = "dispatch"; emptyParam() }
                    beforeHook {
                        val collector = instanceOrNull ?: return@beforeHook
                        val collected = readObjectField(collector, "collected") as? MutableMap<*, *>
                            ?: return@beforeHook
                        val it = collected.entries.iterator()
                        while (it.hasNext()) {
                            val (key, value) = it.next()
                            val uid = key?.let { k -> readIntField(k, "uid") } ?: continue
                            if (!with(param) { with(SystemCaller) { isScreenCaptureBlockedForUid(uid) } }) {
                                continue
                            }
                            val uris = value as? MutableList<*> ?: continue
                            uris.removeAll { item -> item is Uri && isMediaCaptureObservationUri(item) }
                            if (uris.isEmpty()) it.remove()
                        }
                    }
                }
            }
        }

        // Android 10 (API 29) 兜底：ObserverNode.collectMyObserversLocked(..., ArrayList<ObserverCall> calls)
        "com.android.server.content.ContentService\$ObserverNode".toClassOrNull()?.hook {
            runCatching {
                injectMember {
                    method { name = "collectMyObserversLocked" }.all()
                    afterHook {
                        val uri = args.firstOrNull { it is Uri } as? Uri ?: return@afterHook
                        if (!isMediaCaptureObservationUri(uri)) return@afterHook
                        val calls = args.lastOrNull() as? MutableList<*> ?: return@afterHook
                        for (i in calls.indices.reversed()) {
                            val call = calls[i] ?: continue
                            val uid = readObserverCallUid(call) ?: continue
                            if (with(param) { with(SystemCaller) { isScreenCaptureBlockedForUid(uid) } }) {
                                calls.removeAt(i)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun PackageParam.hookMediaProjection(clazz: Class<*>) {
        val param = this
        clazz.hook {
            listOf("getActiveProjectionInfo", "addCallback", "removeCallback").forEach { m ->
                runCatching {
                    injectMember {
                        method { name = m }.all()
                        beforeHook {
                            val uid = Binder.getCallingUid()
                            if (with(param) { with(SystemCaller) { isScreenCaptureBlockedForUid(uid) } }) {
                                result = null
                            }
                        }
                    }
                }
            }
        }
    }

    private fun isDisplayHiddenForUid(binderService: Any?, displayId: Int, callingUid: Int): Boolean {
        if (displayId == Display.DEFAULT_DISPLAY) return false
        val info = queryDisplayInfoBypass(binderService, displayId)
        if (info != null) {
            return inspectAndTrackDisplayInfo(info, displayId, callingUid)
        }
        val cachedOwner = hiddenDisplayOwners[displayId]
        return cachedOwner != null && cachedOwner != callingUid
    }

    private fun queryDisplayInfoBypass(service: Any?, displayId: Int): Any? {
        if (service == null) return null
        val prev = displayInfoBypassTl.get() == true
        displayInfoBypassTl.set(true)
        val token = Binder.clearCallingIdentity()
        return try {
            service.javaClass.methods
                .firstOrNull { it.name == "getDisplayInfo" && it.parameterCount == 1 }
                ?.invoke(service, displayId)
        } catch (_: Throwable) {
            null
        } finally {
            Binder.restoreCallingIdentity(token)
            displayInfoBypassTl.set(prev)
        }
    }

    private fun inspectAndTrackDisplayInfo(info: Any, displayId: Int, callingUid: Int): Boolean {
        val type = runCatching { displayInfoTypeField?.getInt(info) }.getOrNull() ?: return false
        val ownerUid = runCatching { displayInfoOwnerUidField?.getInt(info) }.getOrNull() ?: -1
        val name = runCatching { displayInfoNameField?.get(info) as? String }.getOrNull()
        val isCaptureDisplay = isHiddenDisplayDescriptor(type, name)
        if (isCaptureDisplay) {
            if (hiddenDisplayOwners.size > 256) hiddenDisplayOwners.clear()
            hiddenDisplayOwners[displayId] = ownerUid
            return ownerUid != callingUid
        }
        hiddenDisplayOwners.remove(displayId)
        return false
    }

    // ---- 2. In-App Java + Native hooks -------------------------------------

    fun PackageParam.applyInApp(pkg: String) {
        val param = this
        hookFlagSecureInApp(param, pkg)
        hookActivityInApp(param, pkg)
        hookWindowManagerInApp(param, pkg)
        hookDisplayInApp(param, pkg)
        hookContentObserverInApp(param, pkg)
        hookFileObserverInApp(param, pkg)
        hookMediaRouterInApp(param, pkg)
        hookAudioInApp(param, pkg)
        hookSystemPropertiesInApp(param, pkg)
        hookBroadcastReceiverInApp(param, pkg)

        if (with(SystemCaller) { param.isScreenCaptureBlockedForPkg(pkg) }) {
            NativeHooks.applyScreenCaptureBlock(pkg)
        }
    }

    private fun PackageParam.hookFlagSecureInApp(param: PackageParam, pkg: String) {
        Window::class.java.hook {
            runCatching {
                injectMember {
                    method { name = "setFlags"; paramCount = 2 }
                    beforeHook {
                        val flags = args.getOrNull(0) as? Int ?: return@beforeHook
                        if ((flags and WindowManager.LayoutParams.FLAG_SECURE) == 0) return@beforeHook
                        if (with(param) { with(SystemCaller) { isScreenCaptureBlockedForPkg(pkg) } }) {
                            args[0] = flags and WindowManager.LayoutParams.FLAG_SECURE.inv()
                        }
                    }
                }
            }
            runCatching {
                injectMember {
                    method { name = "addFlags"; paramCount = 1 }
                    beforeHook {
                        val flags = args.firstOrNull() as? Int ?: return@beforeHook
                        if ((flags and WindowManager.LayoutParams.FLAG_SECURE) == 0) return@beforeHook
                        if (with(param) { with(SystemCaller) { isScreenCaptureBlockedForPkg(pkg) } }) {
                            args[0] = flags and WindowManager.LayoutParams.FLAG_SECURE.inv()
                        }
                    }
                }
            }
        }

        "android.view.WindowManagerGlobal".toClassOrNull()?.hook {
            listOf("addView", "updateViewLayout").forEach { m ->
                runCatching {
                    injectMember {
                        method { name = m }.all()
                        beforeHook {
                            val lp = args.firstOrNull { it is WindowManager.LayoutParams } as? WindowManager.LayoutParams
                                ?: return@beforeHook
                            if ((lp.flags and WindowManager.LayoutParams.FLAG_SECURE) == 0) return@beforeHook
                            if (with(param) { with(SystemCaller) { isScreenCaptureBlockedForPkg(pkg) } }) {
                                lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_SECURE.inv()
                            }
                        }
                    }
                }
            }
        }

        SurfaceView::class.java.hook {
            runCatching {
                injectMember {
                    method { name = "setSecure"; paramCount = 1 }
                    beforeHook {
                        if (args.firstOrNull() != true) return@beforeHook
                        if (with(param) { with(SystemCaller) { isScreenCaptureBlockedForPkg(pkg) } }) {
                            args[0] = false
                        }
                    }
                }
            }
        }

        "android.view.SurfaceControl\$Transaction".toClassOrNull()?.hook {
            runCatching {
                injectMember {
                    method { name = "setSecure"; paramCount = 2 }
                    beforeHook {
                        if (args.getOrNull(1) != true) return@beforeHook
                        if (with(param) { with(SystemCaller) { isScreenCaptureBlockedForPkg(pkg) } }) {
                            args[1] = false
                        }
                    }
                }
            }
            runCatching {
                injectMember {
                    method { name = "setFlags"; paramCount = 3 }
                    beforeHook {
                        val flags = args.getOrNull(1) as? Int ?: return@beforeHook
                        if ((flags and SURFACE_CONTROL_SECURE) == 0) return@beforeHook
                        if (with(param) { with(SystemCaller) { isScreenCaptureBlockedForPkg(pkg) } }) {
                            args[1] = flags and SURFACE_CONTROL_SECURE.inv()
                        }
                    }
                }
            }
        }

        "android.view.SurfaceControl\$Builder".toClassOrNull()?.hook {
            runCatching {
                injectMember {
                    method { name = "setFlags" }.all()
                    beforeHook {
                        val flags = args.firstOrNull() as? Int ?: return@beforeHook
                        if ((flags and SURFACE_CONTROL_SECURE) == 0) return@beforeHook
                        if (with(param) { with(SystemCaller) { isScreenCaptureBlockedForPkg(pkg) } }) {
                            args[0] = flags and SURFACE_CONTROL_SECURE.inv()
                        }
                    }
                }
            }
            runCatching {
                injectMember {
                    method { name = "setSecure"; paramCount = 1 }
                    beforeHook {
                        if (args.firstOrNull() != true) return@beforeHook
                        if (with(param) { with(SystemCaller) { isScreenCaptureBlockedForPkg(pkg) } }) {
                            args[0] = false
                        }
                    }
                }
            }
        }
    }

    private fun PackageParam.hookActivityInApp(param: PackageParam, pkg: String) {
        Activity::class.java.hook {
            listOf("registerScreenCaptureCallback", "unregisterScreenCaptureCallback").forEach { m ->
                runCatching {
                    injectMember {
                        method { name = m }.all()
                        beforeHook {
                            if (with(param) { with(SystemCaller) { isScreenCaptureBlockedForPkg(pkg) } }) {
                                result = null
                            }
                        }
                    }
                }
            }
            runCatching {
                injectMember {
                    method { name = "setRecentsScreenshotEnabled"; paramCount = 1 }
                    beforeHook {
                        if (args.firstOrNull() != false) return@beforeHook
                        if (with(param) { with(SystemCaller) { isScreenCaptureBlockedForPkg(pkg) } }) {
                            args[0] = true
                        }
                    }
                }
            }
            runCatching {
                injectMember {
                    method { name = "dispatchKeyEvent"; paramCount = 1 }
                    beforeHook {
                        val ev = args.firstOrNull() as? KeyEvent ?: return@beforeHook
                        if (ev.keyCode == KeyEvent.KEYCODE_SYSRQ &&
                            with(param) { with(SystemCaller) { isScreenCaptureBlockedForPkg(pkg) } }
                        ) {
                            result = true
                        }
                    }
                }
            }
        }

        // 兜底：若回调在开启开关前已注册，直接在 Binder Stub 分发口吞掉 onScreenCaptured()
        "android.app.IScreenCaptureObserver\$Stub".toClassOrNull()?.hook {
            runCatching {
                injectMember {
                    method { name = "onTransact"; paramCount = 4 }
                    beforeHook {
                        val code = args.firstOrNull() as? Int ?: return@beforeHook
                        if (code == IBinder.FIRST_CALL_TRANSACTION &&
                            with(param) { with(SystemCaller) { isScreenCaptureBlockedForPkg(pkg) } }
                        ) {
                            result = true
                        }
                    }
                }
            }
        }
    }

    private fun PackageParam.hookWindowManagerInApp(param: PackageParam, pkg: String) {
        listOf(
            "android.view.WindowManagerImpl",
            "android.view.WindowManagerGlobal",
        ).forEach { clsName ->
            clsName.toClassOrNull()?.hook {
                runCatching {
                    injectMember {
                        method { name = "addScreenRecordingCallback" }.all()
                        beforeHook {
                            if (with(param) { with(SystemCaller) { isScreenCaptureBlockedForPkg(pkg) } }) {
                                result = SCREEN_RECORDING_STATE_NOT_VISIBLE
                            }
                        }
                    }
                }
                runCatching {
                    injectMember {
                        method { name = "removeScreenRecordingCallback" }.all()
                        beforeHook {
                            if (with(param) { with(SystemCaller) { isScreenCaptureBlockedForPkg(pkg) } }) {
                                result = null
                            }
                        }
                    }
                }
            }
        }

        // 兜底：若录屏回调在开启开关前已注册，直接拦截 Stub.onTransact
        "android.window.IScreenRecordingCallback\$Stub".toClassOrNull()?.hook {
            runCatching {
                injectMember {
                    method { name = "onTransact"; paramCount = 4 }
                    beforeHook {
                        val code = args.firstOrNull() as? Int ?: return@beforeHook
                        if (code == IBinder.FIRST_CALL_TRANSACTION &&
                            with(param) { with(SystemCaller) { isScreenCaptureBlockedForPkg(pkg) } }
                        ) {
                            result = true
                        }
                    }
                }
            }
        }
    }

    private fun PackageParam.hookDisplayInApp(param: PackageParam, pkg: String) {
        val myUid = Process.myUid()
        "android.hardware.display.DisplayManagerGlobal".toClassOrNull()?.hook {
            runCatching {
                injectMember {
                    method { name = "getDisplayIds" }.all()
                    afterHook {
                        if (!with(param) { with(SystemCaller) { isScreenCaptureBlockedForPkg(pkg) } }) {
                            return@afterHook
                        }
                        val ids = result as? IntArray ?: return@afterHook
                        if (ids.size <= 1) return@afterHook
                        val dmg = instanceOrNull ?: return@afterHook
                        val filtered = ids.filter { id ->
                            id == Display.DEFAULT_DISPLAY || !isDisplayHiddenInApp(dmg, id, myUid)
                        }
                        if (filtered.size != ids.size) {
                            result = filtered.toIntArray()
                        }
                    }
                }
            }
            runCatching {
                injectMember {
                    method { name = "getDisplayInfo"; paramCount = 1 }
                    afterHook {
                        if (displayInfoBypassTl.get() == true) return@afterHook
                        val displayId = args.firstOrNull() as? Int ?: return@afterHook
                        if (displayId == Display.DEFAULT_DISPLAY) return@afterHook
                        if (!with(param) { with(SystemCaller) { isScreenCaptureBlockedForPkg(pkg) } }) {
                            return@afterHook
                        }
                        val info = result ?: return@afterHook
                        if (inspectAndTrackDisplayInfo(info, displayId, myUid)) {
                            result = null
                        }
                    }
                }
            }
            runCatching {
                injectMember {
                    method { name = "handleDisplayEvent" }.all()
                    beforeHook {
                        val displayId = args.firstOrNull() as? Int ?: return@beforeHook
                        if (displayId == Display.DEFAULT_DISPLAY) return@beforeHook
                        if (!with(param) { with(SystemCaller) { isScreenCaptureBlockedForPkg(pkg) } }) {
                            return@beforeHook
                        }
                        val dmg = instanceOrNull
                        if (isDisplayHiddenInApp(dmg, displayId, myUid)) {
                            result = null
                        }
                    }
                }
            }
        }

        DisplayManager::class.java.hook {
            runCatching {
                injectMember {
                    method { name = "getDisplays" }.all()
                    afterHook {
                        if (!with(param) { with(SystemCaller) { isScreenCaptureBlockedForPkg(pkg) } }) {
                            return@afterHook
                        }
                        val arr = result as? Array<*> ?: return@afterHook
                        if (arr.size <= 1) return@afterHook
                        val displays = arr.filterIsInstance<Display>()
                        val filtered = displays.filter { d ->
                            d.displayId == Display.DEFAULT_DISPLAY || !isDisplayObjectHidden(d, myUid)
                        }
                        if (filtered.size != displays.size) {
                            result = filtered.toTypedArray()
                        }
                    }
                }
            }
        }
    }

    private fun isDisplayHiddenInApp(dmg: Any?, displayId: Int, myUid: Int): Boolean {
        if (displayId == Display.DEFAULT_DISPLAY) return false
        if (dmg != null) {
            val prev = displayInfoBypassTl.get() == true
            displayInfoBypassTl.set(true)
            val info = try {
                dmg.javaClass.methods
                    .firstOrNull { it.name == "getDisplayInfo" && it.parameterCount == 1 }
                    ?.invoke(dmg, displayId)
            } catch (_: Throwable) {
                null
            } finally {
                displayInfoBypassTl.set(prev)
            }
            if (info != null) {
                return inspectAndTrackDisplayInfo(info, displayId, myUid)
            }
        }
        val cachedOwner = hiddenDisplayOwners[displayId]
        return cachedOwner != null && cachedOwner != myUid
    }

    private fun isDisplayObjectHidden(display: Display, myUid: Int): Boolean {
        val info = runCatching {
            val f = Display::class.java.getDeclaredField("mDisplayInfo").apply { isAccessible = true }
            f.get(display)
        }.getOrNull() ?: return false
        return inspectAndTrackDisplayInfo(info, display.displayId, myUid)
    }

    private fun PackageParam.hookContentObserverInApp(param: PackageParam, pkg: String) {
        ContentResolver::class.java.hook {
            runCatching {
                injectMember {
                    method { name = "registerContentObserver" }.all()
                    afterHook {
                        val uri = args.firstOrNull() as? Uri ?: return@afterHook
                        if (!isMediaCaptureObservationUri(uri)) return@afterHook
                        val observer = args.firstOrNull { it is ContentObserver } ?: return@afterHook
                        mediaObservers.add(observer)
                    }
                }
            }
        }

        ContentObserver::class.java.hook {
            runCatching {
                injectMember {
                    method { name = "dispatchChange" }.all()
                    beforeHook {
                        if (!with(param) { with(SystemCaller) { isScreenCaptureBlockedForPkg(pkg) } }) {
                            return@beforeHook
                        }
                        var sawUriArg = false
                        for (arg in args) {
                            when (arg) {
                                is Uri -> {
                                    sawUriArg = true
                                    if (isMediaCaptureObservationUri(arg)) {
                                        result = null
                                        return@beforeHook
                                    }
                                }
                                is Collection<*> -> {
                                    val uris = arg.filterIsInstance<Uri>()
                                    if (uris.isNotEmpty()) {
                                        sawUriArg = true
                                        if (uris.any(::isMediaCaptureObservationUri)) {
                                            result = null
                                            return@beforeHook
                                        }
                                    }
                                }
                            }
                        }
                        if (!sawUriArg && instanceOrNull in mediaObservers) {
                            result = null
                        }
                    }
                }
            }
        }
    }

    private fun PackageParam.hookFileObserverInApp(param: PackageParam, pkg: String) {
        "android.os.FileObserver\$ObserverThread".toClassOrNull()?.hook {
            runCatching {
                injectMember {
                    method { name = "startWatching" }.all()
                    afterHook {
                        when (val first = args.firstOrNull()) {
                            is String -> {
                                val wfd = result as? Int ?: return@afterHook
                                if (wfd >= 0) fileObserverPaths[wfd] = first
                            }
                            is List<*> -> {
                                val wfds = result as? IntArray ?: return@afterHook
                                val files = first.filterIsInstance<File>()
                                val count = minOf(wfds.size, files.size)
                                for (i in 0 until count) {
                                    if (wfds[i] >= 0) fileObserverPaths[wfds[i]] = files[i].absolutePath
                                }
                            }
                            is Int -> {
                                when (val second = args.getOrNull(1)) {
                                    is String -> {
                                        val wfd = result as? Int ?: return@afterHook
                                        if (wfd >= 0) fileObserverPaths[wfd] = second
                                    }
                                    is Array<*> -> {
                                        val wfds = args.getOrNull(3) as? IntArray ?: return@afterHook
                                        val count = minOf(wfds.size, second.size)
                                        for (i in 0 until count) {
                                            val p = second[i] as? String ?: continue
                                            if (wfds[i] >= 0) fileObserverPaths[wfds[i]] = p
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            runCatching {
                injectMember {
                    method { name = "onEvent"; paramCount = 3 }
                    beforeHook {
                        if (!with(param) { with(SystemCaller) { isScreenCaptureBlockedForPkg(pkg) } }) {
                            return@beforeHook
                        }
                        val wfd = args.getOrNull(0) as? Int ?: return@beforeHook
                        val eventPath = args.getOrNull(2) as? String
                        val watched = fileObserverPaths[wfd]
                        if (isScreenCapturePath(watched) || isScreenCaptureName(eventPath)) {
                            result = null
                        }
                    }
                }
            }
        }
    }

    private fun PackageParam.hookMediaRouterInApp(param: PackageParam, pkg: String) {
        "android.media.MediaRouter\$RouteInfo".toClassOrNull()?.hook {
            runCatching {
                injectMember {
                    method { name = "getPresentationDisplay"; emptyParam() }
                    beforeHook {
                        if (with(param) { with(SystemCaller) { isScreenCaptureBlockedForPkg(pkg) } }) {
                            result = null
                        }
                    }
                }
            }
        }

        MediaRouter::class.java.hook {
            runCatching {
                injectMember {
                    method { name = "getSelectedRoute"; paramCount = 1 }
                    afterHook {
                        if (!with(param) { with(SystemCaller) { isScreenCaptureBlockedForPkg(pkg) } }) {
                            return@afterHook
                        }
                        val router = instanceOrNull as? MediaRouter ?: return@afterHook
                        val route = result as? MediaRouter.RouteInfo ?: return@afterHook
                        val defaultRoute = router.defaultRoute
                        if (route == defaultRoute) return@afterHook
                        val types = args.firstOrNull() as? Int ?: 0
                        if ((types and MediaRouter.ROUTE_TYPE_LIVE_VIDEO) != 0) {
                            result = defaultRoute
                        }
                    }
                }
            }
        }
    }

    private fun PackageParam.hookAudioInApp(param: PackageParam, pkg: String) {
        AudioManager::class.java.hook {
            listOf("getDevices", "getDevicesStatic").forEach { m ->
                runCatching {
                    injectMember {
                        method { name = m; paramCount = 1 }
                        afterHook {
                            if (!with(param) { with(SystemCaller) { isScreenCaptureBlockedForPkg(pkg) } }) {
                                return@afterHook
                            }
                            val arr = result as? Array<*> ?: return@afterHook
                            val devices = arr.filterIsInstance<AudioDeviceInfo>()
                            val filtered = devices.filterNot { it.type == AudioDeviceInfo.TYPE_REMOTE_SUBMIX }
                            if (filtered.size != devices.size) {
                                result = filtered.toTypedArray()
                            }
                        }
                    }
                }
            }
            runCatching {
                injectMember {
                    method { name = "getActiveRecordingConfigurations"; emptyParam() }
                    afterHook {
                        if (!with(param) { with(SystemCaller) { isScreenCaptureBlockedForPkg(pkg) } }) {
                            return@afterHook
                        }
                        val list = result as? List<*> ?: return@afterHook
                        val filtered = filterRemoteSubmixRecordings(list)
                        if (filtered.size != list.size) {
                            result = filtered
                        }
                    }
                }
            }
        }
    }

    private fun PackageParam.hookSystemPropertiesInApp(param: PackageParam, pkg: String) {
        "android.os.SystemProperties".toClassOrNull()?.hook {
            listOf(1, 2).forEach { count ->
                runCatching {
                    injectMember {
                        method { name = "get"; paramCount = count }
                        afterHook {
                            val key = args.firstOrNull() as? String ?: return@afterHook
                            val spoof = screenCapturePropOverride(key) ?: return@afterHook
                            if (with(param) { with(SystemCaller) { isScreenCaptureBlockedForPkg(pkg) } }) {
                                result = spoof
                            }
                        }
                    }
                }
            }
            runCatching {
                injectMember {
                    method { name = "getInt"; paramCount = 2 }
                    afterHook {
                        val key = args.firstOrNull() as? String ?: return@afterHook
                        val spoof = screenCapturePropOverride(key)?.toIntOrNull() ?: return@afterHook
                        if (with(param) { with(SystemCaller) { isScreenCaptureBlockedForPkg(pkg) } }) {
                            result = spoof
                        }
                    }
                }
            }
            runCatching {
                injectMember {
                    method { name = "getLong"; paramCount = 2 }
                    afterHook {
                        val key = args.firstOrNull() as? String ?: return@afterHook
                        val spoof = screenCapturePropOverride(key)?.toLongOrNull() ?: return@afterHook
                        if (with(param) { with(SystemCaller) { isScreenCaptureBlockedForPkg(pkg) } }) {
                            result = spoof
                        }
                    }
                }
            }
            runCatching {
                injectMember {
                    method { name = "getBoolean"; paramCount = 2 }
                    afterHook {
                        val key = args.firstOrNull() as? String ?: return@afterHook
                        val spoof = screenCapturePropOverride(key) ?: return@afterHook
                        if (with(param) { with(SystemCaller) { isScreenCaptureBlockedForPkg(pkg) } }) {
                            result = spoof == "1" || spoof.equals("true", ignoreCase = true)
                        }
                    }
                }
            }
        }
    }

    private fun PackageParam.hookBroadcastReceiverInApp(param: PackageParam, pkg: String) {
        listOfNotNull(
            ContextWrapper::class.java,
            "android.app.ContextImpl".toClassOrNull(),
        ).forEach { ctxCls ->
            ctxCls.hook {
                runCatching {
                    injectMember {
                        method { name = "registerReceiver" }.all()
                        beforeHook {
                            val filter = args.firstOrNull { it is IntentFilter } as? IntentFilter
                                ?: return@beforeHook
                            if (!isPureScreenCaptureFilter(filter)) return@beforeHook
                            if (with(param) { with(SystemCaller) { isScreenCaptureBlockedForPkg(pkg) } }) {
                                result = null
                            }
                        }
                    }
                }
            }
        }
    }

    // ---- 3. Pure helpers (shared with AudioService & unit tests) -----------

    internal fun filterRemoteSubmixRecordings(list: List<*>): List<Any?> =
        list.filterNot { item ->
            val cfg = item as? AudioRecordingConfiguration ?: return@filterNot false
            val src = runCatching { cfg.clientAudioSource }.getOrDefault(-1)
            val devType = runCatching { cfg.audioDevice?.type }.getOrNull()
            src == MediaRecorder.AudioSource.REMOTE_SUBMIX ||
                devType == AudioDeviceInfo.TYPE_REMOTE_SUBMIX
        }

    internal fun isHiddenDisplayDescriptor(type: Int, name: String?): Boolean {
        if (type == DISPLAY_TYPE_VIRTUAL || type == DISPLAY_TYPE_WIFI || type == DISPLAY_TYPE_OVERLAY) {
            return true
        }
        if (type != DISPLAY_TYPE_INTERNAL && !name.isNullOrBlank()) {
            val lower = name.lowercase(Locale.ROOT)
            if (CAPTURE_DISPLAY_NAME_TOKENS.any { lower.contains(it) }) return true
        }
        return false
    }

    internal fun isMediaCaptureObservationUri(uri: Uri): Boolean {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) return false
        return isMediaCaptureAuthorityAndPath(uri.authority, uri.path)
    }

    internal fun isMediaCaptureAuthorityAndPath(authority: String?, path: String?): Boolean {
        val rawAuth = authority?.lowercase(Locale.ROOT) ?: return false
        val normalizedAuth = rawAuth.substringAfter('@')
        if (normalizedAuth != "media") return false
        val normalizedPath = path?.lowercase(Locale.ROOT).orEmpty()
        if (normalizedPath.contains("/audio")) return false
        return true
    }

    internal fun isScreenCapturePath(path: String?): Boolean {
        if (path.isNullOrBlank()) return false
        val lower = path.lowercase(Locale.ROOT)
        return CAPTURE_PATH_TOKENS.any { lower.contains(it) }
    }

    internal fun isScreenCaptureName(name: String?): Boolean {
        if (name.isNullOrBlank()) return false
        val lower = name.lowercase(Locale.ROOT)
        return CAPTURE_PATH_TOKENS.any { lower.contains(it) }
    }

    internal fun isScreenCaptureBroadcastAction(action: String?): Boolean {
        if (action.isNullOrBlank()) return false
        val lower = action.lowercase(Locale.ROOT)
        return CAPTURE_BROADCAST_TOKENS.any { lower.contains(it) }
    }

    internal fun screenCapturePropOverride(key: String?): String? =
        if (key == null) null else SCREEN_CAPTURE_PROPS[key]

    private fun isPureScreenCaptureFilter(filter: IntentFilter): Boolean {
        val count = filter.countActions()
        if (count <= 0) return false
        for (i in 0 until count) {
            if (!isScreenCaptureBroadcastAction(filter.getAction(i))) return false
        }
        return true
    }

    private fun resolveWindowStateUid(win: Any?): Int? {
        if (win == null) return null
        runCatching {
            win.javaClass.getMethod("getOwningUid").invoke(win) as? Int
        }.getOrNull()?.let { return it }
        return readIntField(win, "mOwnerUid")
    }

    private fun resolveActivityRecordUid(record: Any?): Int? {
        if (record == null) return null
        runCatching {
            record.javaClass.getMethod("getUid").invoke(record) as? Int
        }.getOrNull()?.let { return it }
        val info = readObjectField(record, "info")
        val appInfo = info?.let { readObjectField(it, "applicationInfo") }
        return appInfo?.let { readIntField(it, "uid") }
    }

    private fun findField(className: String, fieldName: String): Field? = runCatching {
        Class.forName(className).getDeclaredField(fieldName).apply { isAccessible = true }
    }.getOrNull()

    private fun readIntField(target: Any, name: String): Int? = runCatching {
        generateSequence<Class<*>>(target.javaClass) { it.superclass }
            .mapNotNull { cls -> runCatching { cls.getDeclaredField(name) }.getOrNull() }
            .firstOrNull()
            ?.apply { isAccessible = true }
            ?.getInt(target)
    }.getOrNull()

    private fun readObjectField(target: Any, name: String): Any? = runCatching {
        generateSequence<Class<*>>(target.javaClass) { it.superclass }
            .mapNotNull { cls -> runCatching { cls.getDeclaredField(name) }.getOrNull() }
            .firstOrNull()
            ?.apply { isAccessible = true }
            ?.get(target)
    }.getOrNull()

    private fun setBooleanField(target: Any, name: String, value: Boolean) {
        runCatching {
            generateSequence<Class<*>>(target.javaClass) { it.superclass }
                .mapNotNull { cls -> runCatching { cls.getDeclaredField(name) }.getOrNull() }
                .firstOrNull()
                ?.apply { isAccessible = true }
                ?.setBoolean(target, value)
        }
    }

    private fun readObserverCallUid(call: Any): Int? {
        readIntField(call, "mUid")?.let { return it }
        return runCatching {
            val node = call.javaClass.getDeclaredField("mNode").apply { isAccessible = true }.get(call)
                ?: return null
            val obs = call.javaClass.getDeclaredField("mObserver").apply { isAccessible = true }.get(call)
                ?: return null
            val binder = obs.javaClass.getMethod("asBinder").invoke(obs)
            val entries = node.javaClass.getDeclaredField("mObservers").apply { isAccessible = true }
                .get(node) as? List<*> ?: return null
            for (entry in entries) {
                if (entry == null) continue
                val entryObs = entry.javaClass.getDeclaredField("observer").apply { isAccessible = true }.get(entry)
                val entryBinder = entryObs?.javaClass?.getMethod("asBinder")?.invoke(entryObs)
                if (entryBinder == binder) {
                    return readIntField(entry, "uid")
                }
            }
            null
        }.getOrNull()
    }
}
