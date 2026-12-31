package com.stardima

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class StarDimaPlugin : Plugin() {
    override fun load(context: Context) {
        appContext = context
        registerMainAPI(StarDima())
    }

    companion object {
        /** Needed to open the hidden WebView that passes Cloudflare. */
        @Volatile
        var appContext: Context? = null
    }
}
