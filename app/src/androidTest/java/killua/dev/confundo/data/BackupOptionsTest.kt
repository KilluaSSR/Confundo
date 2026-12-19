package killua.dev.confundo.data

import androidx.datastore.preferences.core.booleanPreferencesKey
import killua.dev.confundo.ui.pages.home.FieldKeys
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupOptionsTest {
    private val globalKey = booleanPreferencesKey(ConfundoSettings.nativeHookEnabled.name)
    private val newAppsKey = booleanPreferencesKey(ConfundoSettings.spoofNewApps.name)
    private val screenCaptureUserKey = booleanPreferencesKey(ConfundoSettings.blockScreenCaptureUser.name)
    private val screenCaptureSystemKey = booleanPreferencesKey(ConfundoSettings.blockScreenCaptureSystem.name)

    @Test
    fun globalAndAppFlagsRoundTripIndependently() {
        for (global in listOf(true, false)) {
            val settings = BackupRepository.booleanJson {
                when (it) {
                    ConfundoSettings.nativeHookEnabled -> global
                    ConfundoSettings.spoofNewApps -> !global
                    ConfundoSettings.blockScreenCaptureUser -> global
                    ConfundoSettings.blockScreenCaptureSystem -> !global
                    else -> it.default
                }
            }
            assertEquals(global, settings.getBoolean("nativeHookEnabled"))
            assertEquals(!global, settings.getBoolean("spoofNewApps"))
            assertEquals(global, settings.getBoolean("blockScreenCaptureUser"))
            assertEquals(!global, settings.getBoolean("blockScreenCaptureSystem"))
            val updates = BackupRepository.booleanUpdates(JSONObject(settings.toString()))
            assertEquals(global, updates[globalKey])
            assertEquals(!global, updates[newAppsKey])
            assertEquals(global, updates[screenCaptureUserKey])
            assertEquals(!global, updates[screenCaptureSystemKey])

            val app = ConfigRepository.AppConfig(enabled = true, nativeHookEnabled = !global)
            val json = BackupRepository.appOptionsJson(app)
            assertEquals(!global, json.getBoolean("nativeHookEnabled"))
            assertEquals(!global, BackupRepository.appOptions(json)[FieldKeys.NATIVE_HOOK_ENABLED])
        }
    }

    @Test
    fun legacyBackupDoesNotOverwriteMissingSettings() {
        val updates = BackupRepository.booleanUpdates(JSONObject("""{"dynamicColor":false}"""))
        assertNull(updates[globalKey])
        assertNull(updates[newAppsKey])
        assertNull(updates[screenCaptureUserKey])
        assertNull(updates[screenCaptureSystemKey])
        assertEquals(false, updates[booleanPreferencesKey(ConfundoSettings.dynamicColor.name)])
        val app = BackupRepository.appOptions(JSONObject("""{"nativeHookEnabled":true}"""))
        assertEquals(true, app[FieldKeys.NATIVE_HOOK_ENABLED])
        assertFalse(app.containsKey(FieldKeys.INJECT_MODE))
        assertTrue(BackupRepository.appOptions(JSONObject()).isEmpty())
    }

    @Test
    fun disabledAppWithOnlyModeChangeIsRetained() {
        val empty = ConfigRepository.AppConfig()
        assertFalse(empty.hasBackupData())
        assertTrue(empty.copy(nativeHookEnabled = true).hasBackupData())
        val app = empty.copy(injectMode = InjectMode.SYSTEM_SERVER)
        assertTrue(app.hasBackupData())
        val restored = BackupRepository.appOptions(BackupRepository.appOptionsJson(app))
        assertEquals(false, restored[FieldKeys.ENABLED])
        assertEquals(InjectMode.SYSTEM_SERVER.storage, restored[FieldKeys.INJECT_MODE])
    }
}
