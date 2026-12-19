package killua.dev.confundo.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.test.platform.app.InstrumentationRegistry
import com.highcapable.yukihookapi.hook.factory.prefs
import java.util.UUID
import killua.dev.arsenal.core.coroutine.DefaultDispatcherProvider
import killua.dev.arsenal.core.coroutine.DispatcherProvider
import killua.dev.arsenal.data.settings.SettingsStore
import killua.dev.confundo.ui.pages.home.FieldKeys
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test

class RefreshBatchTest {
    @Test
    fun onlyEligibleAppsEmitOneCombinedChange() = runBlocking(Dispatchers.Unconfined) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dispatchers = object : DispatcherProvider by DefaultDispatcherProvider() {
            override val io = Dispatchers.Unconfined
        }
        val store = object : DataStore<Preferences> {
            override val data = flowOf(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                error("Unexpected settings write")
        }
        val repository = ConfigRepository(dispatchers, context, SettingsStore(store, this))
        val prefix = "test.refresh.${UUID.randomUUID()}"
        val packages = List(5) { "$prefix.$it" }
        val events = mutableListOf<Map<String, Boolean>>()
        try {
            packages.forEachIndexed { index, pkg ->
                context.prefs(pkg).edit {
                    putBoolean(FieldKeys.ENABLED, index in setOf(1, 3, 4))
                    putBoolean(FieldKeys.AUTO_RESET, index >= 2)
                }
            }
            val collector = launch(start = CoroutineStart.UNDISPATCHED) {
                repository.enabledChanges().first { event ->
                    events.add(event)
                    packages[0] in event
                }
            }
            repository.refreshEligibleApps(packages.take(3).toSet())
            repository.refreshEligibleApps(packages.toSet())
            // A separate write marks the end of the batch in the event stream.
            repository.setEnabled(packages[0], true)
            withTimeout(5_000) { collector.join() }
            assertEquals(
                listOf(mapOf(packages[3] to true, packages[4] to true), mapOf(packages[0] to true)),
                events,
            )
        } finally {
            packages.forEach { context.prefs(it).edit { clear() } }
        }
    }
}
