package com.indoav

import android.app.Activity
import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import java.lang.ref.WeakReference

@CloudstreamPlugin
class IndoavPlugin : Plugin() {
    companion object {
        private var appContextField: Context? = null
        private var activityRef: WeakReference<Activity>? = null

        val appContext: Context?
            get() = appContextField

        val currentActivity: Activity?
            get() = activityRef?.get()
    }

    override fun load(context: Context) {
        appContextField = context.applicationContext ?: context
        if (context is Activity) {
            activityRef = WeakReference(context)
        }
        registerMainAPI(Indoav())
    }
}
