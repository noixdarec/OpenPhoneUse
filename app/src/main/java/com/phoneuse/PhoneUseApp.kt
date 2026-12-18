package com.phoneuse

import android.app.Application
import com.phoneuse.app.AppGraph
import com.phoneuse.i18n.Lang
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.osmdroid.config.Configuration
import java.io.File

class PhoneUseApp : Application() {
    override fun onCreate() {
        super.onCreate()
        updateLanguage(resources.configuration)
        // OSM tile policy: identify the app; keep tiles in the cache dir (no storage permission needed).
        Configuration.getInstance().apply {
            userAgentValue = "PhoneUse/${BuildConfig.VERSION_NAME}"
            osmdroidBasePath = File(cacheDir, "osmdroid")
            osmdroidTileCache = File(cacheDir, "osmdroid/tiles")
        }
        AppGraph.init(this)
        com.phoneuse.elder.ElderConfigStore.init(this)
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
            runCatching {
                val base = AppGraph.settings.compatibleBaseUrl.first()
                if (base.isBlank()) {
                    AppGraph.settings.saveCompatibleServer(
                        com.phoneuse.elder.ElderConfigStore.OPENROUTER_BASE_URL,
                        "",
                    )
                    AppGraph.settings.setAuthMode(com.phoneuse.app.AuthMode.COMPATIBLE)
                    AppGraph.settings.setModel(com.phoneuse.elder.ElderConfigStore.current(this@PhoneUseApp).openRouterModel)
                }
            }
        }
        com.phoneuse.understand.UnderstandScheduler.ensureSweep(this)
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        updateLanguage(newConfig)
    }

    /** A per-app language (Android 13+) wins: a configuration change can carry the system's languages instead. */
    private fun updateLanguage(config: android.content.res.Configuration) {
        val perApp = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            getSystemService(android.app.LocaleManager::class.java).applicationLocales
        } else {
            android.os.LocaleList.getEmptyLocaleList()
        }
        Lang.update(if (perApp.isEmpty) config.locales else perApp)
        com.phoneuse.i18n.Region.update(android.content.res.Resources.getSystem().configuration.locales)
    }
}
