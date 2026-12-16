package com.kraptor

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.lagradost.cloudstream3.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

object PornHubSettings {
    const val PREFS_NAME = "pornhub_settings"
    const val KEY_USER = "username"
    const val KEY_PASS = "password"
    const val KEY_COOKIES = "cookies"
    const val KEY_USER_AGENT = "user_agent"
    const val KEY_SHOW_CARD_DURATION = "show_card_duration"

    const val DEFAULT_USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

    private fun resolveContext(context: Context?): Context? =
        context ?: PornHubPlugin.appContextOrNull()

    private fun prefs(context: Context?) =
        resolveContext(context)?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getUsername(context: Context? = null): String =
        prefs(context)?.getString(KEY_USER, "")?.trim().orEmpty()

    fun getPassword(context: Context? = null): String =
        prefs(context)?.getString(KEY_PASS, "")?.trim().orEmpty()

    fun saveCredentials(context: Context? = null, username: String, password: String) {
        prefs(context)?.edit()
            ?.putString(KEY_USER, username.trim())
            ?.putString(KEY_PASS, password)
            ?.apply()
    }

    fun getCookie(context: Context? = null): String =
        prefs(context)?.getString(KEY_COOKIES, "")?.trim().orEmpty()

    fun getCookieMap(context: Context? = null): Map<String, String> =
        parseCookieString(getCookie(context))

    fun saveCookie(context: Context? = null, cookie: String) {
        prefs(context)?.edit()
            ?.putString(KEY_COOKIES, cookie.trim())
            ?.apply()
    }

    fun getUserAgent(context: Context? = null): String =
        prefs(context)?.getString(KEY_USER_AGENT, DEFAULT_USER_AGENT)
            ?.takeIf { it.isNotBlank() } ?: DEFAULT_USER_AGENT

    fun saveUserAgent(context: Context? = null, ua: String) {
        if (ua.isNotBlank()) {
            prefs(context)?.edit()
                ?.putString(KEY_USER_AGENT, ua.trim())
                ?.apply()
        }
    }

    fun isShowCardDuration(context: Context? = null): Boolean =
        prefs(context)?.getBoolean(KEY_SHOW_CARD_DURATION, true) ?: true

    fun setShowCardDuration(context: Context? = null, enabled: Boolean) {
        prefs(context)?.edit()
            ?.putBoolean(KEY_SHOW_CARD_DURATION, enabled)
            ?.apply()
    }

    fun clearAuth(context: Context? = null) {
        prefs(context)?.edit()
            ?.remove(KEY_COOKIES)
            ?.remove(KEY_USER_AGENT)
            ?.apply()
    }

    fun hasAnyCookie(context: Context? = null): Boolean =
        getCookie(context).isNotBlank()

    fun hasLoggedInCookie(context: Context? = null): Boolean {
        val map = getCookieMap(context)
        return !map["il"].isNullOrBlank() ||
            (!map["__l"].isNullOrBlank() && !map["__s"].isNullOrBlank())
    }

    fun getSessionStatusLabel(context: Context? = null): String {
        val map = getCookieMap(context)
        val raw = getCookie(context)
        return when {
            !map["il"].isNullOrBlank() -> "Sesi: Terautentikasi (cookie il aktif)"
            !map["__l"].isNullOrBlank() && !map["__s"].isNullOrBlank() ->
                "Sesi: Cookie login tersimpan (verifikasi disarankan)"
            raw.isNotBlank() -> "Sesi: Cookie parsial tersimpan (verifikasi disarankan)"
            else -> "Sesi: Belum Login"
        }
    }
}

class PornHubSettingsDialog(
    private val activity: AppCompatActivity,
    private val onSave: () -> Unit
) {
    private val colorBg = "#1A1C1E"
    private val colorAccent = "#FF9000"
    private val colorWebView = "#2A4B7C"
    private val colorVerify = "#2D6A4F"
    private val fontBold = Typeface.create("sans-serif", Typeface.BOLD)

    private fun dpToPx(dp: Int): Int = (dp * activity.resources.displayMetrics.density).toInt()

    private fun createRoundedDrawable(color: String, radius: Float = 12f): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpToPx(radius.toInt()).toFloat()
            setColor(Color.parseColor(color))
        }
    }

    private fun createEditText(
        hint: String,
        current: String,
        isPassword: Boolean = false
    ): EditText {
        return EditText(activity).apply {
            setHint(hint)
            setText(current)
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
            background = createRoundedDrawable("#2A2C2E", 8f)
            setPadding(dpToPx(12), dpToPx(10), dpToPx(12), dpToPx(10))
            textSize = 14f
            isFocusable = true
            isFocusableInTouchMode = true
            if (isPassword) {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            setOnFocusChangeListener { v, hasFocus ->
                (v.background as? GradientDrawable)?.setStroke(if (hasFocus) dpToPx(2) else 0, Color.WHITE)
            }
        }
    }

    private fun applyTvEffect(view: View) {
        view.isFocusable = true
        view.setOnFocusChangeListener { v, hasFocus ->
            if (v.background is GradientDrawable) {
                val gd = v.background as GradientDrawable
                if (hasFocus) {
                    gd.setStroke(dpToPx(3), Color.WHITE)
                    v.scaleX = 1.03f
                    v.scaleY = 1.03f
                } else {
                    gd.setStroke(0, Color.TRANSPARENT)
                    v.scaleX = 1f
                    v.scaleY = 1f
                }
            }
        }
    }

    fun show() {
        val scroll = ScrollView(activity).apply {
            background = createRoundedDrawable(colorBg, 20f)
        }

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpToPx(24), dpToPx(24), dpToPx(24), dpToPx(24))
            layoutParams = ViewGroup.LayoutParams(dpToPx(380), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        scroll.addView(root)

        root.addView(TextView(activity).apply {
            text = "PornHub Settings"
            setTextColor(Color.WHITE)
            textSize = 20f
            typeface = fontBold
            setPadding(0, 0, 0, dpToPx(6))
        })

        val statusView = TextView(activity).apply {
            text = PornHubSettings.getSessionStatusLabel(activity)
            setTextColor(
                if (PornHubSettings.hasLoggedInCookie(activity)) Color.parseColor("#80ED99")
                else Color.parseColor("#FFB703")
            )
            textSize = 13f
            setPadding(0, 0, 0, dpToPx(14))
        }
        root.addView(statusView)

        root.addView(TextView(activity).apply {
            text = "Email / Username (opsional, untuk auto-fill WebView)"
            setTextColor(Color.GRAY)
            textSize = 11f
        })
        val userEdit = createEditText("Email / Username", PornHubSettings.getUsername(activity))
        root.addView(userEdit, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dpToPx(10) })

        root.addView(TextView(activity).apply {
            text = "Password (opsional, untuk auto-fill WebView)"
            setTextColor(Color.GRAY)
            textSize = 11f
        })
        val passEdit = createEditText("Password", PornHubSettings.getPassword(activity), isPassword = true)
        root.addView(passEdit, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dpToPx(12) })

        val durationCheck = CheckBox(activity).apply {
            text = "Tampilkan durasi video di judul card"
            isChecked = PornHubSettings.isShowCardDuration(activity)
            setTextColor(Color.WHITE)
            textSize = 13f
            buttonTintList = android.content.res.ColorStateList.valueOf(Color.parseColor(colorAccent))
            isFocusable = true
        }
        root.addView(durationCheck, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dpToPx(14) })

        val btnLogin = Button(activity).apply {
            text = "Login via WebView"
            setTextColor(Color.WHITE)
            background = createRoundedDrawable(colorWebView, 12f)
            applyTvEffect(this)
        }
        root.addView(btnLogin, LinearLayout.LayoutParams(-1, dpToPx(44)).apply { bottomMargin = dpToPx(10) })

        val btnVerify = Button(activity).apply {
            text = "Verifikasi Sesi (Feeds)"
            setTextColor(Color.WHITE)
            background = createRoundedDrawable(colorVerify, 12f)
            applyTvEffect(this)
        }
        root.addView(btnVerify, LinearLayout.LayoutParams(-1, dpToPx(44)).apply { bottomMargin = dpToPx(10) })

        val btnLogout = Button(activity).apply {
            text = "Hapus Cookie (Log Out)"
            setTextColor(Color.parseColor("#FF8989"))
            background = createRoundedDrawable("#331A1A", 12f)
            applyTvEffect(this)
        }
        root.addView(btnLogout, LinearLayout.LayoutParams(-1, dpToPx(44)).apply { bottomMargin = dpToPx(10) })

        val btnSave = Button(activity).apply {
            text = "Simpan"
            setTextColor(Color.BLACK)
            typeface = fontBold
            background = createRoundedDrawable(colorAccent, 12f)
            applyTvEffect(this)
        }
        root.addView(btnSave, LinearLayout.LayoutParams(-1, dpToPx(46)))

        val dialog = AlertDialog.Builder(activity).setView(scroll).create()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        fun persistFields() {
            val user = userEdit.text.toString().trim()
            val pass = passEdit.text.toString()
            PornHubSettings.saveCredentials(activity, user, pass)
            PornHubSettings.setShowCardDuration(activity, durationCheck.isChecked)
        }

        btnLogin.setOnClickListener {
            persistFields()
            val user = userEdit.text.toString().trim()
            val pass = passEdit.text.toString()
            CoroutineScope(Dispatchers.Main).launch {
                val cookie = pornhubWebViewLogin(activity, user, pass, forceRefresh = true)
                statusView.text = PornHubSettings.getSessionStatusLabel(activity)
                statusView.setTextColor(
                    if (PornHubSettings.hasLoggedInCookie(activity)) Color.parseColor("#80ED99")
                    else Color.parseColor("#FFB703")
                )
                if (cookie.isNotBlank()) {
                    onSave()
                    Toast.makeText(activity, "Cookie PornHub berhasil disimpan!", Toast.LENGTH_SHORT).show()
                    MainActivity.reloadHomeEvent.invoke(true)
                } else {
                    Toast.makeText(activity, "Login dibatalkan atau cookie belum tersimpan.", Toast.LENGTH_SHORT).show()
                }
            }
        }

        btnVerify.setOnClickListener {
            Toast.makeText(activity, "Memeriksa sesi ke Feeds PornHub...", Toast.LENGTH_SHORT).show()
            CoroutineScope(Dispatchers.IO).launch {
                val result = verifyPornHubSession(activity)
                withContext(Dispatchers.Main) {
                    statusView.text = result.message
                    statusView.setTextColor(
                        if (result.ok) Color.parseColor("#80ED99")
                        else Color.parseColor("#FF8989")
                    )
                    Toast.makeText(activity, result.message, Toast.LENGTH_LONG).show()
                }
            }
        }

        btnLogout.setOnClickListener {
            clearPornHubCookie(activity)
            onSave()
            statusView.text = PornHubSettings.getSessionStatusLabel(activity)
            statusView.setTextColor(Color.parseColor("#FFB703"))
            Toast.makeText(activity, "Cookie PornHub dihapus.", Toast.LENGTH_SHORT).show()
            MainActivity.reloadHomeEvent.invoke(true)
        }

        btnSave.setOnClickListener {
            persistFields()
            onSave()
            Toast.makeText(activity, "Pengaturan disimpan.", Toast.LENGTH_SHORT).show()
            MainActivity.reloadHomeEvent.invoke(true)
            dialog.dismiss()
        }

        dialog.show()
    }
}
