package com.PobreFlix

import android.content.Context
import com.PobreFlix.extractor.PobreFlixWeb
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class PobreFlixProvider : Plugin() {
    override fun load(context: Context) {
        PobreFlixWeb.appContext = context.applicationContext
        registerMainAPI(PobreFlix())
    }
}
