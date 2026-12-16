package com.mitaku

import android.app.Activity
import android.content.Context
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import java.lang.ref.WeakReference

@CloudstreamPlugin
class MitakuPlugin : Plugin() {
    companion object {
        lateinit var appContext: Context
            private set

        private var activityRef: WeakReference<Activity>? = null
        val currentActivity: Activity?
            get() = activityRef?.get()
    }

    override fun load(context: Context) {
        appContext = context.applicationContext ?: context
        if (context is Activity) {
            activityRef = WeakReference(context)
        }

        registerMainAPI(Mitaku())
        registerExtractorAPI(ByseSayeveumExtractor())
        registerExtractorAPI(ByseBxpwayExtractor())

        this.openSettings = { ctx ->
            val act = ctx as? Activity
            if (act != null) {
                activityRef = WeakReference(act)
                MitakuSettingsDialog(act) {
                    MainActivity.reloadHomeEvent.invoke(true)
                }.show()
            }
        }
    }
}
