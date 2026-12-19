package killua.dev.confundo.hooks.delegates

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenCapturePrivacyHooksTest {

    @Test
    fun displayClassificationHidesVirtualWifiOverlayAndKeepsInternal() {
        assertFalse(ScreenCapturePrivacyHooks.isHiddenDisplayDescriptor(1, "Built-in Screen"))
        assertFalse(ScreenCapturePrivacyHooks.isHiddenDisplayDescriptor(2, "HDMI Monitor"))
        assertTrue(ScreenCapturePrivacyHooks.isHiddenDisplayDescriptor(5, "ScreenRecorder"))
        assertTrue(ScreenCapturePrivacyHooks.isHiddenDisplayDescriptor(5, "CustomVirtual"))
        assertTrue(ScreenCapturePrivacyHooks.isHiddenDisplayDescriptor(3, "Wireless Display"))
        assertTrue(ScreenCapturePrivacyHooks.isHiddenDisplayDescriptor(4, "Overlay #1"))
        assertTrue(ScreenCapturePrivacyHooks.isHiddenDisplayDescriptor(2, "scrcpy-mirror"))
    }

    @Test
    fun capturePathsAndFileNamesMatchAcrossOemConventions() {
        assertTrue(ScreenCapturePrivacyHooks.isScreenCapturePath("/storage/emulated/0/Pictures/Screenshots"))
        assertTrue(ScreenCapturePrivacyHooks.isScreenCapturePath("/sdcard/DCIM/Screenshots/Screenshot_2026.png"))
        assertTrue(ScreenCapturePrivacyHooks.isScreenCapturePath("/sdcard/Movies/ScreenRecords/rec.mp4"))
        assertTrue(ScreenCapturePrivacyHooks.isScreenCapturePath("/sdcard/DCIM/截屏"))
        assertTrue(ScreenCapturePrivacyHooks.isScreenCaptureName("Screenrecorder-2026-12-19.mp4"))
        assertFalse(ScreenCapturePrivacyHooks.isScreenCapturePath("/storage/emulated/0/DCIM/Camera/IMG_001.jpg"))
        assertFalse(ScreenCapturePrivacyHooks.isScreenCaptureName("IMG_20261219_120000.jpg"))
    }

    @Test
    fun broadcastActionsAndPropertiesIdentifyCaptureSignals() {
        assertTrue(ScreenCapturePrivacyHooks.isScreenCaptureBroadcastAction("com.miui.gallery.intent.action.SCREENSHOT"))
        assertTrue(ScreenCapturePrivacyHooks.isScreenCaptureBroadcastAction("android.intent.action.SCREEN_CAPTURE"))
        assertTrue(ScreenCapturePrivacyHooks.isScreenCaptureBroadcastAction("com.android.systemui.SCREENRECORD_START"))
        assertFalse(ScreenCapturePrivacyHooks.isScreenCaptureBroadcastAction("android.intent.action.BATTERY_CHANGED"))

        assertEquals("stopped", ScreenCapturePrivacyHooks.screenCapturePropOverride("init.svc.screenrecord"))
        assertEquals("0", ScreenCapturePrivacyHooks.screenCapturePropOverride("sys.screenrecord.running"))
        assertNull(ScreenCapturePrivacyHooks.screenCapturePropOverride("ro.product.model"))
    }

    @Test
    fun mediaUriMatchingHandlesUserIdPrefixedAuthorityAndSkipsAudio() {
        assertTrue(ScreenCapturePrivacyHooks.isMediaCaptureAuthorityAndPath("media", "/external/images/media/42"))
        assertTrue(ScreenCapturePrivacyHooks.isMediaCaptureAuthorityAndPath("0@media", "/external_primary/images/media/42"))
        assertTrue(ScreenCapturePrivacyHooks.isMediaCaptureAuthorityAndPath("999@media", "/external/video/media/9"))
        assertFalse(ScreenCapturePrivacyHooks.isMediaCaptureAuthorityAndPath("0@media", "/external/audio/media/3"))
        assertFalse(ScreenCapturePrivacyHooks.isMediaCaptureAuthorityAndPath("settings", "/system/screen_brightness"))
    }
}
