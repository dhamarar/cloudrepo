// ! Bu araç @Kraptor123 tarafından | @Cs-GizliKeyif için yazılmıştır.
package com.kraptor

import android.app.Activity
import android.content.Context
import androidx.appcompat.app.AppCompatActivity
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import java.lang.ref.WeakReference

@CloudstreamPlugin
class PornHubPlugin : Plugin() {
    companion object {
        @Volatile
        private var appContextField: Context? = null

        private var activityRef: WeakReference<Activity>? = null
        val currentActivity: Activity?
            get() = activityRef?.get()

        fun appContextOrNull(): Context? = appContextField
    }

    override fun load(context: Context) {
        appContextField = context.applicationContext ?: context
        if (context is Activity) {
            activityRef = WeakReference(context)
        }

        val api = PornHub()
        registerMainAPI(api)

        this.openSettings = { ctx ->
            val act = ctx as? AppCompatActivity
            if (act != null) {
                activityRef = WeakReference(act)
                PornHubSettingsDialog(act) {
                    api.invalidateSessionCache()
                    MainActivity.reloadHomeEvent.invoke(true)
                }.show()
            }
        }
    }
}