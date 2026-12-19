package killua.dev.confundo.data

import android.content.Context
import javax.inject.Inject
import killua.dev.arsenal.appmanager.auto.NewAppHandler
import killua.dev.arsenal.appmanager.auto.NewAppInfo
import killua.dev.arsenal.appmanager.auto.NewAppPolicy
import killua.dev.arsenal.data.settings.SettingsStore
import killua.dev.arsenal.spi.annotation.SpiImpl

@SpiImpl
class NewAppSpoofHandler @Inject constructor(
    private val store: SettingsStore,
    private val repository: ConfigRepository,
) : NewAppHandler {
    override val policy = NewAppPolicy(
        includeSystemApps = false,
        enabled = store.loadedGate(ConfundoSettings.spoofNewApps),
    )

    override suspend fun onNewAppInstalled(context: Context, app: NewAppInfo) {
        repository.applyRandom(app.packageName, autoReset = true, newApp = true)
    }
}
