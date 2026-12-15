package com.asupan

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class AsupanPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(Asupan())
        registerExtractorAPI(PeeplayerExtractor())
        registerExtractorAPI(PeestreamExtractor())
        registerExtractorAPI(FirestreamExtractor())
        registerExtractorAPI(VidaraExtractor())
        registerExtractorAPI(VidaraSoExtractor())
        registerExtractorAPI(VidaraBnvcExtractor())
        registerExtractorAPI(EmbedOriginExtractor())
        registerExtractorAPI(StreamOriginExtractor())
        registerExtractorAPI(ByseExtractor())
        registerExtractorAPI(YStreamExtractor())
        registerExtractorAPI(LplaygoExtractor())
        registerExtractorAPI(LulustreamExtractor())
        registerExtractorAPI(LuluvdoExtractor())
        registerExtractorAPI(PlaymogoExtractor())
        registerExtractorAPI(BigdoodProxyExtractor())
    }
}
