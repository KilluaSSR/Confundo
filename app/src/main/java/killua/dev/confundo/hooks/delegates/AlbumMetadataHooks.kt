package killua.dev.confundo.hooks.delegates

import android.app.AppOpsManager
import android.content.ContentProvider
import android.content.ContentResolver
import android.content.Context
import android.content.res.AssetFileDescriptor
import android.database.CharArrayBuffer
import android.database.CrossProcessCursorWrapper
import android.database.Cursor
import android.database.CursorWindow
import android.database.CursorWrapper
import android.media.ExifInterface
import android.net.Uri
import android.os.Binder
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.highcapable.yukihookapi.hook.log.YLog
import com.highcapable.yukihookapi.hook.param.PackageParam
import java.io.File
import java.io.FileDescriptor
import java.io.FileInputStream
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Locale

/**
 * 相册图片、视频与实况照片（Motion Photo / Live Photo）Metadata 全链路拦截：
 */
object AlbumMetadataHooks {

    private const val MEDIA_PROVIDER_CLASS = "com.android.providers.media.MediaProvider"
    private const val REDACTION_UTILS_CLASS = "com.android.providers.media.RedactionUtils"
    private const val REQUIRE_ORIGINAL_PARAM = "requireOriginal"
    private const val OPSTR_MEDIA_LOCATION = "android:access_media_location"

    val MEDIA_PROVIDER_PACKAGES = setOf(
        "com.android.providers.media.module",
        "com.google.android.providers.media.module",
        "com.android.providers.media",
    )

    val SAF_STORAGE_PACKAGES = setOf(
        "com.android.externalstorage",
        "com.android.providers.downloads",
    )

    private val MEDIA_AUTHORITIES = setOf(
        "media",
        "downloads",
        "com.android.providers.media.documents",
        "com.android.externalstorage.documents",
        "com.android.providers.downloads.documents",
    )

    private val SENSITIVE_CURSOR_COLUMNS = setOf(
        "latitude",
        "longitude",
        "location",
        "datetaken",
        "date_taken",
        "exposure_time",
        "f_number",
        "iso",
        "focal_length",
        "scene_capture_type",
        "author",
        "artist",
        "album",
        "album_artist",
        "compilation",
        "genre",
        "year",
        "composer",
        "writer",
        "description",
        "picasa_id",
        "oem_metadata",
        "xmp",
        "exif_datetime",
        "exif_offset",
        "camera_model",
        "camera_make",
        "cd_track_number",
        "disc_number",
        "mini_thumb_magic",
    )

    private val providerOpenDepthTl = ThreadLocal.withInitial { 0 }
    private val fuseRedactedInOpenTl = ThreadLocal.withInitial { false }
    private val inAppOpenDepthTl = ThreadLocal.withInitial { 0 }
    private val inAppInternalIoTl = ThreadLocal.withInitial { false }

    private val currentApplicationMethod: Method? by lazy {
        runCatching {
            Class.forName("android.app.ActivityThread")
                .getDeclaredMethod("currentApplication")
                .apply { isAccessible = true }
        }.getOrNull()
    }

    private val resolverContextField by lazy {
        runCatching {
            ContentResolver::class.java.getDeclaredField("mContext").apply { isAccessible = true }
        }.getOrNull()
    }

    private val proxyIoThread: HandlerThread by lazy {
        HandlerThread("ConfundoMediaProxy").apply {
            isDaemon = true
            start()
        }
    }
    private val proxyIoHandler: Handler by lazy { Handler(proxyIoThread.looper) }

    // ---- 1. system_server: AppOpsService -----------------------------------

    fun PackageParam.applySystem() {
        val param = this
        val opMediaLocation = runCatching {
            AppOpsManager::class.java
                .getMethod("strOpToOp", String::class.java)
                .invoke(null, OPSTR_MEDIA_LOCATION) as Int
        }.getOrDefault(90)

        "com.android.server.appops.AppOpsService".toClassOrNull()?.hook {
            listOf(
                "checkOperation",
                "noteOperation",
                "noteProxyOperation",
                "startOperation",
            ).forEach { methodName ->
                runCatching {
                    injectMember {
                        method { name = methodName }.all()
                        afterHook {
                            val code = args.firstOrNull() as? Int ?: return@afterHook
                            if (code != opMediaLocation) return@afterHook
                            val uid = findTargetUid(args) ?: return@afterHook
                            if (!with(SystemCaller) { param.isAlbumMetadataBlockedForUid(uid) }) {
                                return@afterHook
                            }
                            when (val res = result) {
                                is Int -> if (res == AppOpsManager.MODE_ALLOWED) {
                                    result = AppOpsManager.MODE_IGNORED
                                }
                                else -> if (res?.javaClass?.name == "android.app.SyncNotedAppOp") {
                                    replaceSyncNotedAppOp(res)?.let { result = it }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun findTargetUid(args: Array<Any?>): Int? {
        val candidate = args.getOrNull(1) as? Int
        if (candidate != null && candidate >= 0) return candidate
        return args.drop(1).firstOrNull { it is Int && it >= 10_000 } as? Int
    }

    private fun replaceSyncNotedAppOp(orig: Any): Any? = runCatching {
        val cls = orig.javaClass
        val opCode = cls.getMethod("getOpMode").let {
            if ((it.invoke(orig) as? Int) != AppOpsManager.MODE_ALLOWED) return orig
            cls.getDeclaredField("mOpCode").apply { isAccessible = true }.getInt(orig)
        }
        val attributionTag = runCatching {
            cls.getMethod("getAttributionTag").invoke(orig) as? String
        }.getOrNull()
        val pkgName = runCatching {
            cls.getDeclaredField("mPackageName").apply { isAccessible = true }.get(orig) as? String
        }.getOrDefault("")
        cls.constructors.firstOrNull { it.parameterCount == 4 }
            ?.newInstance(AppOpsManager.MODE_IGNORED, opCode, attributionTag, pkgName ?: "")
    }.getOrNull()

    // ---- 2. MediaProvider (FUSE + ContentResolver + PhotoPicker + SAF) -----

    fun PackageParam.applyMediaProvider() {
        val param = this

        // 2a. 扩展 RedactionUtils.getRedactionRanges 为全量图片/视频/实况容器 Metadata 区间
        REDACTION_UTILS_CLASS.toClassOrNull()?.hook {
            runCatching {
                injectMember {
                    method { name = "getRedactionRanges" }.all()
                    afterHook {
                        val shouldForce = (providerOpenDepthTl.get() ?: 0) > 0 ||
                            with(SystemCaller) {
                                param.isAlbumMetadataBlockedForUid(Binder.getCallingUid())
                            }
                        if (!shouldForce) return@afterHook

                        val extra = when (val first = args.firstOrNull()) {
                            is File -> ImageMetadataRedactor.computeRedactionRanges(first)
                            is FileInputStream -> runCatching {
                                ImageMetadataRedactor.computeRedactionRanges(first.fd)
                            }.getOrDefault(LongArray(0))
                            is FileDescriptor -> ImageMetadataRedactor.computeRedactionRanges(first)
                            else -> LongArray(0)
                        }
                        if (extra.isNotEmpty()) {
                            val existing = result as? LongArray ?: LongArray(0)
                            result = ImageMetadataRedactor.mergeRanges(existing, extra)
                            fuseRedactedInOpenTl.set(true)
                        }
                    }
                }
            }
        }

        // 2b. MediaProvider FUSE + ContentResolver + PhotoPicker + Query
        MEDIA_PROVIDER_CLASS.toClassOrNull()?.hook {
            runCatching {
                injectMember {
                    method { name = "onFileOpenForFuse" }.all()
                    beforeHook {
                        val uid = args.firstOrNull { it is Int } as? Int ?: return@beforeHook
                        val boolIndices = args.indices.filter { args[it] is Boolean }
                        val forWrite = boolIndices.firstOrNull()?.let { args[it] as? Boolean } ?: false
                        if (!forWrite && with(SystemCaller) { param.isAlbumMetadataBlockedForUid(uid) }) {
                            providerOpenDepthTl.set((providerOpenDepthTl.get() ?: 0) + 1)
                            // 第 2 个布尔参数为 redact
                            boolIndices.getOrNull(1)?.let { redactIdx ->
                                args[redactIdx] = true
                            }
                        }
                    }
                    afterHook {
                        val curDepth = providerOpenDepthTl.get() ?: 0
                        if (curDepth > 0) providerOpenDepthTl.set(curDepth - 1)
                        val uid = args.firstOrNull { it is Int } as? Int ?: return@afterHook
                        val boolIndices = args.indices.filter { args[it] is Boolean }
                        val forWrite = boolIndices.firstOrNull()?.let { args[it] as? Boolean } ?: false
                        if (forWrite || !with(SystemCaller) { param.isAlbumMetadataBlockedForUid(uid) }) {
                            return@afterHook
                        }
                        val ioPath = (args.getOrNull(1) as? String)
                            ?: (args.getOrNull(0) as? String)
                            ?: return@afterHook
                        val openResult = result ?: return@afterHook
                        patchFuseFileOpenResult(openResult, ioPath)
                    }
                }
            }

            runCatching {
                injectMember {
                    method { name = "getRedactionRangesForFuse" }.all()
                    afterHook {
                        val originalUid = args.firstOrNull { it is Int } as? Int ?: return@afterHook
                        if (!with(SystemCaller) { param.isAlbumMetadataBlockedForUid(originalUid) }) {
                            return@afterHook
                        }
                        val ioPath = (args.getOrNull(1) as? String)
                            ?: (args.getOrNull(0) as? String)
                            ?: return@afterHook
                        val full = ImageMetadataRedactor.computeRedactionRanges(File(ioPath))
                        if (full.isNotEmpty()) {
                            val existing = result as? LongArray ?: LongArray(0)
                            result = ImageMetadataRedactor.mergeRanges(existing, full)
                        }
                    }
                }
            }

            listOf(
                "isRedactionNeededForOpenViaContentResolver",
                "isRedactionNeededForPickerUri",
                "isRedactionNeeded",
            ).forEach { methodName ->
                runCatching {
                    injectMember {
                        method { name = methodName }.all()
                        afterHook {
                            if (result == false &&
                                with(SystemCaller) {
                                    param.isAlbumMetadataBlockedForUid(Binder.getCallingUid())
                                }
                            ) {
                                result = true
                            }
                        }
                    }
                }
            }

            runCatching {
                injectMember {
                    method { name = "handlePickerFileOpen" }.all()
                    beforeHook {
                        val uid = args.firstOrNull { it is Int } as? Int ?: return@beforeHook
                        if (with(SystemCaller) { param.isAlbumMetadataBlockedForUid(uid) }) {
                            providerOpenDepthTl.set((providerOpenDepthTl.get() ?: 0) + 1)
                        }
                    }
                    afterHook {
                        val curDepth = providerOpenDepthTl.get() ?: 0
                        if (curDepth > 0) providerOpenDepthTl.set(curDepth - 1)
                    }
                }
            }

            // 移除 requireOriginal=1 参数并在最外层兜底包装返回的只读描述符
            listOf("openFile", "openAssetFile", "openTypedAssetFile").forEach { methodName ->
                runCatching {
                    injectMember {
                        method { name = methodName }.all()
                        beforeHook {
                            val callingUid = Binder.getCallingUid()
                            if (!with(SystemCaller) { param.isAlbumMetadataBlockedForUid(callingUid) }) {
                                return@beforeHook
                            }
                            val depth = providerOpenDepthTl.get() ?: 0
                            if (depth == 0) {
                                fuseRedactedInOpenTl.set(false)
                            }
                            providerOpenDepthTl.set(depth + 1)
                            val uri = args.firstOrNull() as? Uri ?: return@beforeHook
                            if (uri.getQueryParameter(REQUIRE_ORIGINAL_PARAM) != null) {
                                args[0] = stripQueryParam(uri, REQUIRE_ORIGINAL_PARAM)
                            }
                        }
                        afterHook {
                            val depth = providerOpenDepthTl.get() ?: 0
                            if (depth <= 0) return@afterHook
                            val newDepth = depth - 1
                            providerOpenDepthTl.set(newDepth)
                            if (newDepth > 0) return@afterHook

                            fuseRedactedInOpenTl.set(false)
                            val mode = args.drop(1).firstOrNull { it is String } as? String ?: "r"
                            if (!isReadOnlyMode(mode)) return@afterHook
                            val ctx = resolveContext(instanceOrNull)
                            wrapDescriptorResult(ctx, result)?.let { result = it }
                        }
                    }
                }
            }

            // MediaStore SQLite 查询列脱敏
            runCatching {
                injectMember {
                    method { name = "query" }.all()
                    afterHook {
                        val cursor = result as? Cursor ?: return@afterHook
                        val callingUid = Binder.getCallingUid()
                        if (!with(SystemCaller) { param.isAlbumMetadataBlockedForUid(callingUid) }) {
                            return@afterHook
                        }
                        sanitizeProviderCursorIfNeeded(cursor)?.let { result = it }
                    }
                }
            }
        }

        // 同进程下的 MediaDocumentsProvider (SAF: com.android.providers.media.documents)
        applySafDocumentsProvider()
    }

    private fun patchFuseFileOpenResult(openResult: Any, ioPath: String) {
        runCatching {
            val cls = openResult.javaClass
            val statusField = cls.getDeclaredField("status").apply { isAccessible = true }
            if (statusField.getInt(openResult) != 0) return

            val rangesField = cls.getDeclaredField("redactionRanges").apply { isAccessible = true }
            val existing = rangesField.get(openResult) as? LongArray ?: LongArray(0)

            val nativeFd = runCatching {
                cls.getDeclaredField("nativeFd").apply { isAccessible = true }.getInt(openResult)
            }.getOrDefault(-1)

            val extra = if (nativeFd >= 0) {
                ParcelFileDescriptor.fromFd(nativeFd).let { dupPfd ->
                    try {
                        ImageMetadataRedactor.computeRedactionRanges(dupPfd.fileDescriptor)
                    } finally {
                        dupPfd.detachFd()
                    }
                }
            } else {
                ImageMetadataRedactor.computeRedactionRanges(File(ioPath))
            }

            if (extra.isNotEmpty()) {
                rangesField.set(openResult, ImageMetadataRedactor.mergeRanges(existing, extra))
            }
        }
    }

    private fun stripQueryParam(uri: Uri, key: String): Uri {
        val names = runCatching { uri.queryParameterNames }.getOrNull() ?: return uri
        if (key !in names) return uri
        val builder = uri.buildUpon().clearQuery()
        for (name in names) {
            if (name == key) continue
            for (v in uri.getQueryParameters(name)) {
                builder.appendQueryParameter(name, v)
            }
        }
        return builder.build()
    }

    // ---- 3. SAF DocumentsProvider & DownloadProvider -----------------------

    fun PackageParam.applySafDocumentsProvider() {
        val param = this

        "android.provider.DocumentsProvider".toClassOrNull()?.hook {
            runCatching {
                injectMember {
                    method { name = "getDocumentMetadata" }.all()
                    beforeHook {
                        val callingUid = Binder.getCallingUid()
                        if (with(SystemCaller) { param.isAlbumMetadataBlockedForUid(callingUid) }) {
                            result = null
                        }
                    }
                }
            }
        }

        listOf(
            "com.android.externalstorage.ExternalStorageProvider",
            "com.android.providers.media.MediaDocumentsProvider",
            "com.android.providers.downloads.DownloadStorageProvider",
            "com.android.internal.content.FileSystemProvider",
        ).forEach { clsName ->
            clsName.toClassOrNull()?.hook {
                runCatching {
                    injectMember {
                        method { name = "openDocument" }.all()
                        afterHook {
                            val pfd = result as? ParcelFileDescriptor ?: return@afterHook
                            val mode = args.getOrNull(1) as? String ?: "r"
                            if (!isReadOnlyMode(mode)) return@afterHook
                            val callingUid = Binder.getCallingUid()
                            if (!with(SystemCaller) { param.isAlbumMetadataBlockedForUid(callingUid) }) {
                                return@afterHook
                            }
                            val ctx = resolveContext(instanceOrNull)
                            wrapMediaPfdIfNeeded(ctx, pfd)?.let { result = it }
                        }
                    }
                }
            }
        }

        "com.android.providers.downloads.DownloadProvider".toClassOrNull()?.hook {
            runCatching {
                injectMember {
                    method { name = "openFile" }.all()
                    afterHook {
                        val pfd = result as? ParcelFileDescriptor ?: return@afterHook
                        val mode = args.getOrNull(1) as? String ?: "r"
                        if (!isReadOnlyMode(mode)) return@afterHook
                        val callingUid = Binder.getCallingUid()
                        if (!with(SystemCaller) { param.isAlbumMetadataBlockedForUid(callingUid) }) {
                            return@afterHook
                        }
                        val ctx = resolveContext(instanceOrNull)
                        wrapMediaPfdIfNeeded(ctx, pfd)?.let { result = it }
                    }
                }
            }
            runCatching {
                injectMember {
                    method { name = "query" }.all()
                    afterHook {
                        val cursor = result as? Cursor ?: return@afterHook
                        val callingUid = Binder.getCallingUid()
                        if (!with(SystemCaller) { param.isAlbumMetadataBlockedForUid(callingUid) }) {
                            return@afterHook
                        }
                        sanitizeProviderCursorIfNeeded(cursor)?.let { result = it }
                    }
                }
            }
        }
    }

    // ---- 4. In-App Interception (ContentResolver + Direct IO + APIs) -------

    private val SENSITIVE_RETRIEVER_KEYS = setOf(
        0,  // METADATA_KEY_CD_TRACK_NUMBER
        1,  // METADATA_KEY_ALBUM
        2,  // METADATA_KEY_ARTIST
        3,  // METADATA_KEY_AUTHOR
        4,  // METADATA_KEY_COMPOSER
        5,  // METADATA_KEY_DATE
        6,  // METADATA_KEY_GENRE
        7,  // METADATA_KEY_TITLE
        8,  // METADATA_KEY_YEAR
        11, // METADATA_KEY_WRITER
        13, // METADATA_KEY_ALBUMARTIST
        14, // METADATA_KEY_DISC_NUMBER
        15, // METADATA_KEY_COMPILATION
        23, // METADATA_KEY_LOCATION
    )

    fun PackageParam.applyInApp(pkg: String) {
        val param = this

        // 4a. ContentResolver: query 敏感列清空 + open* 只读媒体流字节区间抹除
        ContentResolver::class.java.hook {
            runCatching {
                injectMember {
                    method { name = "query" }.all()
                    afterHook {
                        val cursor = result as? Cursor ?: return@afterHook
                        val uri = args.firstOrNull() as? Uri ?: return@afterHook
                        if (!isMediaOrStorageUri(uri)) return@afterHook
                        if (!with(SystemCaller) { param.isAlbumMetadataBlockedForPkg(pkg) }) {
                            return@afterHook
                        }
                        sanitizeInAppCursorIfNeeded(cursor)?.let { result = it }
                    }
                }
            }

            listOf(
                "openAssetFileDescriptor",
                "openTypedAssetFileDescriptor",
                "openFileDescriptor",
            ).forEach { methodName ->
                runCatching {
                    injectMember {
                        method { name = methodName }.all()
                        beforeHook {
                            if (inAppInternalIoTl.get() == true) return@beforeHook
                            val uri = args.firstOrNull() as? Uri ?: return@beforeHook
                            if (!isMediaOrStorageUri(uri)) return@beforeHook
                            if (!with(SystemCaller) { param.isAlbumMetadataBlockedForPkg(pkg) }) {
                                return@beforeHook
                            }
                            inAppOpenDepthTl.set((inAppOpenDepthTl.get() ?: 0) + 1)
                            if (uri.getQueryParameter(REQUIRE_ORIGINAL_PARAM) != null) {
                                args[0] = stripQueryParam(uri, REQUIRE_ORIGINAL_PARAM)
                            }
                        }
                        afterHook {
                            val depth = inAppOpenDepthTl.get() ?: 0
                            if (depth <= 0) return@afterHook
                            val nextDepth = depth - 1
                            inAppOpenDepthTl.set(nextDepth)
                            if (nextDepth > 0) return@afterHook

                            // openTypedAssetFileDescriptor 的第 2 个参数是 mimeType（如 "image/*"），其余为 mode（如 "r"）
                            val modeArg = if (methodName == "openTypedAssetFileDescriptor") {
                                "r"
                            } else {
                                args.getOrNull(1) as? String ?: "r"
                            }
                            if (!isReadOnlyMode(modeArg)) return@afterHook
                            val ctx = resolveContext(instanceOrNull)
                            wrapDescriptorResult(ctx, result)?.let { result = it }
                        }
                    }
                }
            }
        }

        // 4b. ContentProviderClient: 防止应用绕过 ContentResolver 直接调用 acquireContentProviderClient
        "android.content.ContentProviderClient".toClassOrNull()?.hook {
            runCatching {
                injectMember {
                    method { name = "query" }.all()
                    afterHook {
                        val cursor = result as? Cursor ?: return@afterHook
                        val uri = args.firstOrNull() as? Uri ?: return@afterHook
                        if (!isMediaOrStorageUri(uri)) return@afterHook
                        if (!with(SystemCaller) { param.isAlbumMetadataBlockedForPkg(pkg) }) {
                            return@afterHook
                        }
                        sanitizeInAppCursorIfNeeded(cursor)?.let { result = it }
                    }
                }
            }

            listOf("openFile", "openAssetFile", "openTypedAssetFile").forEach { methodName ->
                runCatching {
                    injectMember {
                        method { name = methodName }.all()
                        beforeHook {
                            if (inAppInternalIoTl.get() == true || (inAppOpenDepthTl.get() ?: 0) > 0) {
                                return@beforeHook
                            }
                            val uri = args.firstOrNull() as? Uri ?: return@beforeHook
                            if (!isMediaOrStorageUri(uri)) return@beforeHook
                            if (!with(SystemCaller) { param.isAlbumMetadataBlockedForPkg(pkg) }) {
                                return@beforeHook
                            }
                            if (uri.getQueryParameter(REQUIRE_ORIGINAL_PARAM) != null) {
                                args[0] = stripQueryParam(uri, REQUIRE_ORIGINAL_PARAM)
                            }
                        }
                        afterHook {
                            if (inAppInternalIoTl.get() == true || (inAppOpenDepthTl.get() ?: 0) > 0) {
                                return@afterHook
                            }
                            val uri = args.firstOrNull() as? Uri ?: return@afterHook
                            if (!isMediaOrStorageUri(uri)) return@afterHook
                            val modeArg = if (methodName == "openTypedAssetFile") {
                                "r"
                            } else {
                                args.getOrNull(1) as? String ?: "r"
                            }
                            if (!isReadOnlyMode(modeArg)) return@afterHook
                            if (!with(SystemCaller) { param.isAlbumMetadataBlockedForPkg(pkg) }) {
                                return@afterHook
                            }
                            val ctx = resolveContext(instanceOrNull)
                            wrapDescriptorResult(ctx, result)?.let { result = it }
                        }
                    }
                }
            }
        }

        // 4c. 外部共享存储直读拦截（覆盖 FileInputStream / RandomAccessFile / ParcelFileDescriptor.open / Os.open）
        listOf("libcore.io.IoBridge", "android.system.Os").forEach { ioClass ->
            ioClass.toClassOrNull()?.hook {
                runCatching {
                    injectMember {
                        method { name = "open" }.all()
                        afterHook {
                            if (inAppInternalIoTl.get() == true) return@afterHook
                            val fd = result as? FileDescriptor ?: return@afterHook
                            if (!fd.valid()) return@afterHook
                            val path = args.firstOrNull() as? String ?: return@afterHook
                            val flags = args.getOrNull(1) as? Int ?: return@afterHook
                            if ((flags and OsConstants.O_ACCMODE) != OsConstants.O_RDONLY) return@afterHook
                            if (!isSharedExternalStoragePath(path)) return@afterHook
                            if (!with(SystemCaller) { param.isAlbumMetadataBlockedForPkg(pkg) }) {
                                return@afterHook
                            }
                            val ctx = resolveContext(null) ?: return@afterHook
                            createRedactedReplacementFd(ctx, fd)?.let { result = it }
                        }
                    }
                }
            }
        }

        // 4d. ExifInterface & MediaMetadataRetriever 应用层快速兜底
        ExifInterface::class.java.hook {
            listOf(
                "getAttribute",
                "getAttributeBytes",
                "getAttributeRange",
                "getThumbnail",
                "getThumbnailBytes",
                "getThumbnailRange",
            ).forEach { m ->
                runCatching {
                    injectMember {
                        method { name = m }.all()
                        beforeHook {
                            if (inAppInternalIoTl.get() == true) return@beforeHook
                            if (with(SystemCaller) { param.isAlbumMetadataBlockedForPkg(pkg) }) {
                                result = null
                            }
                        }
                    }
                }
            }
            runCatching {
                injectMember {
                    method { name = "getAttributeInt" }.all()
                    beforeHook {
                        if (inAppInternalIoTl.get() == true) return@beforeHook
                        if (with(SystemCaller) { param.isAlbumMetadataBlockedForPkg(pkg) }) {
                            result = args.getOrNull(1) as? Int ?: 0
                        }
                    }
                }
            }
            runCatching {
                injectMember {
                    method { name = "getAttributeDouble" }.all()
                    beforeHook {
                        if (inAppInternalIoTl.get() == true) return@beforeHook
                        if (with(SystemCaller) { param.isAlbumMetadataBlockedForPkg(pkg) }) {
                            result = args.getOrNull(1) as? Double ?: 0.0
                        }
                    }
                }
            }
            listOf("getLatLong", "hasThumbnail", "hasAttribute").forEach { m ->
                runCatching {
                    injectMember {
                        method { name = m }.all()
                        beforeHook {
                            if (inAppInternalIoTl.get() == true) return@beforeHook
                            if (with(SystemCaller) { param.isAlbumMetadataBlockedForPkg(pkg) }) {
                                result = false
                            }
                        }
                    }
                }
            }
        }

        "android.media.MediaMetadataRetriever".toClassOrNull()?.hook {
            runCatching {
                injectMember {
                    method { name = "extractMetadata"; paramCount = 1 }
                    beforeHook {
                        val keyCode = args.firstOrNull() as? Int ?: return@beforeHook
                        if (keyCode in SENSITIVE_RETRIEVER_KEYS &&
                            with(SystemCaller) { param.isAlbumMetadataBlockedForPkg(pkg) }
                        ) {
                            result = null
                        }
                    }
                }
            }
        }
    }

    // ---- Proxy FileDescriptor & Helper Utilities ---------------------------

    private fun PackageParam.resolveContext(owner: Any?): Context? {
        if (owner is Context) return owner
        if (owner is ContentProvider) owner.context?.let { return it }
        if (owner is ContentResolver) {
            runCatching { resolverContextField?.get(owner) as? Context }.getOrNull()?.let { return it }
        }
        appContext?.let { return it }
        return runCatching { currentApplicationMethod?.invoke(null) as? Context }.getOrNull()
    }

    private fun isMediaOrStorageUri(uri: Uri): Boolean {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) return false
        val auth = uri.authority?.lowercase(Locale.ROOT) ?: return false
        return auth in MEDIA_AUTHORITIES || auth.contains("media") || auth.contains("photo")
    }

    private fun isReadOnlyMode(mode: String?): Boolean {
        val m = mode?.trim().orEmpty()
        return m.isEmpty() || m == "r"
    }

    private fun isSharedExternalStoragePath(path: String): Boolean {
        val normalized = path.trim()
        val isExternalPrefix = normalized.startsWith("/storage/") ||
            normalized.startsWith("/sdcard/") ||
            normalized.startsWith("/mnt/sdcard/") ||
            normalized.startsWith("/mnt/user/") ||
            normalized.startsWith("/mnt/pass_through/") ||
            normalized.startsWith("/mnt/media_rw/")
        if (!isExternalPrefix) return false
        // 排除应用私有缓存/数据目录，仅拦截共享相册与公共媒体目录
        if (normalized.contains("/Android/data/") || normalized.contains("/Android/obb/")) {
            return false
        }
        return true
    }

    private fun wrapDescriptorResult(context: Context?, res: Any?): Any? {
        return when (res) {
            is ParcelFileDescriptor -> wrapMediaPfdIfNeeded(context, res)
            is AssetFileDescriptor -> if (res.startOffset == 0L) {
                wrapMediaPfdIfNeeded(context, res.parcelFileDescriptor)?.let {
                    AssetFileDescriptor(it, 0L, res.declaredLength)
                }
            } else null
            else -> null
        }
    }

    private fun wrapMediaPfdIfNeeded(
        context: Context?,
        origPfd: ParcelFileDescriptor,
    ): ParcelFileDescriptor? {
        if (context == null) return null
        val fd = origPfd.fileDescriptor
        if (!fd.valid()) return null

        val prevBypass = inAppInternalIoTl.get() == true
        inAppInternalIoTl.set(true)
        return try {
            val ranges = ImageMetadataRedactor.computeRedactionRanges(fd)
            if (ranges.isEmpty() || !ImageMetadataRedactor.hasAnyNonZeroInRanges(fd, ranges)) {
                return null
            }

            val totalSize = runCatching { Os.fstat(fd).st_size }.getOrDefault(-1L)
            if (totalSize <= 0L) return null

            val sm = context.getSystemService(StorageManager::class.java) ?: return null
            sm.openProxyFileDescriptor(
                ParcelFileDescriptor.MODE_READ_ONLY,
                RedactedProxyCallback(origPfd, totalSize, ranges),
                proxyIoHandler,
            )
        } catch (t: Throwable) {
            YLog.warn("Confundo openProxyFileDescriptor failed: ${t.message}")
            null
        } finally {
            inAppInternalIoTl.set(prevBypass)
        }
    }

    private fun createRedactedReplacementFd(
        context: Context,
        origFd: FileDescriptor,
    ): FileDescriptor? {
        val prevBypass = inAppInternalIoTl.get() == true
        inAppInternalIoTl.set(true)
        var realCopy: ParcelFileDescriptor? = null
        var handedOff = false
        return try {
            val ranges = ImageMetadataRedactor.computeRedactionRanges(origFd)
            if (ranges.isEmpty() || !ImageMetadataRedactor.hasAnyNonZeroInRanges(origFd, ranges)) {
                return null
            }
            val totalSize = runCatching { Os.fstat(origFd).st_size }.getOrDefault(-1L)
            if (totalSize <= 0L) return null

            val sm = context.getSystemService(StorageManager::class.java) ?: return null
            val dupCopy = ParcelFileDescriptor.dup(origFd)
            realCopy = dupCopy
            val proxyPfd = sm.openProxyFileDescriptor(
                ParcelFileDescriptor.MODE_READ_ONLY,
                RedactedProxyCallback(dupCopy, totalSize, ranges),
                proxyIoHandler,
            )
            handedOff = true
            val replacementFd = try {
                Os.dup(proxyPfd.fileDescriptor)
            } finally {
                runCatching { proxyPfd.close() }
            }
            runCatching { Os.close(origFd) }
            replacementFd
        } catch (_: Throwable) {
            if (!handedOff) {
                runCatching { realCopy?.close() }
            }
            null
        } finally {
            inAppInternalIoTl.set(prevBypass)
        }
    }

    private class RedactedProxyCallback(
        private val sourcePfd: ParcelFileDescriptor,
        private val fileSize: Long,
        private val ranges: LongArray,
    ) : ProxyFileDescriptorCallback() {

        override fun onGetSize(): Long = fileSize

        override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
            if (offset >= fileSize || size <= 0) return 0
            val toRead = minOf(size.toLong(), fileSize - offset, data.size.toLong()).toInt()
            val n = try {
                Os.pread(sourcePfd.fileDescriptor, data, 0, toRead, offset)
            } catch (e: ErrnoException) {
                throw e
            }
            if (n > 0) {
                ImageMetadataRedactor.zeroOverlappingRanges(data, n, offset, ranges)
            }
            return n
        }

        override fun onRelease() {
            runCatching { sourcePfd.close() }
        }
    }

    // ---- Cursor Sanitizers (Provider & In-App) -----------------------------

    private fun findRedactedColumnIndices(cursor: Cursor): Set<Int> {
        val names = runCatching { cursor.columnNames }.getOrNull() ?: return emptySet()
        val indices = HashSet<Int>()
        names.forEachIndexed { idx, col ->
            if (col.lowercase(Locale.ROOT) in SENSITIVE_CURSOR_COLUMNS) {
                indices.add(idx)
            }
        }
        return indices
    }

    private fun sanitizeProviderCursorIfNeeded(cursor: Cursor): Cursor? {
        if (cursor is MetadataRedactingCursor || cursor is InAppRedactingCursor) return cursor
        val redactedIndices = findRedactedColumnIndices(cursor)
        if (redactedIndices.isEmpty()) return null
        return MetadataRedactingCursor(cursor, redactedIndices)
    }

    private fun sanitizeInAppCursorIfNeeded(cursor: Cursor): Cursor? {
        if (cursor is InAppRedactingCursor || cursor is MetadataRedactingCursor) return cursor
        val redactedIndices = findRedactedColumnIndices(cursor)
        if (redactedIndices.isEmpty()) return null
        return InAppRedactingCursor(cursor, redactedIndices)
    }

    private class InAppRedactingCursor(
        delegate: Cursor,
        private val redactedCols: Set<Int>,
    ) : CursorWrapper(delegate) {

        override fun isNull(columnIndex: Int): Boolean =
            if (columnIndex in redactedCols) true else super.isNull(columnIndex)

        override fun getType(columnIndex: Int): Int =
            if (columnIndex in redactedCols) Cursor.FIELD_TYPE_NULL else super.getType(columnIndex)

        override fun getString(columnIndex: Int): String? =
            if (columnIndex in redactedCols) null else super.getString(columnIndex)

        override fun copyStringToBuffer(columnIndex: Int, buffer: CharArrayBuffer?) {
            if (columnIndex in redactedCols) {
                if (buffer != null) buffer.sizeCopied = 0
            } else {
                super.copyStringToBuffer(columnIndex, buffer)
            }
        }

        override fun getShort(columnIndex: Int): Short =
            if (columnIndex in redactedCols) 0 else super.getShort(columnIndex)

        override fun getInt(columnIndex: Int): Int =
            if (columnIndex in redactedCols) 0 else super.getInt(columnIndex)

        override fun getLong(columnIndex: Int): Long =
            if (columnIndex in redactedCols) 0L else super.getLong(columnIndex)

        override fun getFloat(columnIndex: Int): Float =
            if (columnIndex in redactedCols) 0f else super.getFloat(columnIndex)

        override fun getDouble(columnIndex: Int): Double =
            if (columnIndex in redactedCols) 0.0 else super.getDouble(columnIndex)

        override fun getBlob(columnIndex: Int): ByteArray? =
            if (columnIndex in redactedCols) null else super.getBlob(columnIndex)
    }

    private class MetadataRedactingCursor(
        delegate: Cursor,
        private val redactedCols: Set<Int>,
    ) : CrossProcessCursorWrapper(delegate) {

        override fun getWindow(): CursorWindow? = null

        override fun onMove(oldPosition: Int, newPosition: Int): Boolean = true

        override fun fillWindow(position: Int, window: CursorWindow) {
            if (position < 0 || position >= count) return
            val oldPos = getPosition()
            val numCols = columnCount
            window.clear()
            window.startPosition = position
            if (!window.setNumColumns(numCols)) return

            if (moveToPosition(position)) {
                do {
                    if (!window.allocRow()) break
                    val row = getPosition()
                    var rowOk = true
                    for (col in 0 until numCols) {
                        val putOk = if (col in redactedCols) {
                            window.putNull(row, col)
                        } else {
                            when (super.getType(col)) {
                                Cursor.FIELD_TYPE_NULL -> window.putNull(row, col)
                                Cursor.FIELD_TYPE_INTEGER -> window.putLong(super.getLong(col), row, col)
                                Cursor.FIELD_TYPE_FLOAT -> window.putDouble(super.getDouble(col), row, col)
                                Cursor.FIELD_TYPE_BLOB -> {
                                    val b = super.getBlob(col)
                                    if (b != null) window.putBlob(b, row, col) else window.putNull(row, col)
                                }
                                else -> {
                                    val s = super.getString(col)
                                    if (s != null) window.putString(s, row, col) else window.putNull(row, col)
                                }
                            }
                        }
                        if (!putOk) {
                            window.freeLastRow()
                            rowOk = false
                            break
                        }
                    }
                    if (!rowOk) break
                } while (moveToNext())
            }
            moveToPosition(oldPos)
        }

        override fun isNull(columnIndex: Int): Boolean =
            if (columnIndex in redactedCols) true else super.isNull(columnIndex)

        override fun getType(columnIndex: Int): Int =
            if (columnIndex in redactedCols) Cursor.FIELD_TYPE_NULL else super.getType(columnIndex)

        override fun getString(columnIndex: Int): String? =
            if (columnIndex in redactedCols) null else super.getString(columnIndex)

        override fun getShort(columnIndex: Int): Short =
            if (columnIndex in redactedCols) 0 else super.getShort(columnIndex)

        override fun getInt(columnIndex: Int): Int =
            if (columnIndex in redactedCols) 0 else super.getInt(columnIndex)

        override fun getLong(columnIndex: Int): Long =
            if (columnIndex in redactedCols) 0L else super.getLong(columnIndex)

        override fun getFloat(columnIndex: Int): Float =
            if (columnIndex in redactedCols) 0f else super.getFloat(columnIndex)

        override fun getDouble(columnIndex: Int): Double =
            if (columnIndex in redactedCols) 0.0 else super.getDouble(columnIndex)

        override fun getBlob(columnIndex: Int): ByteArray? =
            if (columnIndex in redactedCols) null else super.getBlob(columnIndex)
    }
}

/**
 * 计算图片、视频与实况照片文件中所有 Metadata 所在的 `[start, end)` 字节区间，保持像素与音视频容器结构合法可解码。
 */
internal object ImageMetadataRedactor {

    private val STRUCTURAL_TIFF_TAGS = setOf(
        "ImageWidth",
        "ImageLength",
        "BitsPerSample",
        "Compression",
        "PhotometricInterpretation",
        "StripOffsets",
        "SamplesPerPixel",
        "RowsPerStrip",
        "StripByteCounts",
        "PlanarConfiguration",
        "TileWidth",
        "TileLength",
        "TileOffsets",
        "TileByteCounts",
        "SubIFDs",
        "JpegInterchangeFormat",
        "JpegInterchangeFormatLength",
        "YCbCrCoefficients",
        "YCbCrSubSampling",
        "YCbCrPositioning",
        "ReferenceBlackWhite",
        "NewSubfileType",
        "SubfileType",
        "TransferFunction",
        "WhitePoint",
        "PrimaryChromaticities",
        "ColorSpace",
        "PixelXDimension",
        "PixelYDimension",
        "DNGVersion",
        "DNGBackwardVersion",
        "CFARepeatPatternDim",
        "CFAPattern",
        "CFAPlaneColor",
        "CFALayout",
        "LinearizationTable",
        "BlackLevelRepeatDim",
        "BlackLevel",
        "WhiteLevel",
        "DefaultScale",
        "DefaultCropOrigin",
        "DefaultCropSize",
        "ColorMatrix1",
        "ColorMatrix2",
        "ActiveArea",
    )

    private val EXIF_METADATA_TAGS: List<String> by lazy {
        val tags = LinkedHashSet<String>()
        for (field in ExifInterface::class.java.fields) {
            if (!Modifier.isStatic(field.modifiers) || field.type != String::class.java) continue
            if (!field.name.startsWith("TAG_")) continue
            val tagName = runCatching { field.get(null) as? String }.getOrNull() ?: continue
            if (tagName !in STRUCTURAL_TIFF_TAGS) {
                tags.add(tagName)
            }
        }
        tags.add("Xmp")
        tags.add("MakerNote")
        tags.add("UserComment")
        tags.toList()
    }

    private val PNG_METADATA_CHUNKS = setOf("eXIf", "tEXt", "zTXt", "iTXt", "tIME")
    private val WEBP_METADATA_CHUNKS = setOf("EXIF", "XMP ")
    private val ISOBMFF_IMAGE_BRANDS = setOf(
        "heic", "heix", "hevc", "hevx", "heim", "heis", "mif1", "msf1", "avif", "avis", "crx ",
    )
    private val ISO_CONTAINER_BOXES = setOf("moov", "trak", "edts", "mdia", "udta", "moof", "traf")
    private val ISO_HEADER_TIME_BOXES = setOf("mvhd", "tkhd", "mdhd")
    private val ISO_LEAF_METADATA_BOXES = setOf(
        "\u00A9xyz", "xyz ", "loci", "gps ", "gps0", "XMP_", "XMP ", "xml ", "bxml",
        "exif", "Exif", "smta", "SDLN",
        "\u00A9day", "\u00A9mak", "\u00A9mod", "\u00A9swr", "\u00A9ART", "\u00A9cmt",
        "\u00A9wrt", "\u00A9nam", "\u00A9alb", "\u00A9gen", "\u00A9cpy",
        "auth", "titl", "dscp", "perf", "albm", "yrrc", "kywd", "cprt",
    )
    private val META_CHILD_BOXES = setOf(
        "hdlr", "keys", "ilst", "xml ", "bxml", "pitm", "iinf", "iloc", "iref", "idat", "dinf",
    )
    private val ILST_SUB_BOXES = setOf("data", "mean", "name", "itif")

    fun computeRedactionRanges(file: File): LongArray {
        if (!file.isFile || !file.canRead()) return LongArray(0)
        return runCatching {
            FileInputStream(file).use { computeRedactionRanges(it.fd) }
        }.getOrDefault(LongArray(0))
    }

    fun computeRedactionRanges(fd: FileDescriptor): LongArray {
        if (!fd.valid()) return LongArray(0)
        val fileSize = runCatching { Os.fstat(fd).st_size }.getOrDefault(-1L)
        if (fileSize <= 16L) return LongArray(0)

        val magic = ByteArray(16)
        val headLen = runCatching { Os.pread(fd, magic, 0, 16, 0L) }.getOrDefault(0)
        if (headLen < 12) return LongArray(0)

        val rawRanges = ArrayList<LongRange>()

        when {
            isJpeg(magic) -> collectJpegMetadataRanges(fd, fileSize, rawRanges)
            isPng(magic) -> collectPngMetadataRanges(fd, fileSize, rawRanges)
            isWebp(magic) -> collectWebpMetadataRanges(fd, fileSize, rawRanges)
            isIsoContainer(magic) -> {
                if (ascii(magic, 8, 4) in ISOBMFF_IMAGE_BRANDS) {
                    collectExifInterfaceRanges(fd, fileSize, rawRanges)
                }
                collectIsoMediaMetadataRanges(fd, 0L, fileSize, rawRanges, 0)
            }
            isTiffOrRaw(magic) -> collectExifInterfaceRanges(fd, fileSize, rawRanges)
            else -> return LongArray(0)
        }

        if ((isJpeg(magic) || isPng(magic) || isWebp(magic)) && rawRanges.isEmpty()) {
            collectExifInterfaceRanges(fd, fileSize, rawRanges)
        }

        return normalizeRanges(rawRanges, fileSize)
    }

    /** 检查待抹除区间是否仍存在非零字节；若底层 FUSE 已完成清零则无需重复创建代理描述符。 */
    fun hasAnyNonZeroInRanges(fd: FileDescriptor, ranges: LongArray): Boolean {
        if (ranges.isEmpty()) return false
        val probeBuf = ByteArray(4096)
        var i = 0
        while (i + 1 < ranges.size) {
            var cur = ranges[i]
            val end = ranges[i + 1]
            while (cur < end) {
                val len = minOf(probeBuf.size.toLong(), end - cur).toInt()
                val n = runCatching { Os.pread(fd, probeBuf, 0, len, cur) }.getOrDefault(0)
                if (n <= 0) break
                for (k in 0 until n) {
                    if (probeBuf[k] != 0.toByte()) return true
                }
                cur += n
            }
            i += 2
        }
        return false
    }

    private fun isJpeg(b: ByteArray): Boolean =
        (b[0].toInt() and 0xFF) == 0xFF &&
            (b[1].toInt() and 0xFF) == 0xD8 &&
            (b[2].toInt() and 0xFF) == 0xFF

    private fun isPng(b: ByteArray): Boolean =
        (b[0].toInt() and 0xFF) == 0x89 &&
            b[1] == 0x50.toByte() &&
            b[2] == 0x4E.toByte() &&
            b[3] == 0x47.toByte() &&
            b[4] == 0x0D.toByte() &&
            b[5] == 0x0A.toByte() &&
            b[6] == 0x1A.toByte() &&
            b[7] == 0x0A.toByte()

    private fun isWebp(b: ByteArray): Boolean =
        ascii(b, 0, 4) == "RIFF" && ascii(b, 8, 4) == "WEBP"

    private fun isIsoContainer(b: ByteArray): Boolean =
        ascii(b, 4, 4) == "ftyp"

    private fun isTiffOrRaw(b: ByteArray): Boolean {
        val b0 = b[0].toInt() and 0xFF
        val b1 = b[1].toInt() and 0xFF
        val b2 = b[2].toInt() and 0xFF
        val b3 = b[3].toInt() and 0xFF
        return (b0 == 0x49 && b1 == 0x49 && (b2 == 0x2A || b2 == 0x52 || b2 == 0x55) && b3 == 0x00) ||
            (b0 == 0x4D && b1 == 0x4D && b2 == 0x00 && (b3 == 0x2A || b3 == 0x4F))
    }

    private fun collectJpegMetadataRanges(
        fd: FileDescriptor,
        fileSize: Long,
        out: MutableList<LongRange>,
    ) {
        val buf = ByteArray(4)
        var pos = 2L
        var safety = 0
        while (pos + 4 <= fileSize && safety++ < 4096) {
            if (Os.pread(fd, buf, 0, 4, pos) < 2) break
            if ((buf[0].toInt() and 0xFF) != 0xFF) break
            val marker = buf[1].toInt() and 0xFF
            if (marker == 0xFF) {
                pos += 1
                continue
            }
            if (marker == 0xDA || marker == 0xD9) break
            if (marker == 0x01 || marker in 0xD0..0xD8) {
                pos += 2
                continue
            }
            if (pos + 4 > fileSize) break
            val segLen = ((buf[2].toInt() and 0xFF) shl 8) or (buf[3].toInt() and 0xFF)
            if (segLen < 2) break
            val payloadStart = pos + 4
            val segEnd = (pos + 2 + segLen).coerceAtMost(fileSize)
            val isMetadataSegment = marker == 0xE1 ||
                marker in 0xE3..0xED ||
                marker == 0xEF ||
                marker == 0xFE
            if (isMetadataSegment && segEnd > payloadStart) {
                out.add(payloadStart until segEnd)
            }
            pos += 2L + segLen
        }

        // 动态照片 / 实况照片（Motion Photo / MicroVideo / Live Photo）：扫描 JPEG 尾部内嵌 MP4 流并抹除其容器元数据
        findEmbeddedMp4Offset(fd, pos, fileSize)?.let { mp4Offset ->
            collectIsoMediaMetadataRanges(fd, mp4Offset, fileSize, out, 0)
        }
    }

    private fun findEmbeddedMp4Offset(fd: FileDescriptor, fromPos: Long, fileSize: Long): Long? {
        val maxTailScan = 32L * 1024L * 1024L
        val scanStart = maxOf(fromPos.coerceAtLeast(2L), fileSize - maxTailScan)
        if (fileSize - scanStart < 24L) return null
        val chunk = ByteArray(64 * 1024)
        val nextHdr = ByteArray(8)
        var cursor = scanStart
        while (cursor + 12L <= fileSize) {
            val toRead = minOf(chunk.size.toLong(), fileSize - cursor).toInt()
            val n = runCatching { Os.pread(fd, chunk, 0, toRead, cursor) }.getOrDefault(0)
            if (n < 12) break
            var i = 4
            while (i + 8 <= n) {
                if (chunk[i] == 0x66.toByte() &&
                    chunk[i + 1] == 0x74.toByte() &&
                    chunk[i + 2] == 0x79.toByte() &&
                    chunk[i + 3] == 0x70.toByte()
                ) {
                    val ftypSize = u32be(chunk, i - 4)
                    val boxStart = cursor + (i - 4).toLong()
                    val nextBoxPos = boxStart + ftypSize
                    if (ftypSize in 12L..512L && nextBoxPos + 8L <= fileSize) {
                        val m = runCatching { Os.pread(fd, nextHdr, 0, 8, nextBoxPos) }.getOrDefault(0)
                        if (m == 8 && isPrintableFourCc(nextHdr, 4)) {
                            return boxStart
                        }
                    }
                }
                i++
            }
            if (n < chunk.size) break
            cursor += (n - 12).coerceAtLeast(1)
        }
        return null
    }

    private fun isPrintableFourCc(b: ByteArray, offset: Int): Boolean {
        for (k in 0 until 4) {
            val c = b[offset + k].toInt() and 0xFF
            if (c !in 0x20..0x7E) return false
        }
        return true
    }

    private fun collectPngMetadataRanges(
        fd: FileDescriptor,
        fileSize: Long,
        out: MutableList<LongRange>,
    ) {
        val hdr = ByteArray(8)
        var pos = 8L
        var safety = 0
        while (pos + 12 <= fileSize && safety++ < 8192) {
            if (Os.pread(fd, hdr, 0, 8, pos) < 8) break
            val len = u32be(hdr, 0)
            if (len < 0L || pos + 12L + len > fileSize) break
            val type = ascii(hdr, 4, 4)
            if (type == "IEND") break
            if (type in PNG_METADATA_CHUNKS && len > 0L) {
                out.add((pos + 8L) until (pos + 8L + len))
            }
            pos += 12L + len
        }
    }

    private fun collectWebpMetadataRanges(
        fd: FileDescriptor,
        fileSize: Long,
        out: MutableList<LongRange>,
    ) {
        val hdr = ByteArray(8)
        var pos = 12L
        var safety = 0
        while (pos + 8 <= fileSize && safety++ < 4096) {
            if (Os.pread(fd, hdr, 0, 8, pos) < 8) break
            val fourCC = ascii(hdr, 0, 4)
            val chunkSize = u32le(hdr, 4)
            if (chunkSize < 0L || pos + 8L + chunkSize > fileSize) break
            if (fourCC in WEBP_METADATA_CHUNKS && chunkSize > 0L) {
                out.add((pos + 8L) until (pos + 8L + chunkSize))
            }
            val padded = chunkSize + (chunkSize and 1L)
            pos += 8L + padded
        }
    }

    private fun collectExifInterfaceRanges(
        fd: FileDescriptor,
        fileSize: Long,
        out: MutableList<LongRange>,
    ) {
        val dupPfd = runCatching { ParcelFileDescriptor.dup(fd) }.getOrNull() ?: return
        try {
            runCatching { Os.lseek(dupPfd.fileDescriptor, 0L, OsConstants.SEEK_SET) }
            val exif = runCatching { ExifInterface(dupPfd.fileDescriptor) }.getOrNull() ?: return
            for (tag in EXIF_METADATA_TAGS) {
                val range = runCatching { exif.getAttributeRange(tag) }.getOrNull() ?: continue
                if (range.size == 2 && range[0] >= 0L && range[1] > 0L) {
                    val start = range[0]
                    val end = (range[0] + range[1]).coerceAtMost(fileSize)
                    if (end > start) out.add(start until end)
                }
            }
            val thumbRange = runCatching { exif.thumbnailRange }.getOrNull()
            if (thumbRange != null && thumbRange.size == 2 && thumbRange[0] >= 0L && thumbRange[1] > 0L) {
                val start = thumbRange[0]
                val end = (thumbRange[0] + thumbRange[1]).coerceAtMost(fileSize)
                if (end > start) out.add(start until end)
            }
        } finally {
            runCatching { dupPfd.close() }
        }
    }

    private fun collectIsoMediaMetadataRanges(
        fd: FileDescriptor,
        startPos: Long,
        endPos: Long,
        out: MutableList<LongRange>,
        depth: Int,
    ) {
        if (depth > 7 || endPos - startPos < 8L) return
        val hdr = ByteArray(32)
        var pos = startPos
        var safety = 0
        while (pos + 8L <= endPos && safety++ < 4096) {
            val n = runCatching { Os.pread(fd, hdr, 0, minOf(32L, endPos - pos).toInt(), pos) }
                .getOrDefault(0)
            if (n < 8) break
            var boxSize = u32be(hdr, 0)
            val boxType = ascii(hdr, 4, 4)
            var headerLen = 8L
            if (boxSize == 1L) {
                if (n < 16) break
                boxSize = i64be(hdr, 8)
                headerLen = 16L
            } else if (boxSize == 0L) {
                boxSize = endPos - pos
            }
            if (boxSize < headerLen || pos + boxSize > endPos) break
            val boxEnd = pos + boxSize
            val payloadStart = pos + headerLen

            when {
                boxType in ISO_CONTAINER_BOXES -> {
                    collectIsoMediaMetadataRanges(fd, payloadStart, boxEnd, out, depth + 1)
                }
                boxType == "meta" -> {
                    val childOffset = if (n >= headerLen.toInt() + 8 &&
                        ascii(hdr, headerLen.toInt() + 4, 4) in META_CHILD_BOXES
                    ) {
                        payloadStart
                    } else {
                        payloadStart + 4L
                    }
                    if (childOffset + 8L <= boxEnd) {
                        collectIsoMediaMetadataRanges(fd, childOffset, boxEnd, out, depth + 1)
                    }
                }
                boxType == "ilst" -> {
                    collectIlstDataRanges(fd, payloadStart, boxEnd, out)
                }
                boxType in ISO_HEADER_TIME_BOXES -> {
                    if (n >= headerLen.toInt() + 1) {
                        val version = hdr[headerLen.toInt()].toInt() and 0xFF
                        val timeStart = payloadStart + 4L
                        val timeEnd = if (version == 1) timeStart + 16L else timeStart + 8L
                        if (timeEnd <= boxEnd) {
                            out.add(timeStart until timeEnd)
                        }
                    }
                }
                boxType in ISO_LEAF_METADATA_BOXES || boxType.startsWith("\u00A9") -> {
                    if (boxEnd > payloadStart) {
                        out.add(payloadStart until boxEnd)
                    }
                }
                boxType == "uuid" && boxSize > headerLen + 16L -> {
                    out.add((payloadStart + 16L) until boxEnd)
                }
            }
            pos = boxEnd
        }
    }

    private fun collectIlstDataRanges(
        fd: FileDescriptor,
        startPos: Long,
        endPos: Long,
        out: MutableList<LongRange>,
    ) {
        val hdr = ByteArray(16)
        var itemPos = startPos
        var itemSafety = 0
        while (itemPos + 8L <= endPos && itemSafety++ < 1024) {
            if (runCatching { Os.pread(fd, hdr, 0, 8, itemPos) }.getOrDefault(0) < 8) break
            val itemSize = u32be(hdr, 0)
            if (itemSize < 8L || itemPos + itemSize > endPos) break
            val itemEnd = itemPos + itemSize

            var childPos = itemPos + 8L
            var childSafety = 0
            var recognizedSubBox = false
            while (childPos + 8L <= itemEnd && childSafety++ < 64) {
                if (runCatching { Os.pread(fd, hdr, 0, 8, childPos) }.getOrDefault(0) < 8) break
                val childSize = u32be(hdr, 0)
                val childType = ascii(hdr, 4, 4)
                if (childSize < 8L || childPos + childSize > itemEnd || childType !in ILST_SUB_BOXES) {
                    break
                }
                recognizedSubBox = true
                if (childType == "data" && childSize > 16L) {
                    out.add((childPos + 16L) until (childPos + childSize))
                }
                childPos += childSize
            }
            if (!recognizedSubBox && itemEnd > itemPos + 8L) {
                out.add((itemPos + 8L) until itemEnd)
            }
            itemPos = itemEnd
        }
    }

    private fun normalizeRanges(ranges: List<LongRange>, fileSize: Long): LongArray {
        if (ranges.isEmpty()) return LongArray(0)
        val sorted = ranges
            .mapNotNull { r ->
                val s = r.first.coerceAtLeast(0L)
                val e = (r.last + 1L).coerceAtMost(fileSize)
                if (e > s) s to e else null
            }
            .sortedBy { it.first }
        if (sorted.isEmpty()) return LongArray(0)

        val merged = ArrayList<Pair<Long, Long>>(sorted.size)
        var curStart = sorted[0].first
        var curEnd = sorted[0].second
        for (i in 1 until sorted.size) {
            val (s, e) = sorted[i]
            if (s <= curEnd) {
                if (e > curEnd) curEnd = e
            } else {
                merged.add(curStart to curEnd)
                curStart = s
                curEnd = e
            }
        }
        merged.add(curStart to curEnd)

        val flat = LongArray(merged.size * 2)
        merged.forEachIndexed { idx, (s, e) ->
            flat[idx * 2] = s
            flat[idx * 2 + 1] = e
        }
        return flat
    }

    fun mergeRanges(a: LongArray, b: LongArray): LongArray {
        if (a.isEmpty()) return b
        if (b.isEmpty()) return a
        val list = ArrayList<LongRange>((a.size + b.size) / 2)
        var i = 0
        while (i + 1 < a.size) {
            if (a[i + 1] > a[i]) list.add(a[i] until a[i + 1])
            i += 2
        }
        i = 0
        var maxEnd = 0L
        while (i + 1 < b.size) {
            if (b[i + 1] > b[i]) list.add(b[i] until b[i + 1])
            if (b[i + 1] > maxEnd) maxEnd = b[i + 1]
            i += 2
        }
        for (v in a) if (v > maxEnd) maxEnd = v
        return normalizeRanges(list, maxEnd)
    }

    fun zeroOverlappingRanges(
        data: ByteArray,
        bytesRead: Int,
        readOffset: Long,
        ranges: LongArray,
    ) {
        val readEnd = readOffset + bytesRead
        var i = 0
        while (i + 1 < ranges.size) {
            val rStart = ranges[i]
            val rEnd = ranges[i + 1]
            if (rStart >= readEnd) break
            if (rEnd > readOffset) {
                val from = (maxOf(rStart, readOffset) - readOffset).toInt()
                val to = (minOf(rEnd, readEnd) - readOffset).toInt().coerceAtMost(bytesRead)
                if (to > from) {
                    data.fill(0, from, to)
                }
            }
            i += 2
        }
    }

    private fun ascii(b: ByteArray, offset: Int, len: Int): String =
        String(b, offset, len, Charsets.ISO_8859_1)

    private fun u32be(b: ByteArray, o: Int): Long =
        ((b[o].toLong() and 0xFFL) shl 24) or
            ((b[o + 1].toLong() and 0xFFL) shl 16) or
            ((b[o + 2].toLong() and 0xFFL) shl 8) or
            (b[o + 3].toLong() and 0xFFL)

    private fun u32le(b: ByteArray, o: Int): Long =
        (b[o].toLong() and 0xFFL) or
            ((b[o + 1].toLong() and 0xFFL) shl 8) or
            ((b[o + 2].toLong() and 0xFFL) shl 16) or
            ((b[o + 3].toLong() and 0xFFL) shl 24)

    private fun i64be(b: ByteArray, o: Int): Long =
        (u32be(b, o) shl 32) or u32be(b, o + 4)
}
