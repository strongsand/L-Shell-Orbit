package io.github.strongsand.lshell

import android.app.Application
import android.content.res.Configuration

/** Beacon Mode can collect without any Activity, so its readings are observed from the process start. */
class OrbitApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        OrbitWidgetUpdates.observeHost(this)
    }

    /** Language, font scale and, before Android 12, theme are resolved when a widget is drawn. */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        OrbitWidgetUpdates.requestUpdate(this)
    }
}
