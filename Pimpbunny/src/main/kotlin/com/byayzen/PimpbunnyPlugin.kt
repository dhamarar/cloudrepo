// ! Bu araç @ByAyzen tarafından | @Cs-GizliKeyif için yazılmıştır.
package com.byayzen

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import android.content.Context
import androidx.appcompat.app.AppCompatActivity

@CloudstreamPlugin
class PimpbunnyPlugin : Plugin() {
    companion object {
        @Volatile
        private var appContextField: Context? = null

        fun appContextOrNull(): Context? = appContextField
    }

    override fun load(context: Context) {
        appContextField = context.applicationContext ?: context
        registerMainAPI(Pimpbunny())

        this.openSettings = { ctx ->
            val act = ctx as? AppCompatActivity
            if (act != null) {
                PimpbunnySettingsDialog(act).show()
            }
        }
    }
}
