package de.venice.kinogo

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class KinogoPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(KinogoProvider())
    }
}
