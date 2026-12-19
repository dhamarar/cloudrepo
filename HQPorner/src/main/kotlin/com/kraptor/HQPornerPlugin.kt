// ! Bu araç @Kraptor123 tarafından | @Cs-GizliKeyif için yazılmıştır.
package com.kraptor

import android.app.Activity
import android.content.Context
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import java.lang.ref.WeakReference

@CloudstreamPlugin
class HQPornerPlugin : Plugin() {
    companion object {
        @Volatile
        var appContextOrNull: Context? = null
            private set

        private var activityRef: WeakReference<Activity>? = null
        val currentActivity: Activity?
            get() = activityRef?.get()
    }

    override fun load(context: Context) {
        appContextOrNull = context.applicationContext ?: context
        if (context is Activity) {
            activityRef = WeakReference(context)
        }

        registerMainAPI(HQPorner())
        registerExtractorAPI(MyDaddyExtractor())

        this.openSettings = { ctx ->
            val act = ctx as? Activity
            if (act != null) {
                activityRef = WeakReference(act)
                HQPornerSettingsDialog(act) {
                    MainActivity.reloadHomeEvent.invoke(true)
                }.show()
            }
        }
    }
}