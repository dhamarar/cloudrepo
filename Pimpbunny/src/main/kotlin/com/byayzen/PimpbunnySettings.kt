// ! Bu araç @ByAyzen tarafından | @Cs-GizliKeyif için yazılmıştır.
package com.byayzen

import android.app.AlertDialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.lagradost.cloudstream3.MainActivity

data class PimpbunnyCategory(
    val key: String,
    val name: String,
    val path: String,
    val defaultEnabled: Boolean
)

object PimpbunnySettings {
    const val PREFS_NAME = "pimpbunny_settings"
    private const val KEY_ENABLED_CATEGORIES = "enabled_categories"
    private const val KEY_FETCH_MODEL_RECS = "fetch_model_recommendations"

    val ALL_CATEGORIES: List<PimpbunnyCategory> = listOf(
        PimpbunnyCategory("videos", "Newest Videos", "/videos", true),
        PimpbunnyCategory("featured", "Featured Videos", "/", true),
        PimpbunnyCategory("models", "Newest Models", "/onlyfans-creators/", true),
        PimpbunnyCategory("4k", "4K", "/categories/4k/", true),
        PimpbunnyCategory("exclusive", "Exclusive", "/categories/exclusive/", true),
        PimpbunnyCategory("anal", "Anal", "/categories/anal/", false),
        PimpbunnyCategory("asian", "Asian", "/categories/asian/", false),
        PimpbunnyCategory("bbc", "BBC", "/categories/bbc/", false),
        PimpbunnyCategory("bdsm", "BDSM", "/categories/bdsm/", false),
        PimpbunnyCategory("big-boobs", "Big Boobs", "/categories/big-boobs/", false),
        PimpbunnyCategory("bizarre-porn", "Bizarre", "/categories/bizarre-porn/", false),
        PimpbunnyCategory("blowjob", "Blowjob", "/categories/blowjob/", false),
        PimpbunnyCategory("bunnies", "Bunnies", "/categories/bunnies/", false),
        PimpbunnyCategory("bwc", "BWC", "/categories/bwc/", false),
        PimpbunnyCategory("cosplay", "Cosplay", "/categories/cosplay/", false),
        PimpbunnyCategory("deep-throat", "Deep Throat", "/categories/deep-throat/", false),
        PimpbunnyCategory("double-penetration", "Double Penetration", "/categories/double-penetration/", false),
        PimpbunnyCategory("feet", "Feet", "/categories/feet/", false),
        PimpbunnyCategory("fetish", "Fetish", "/categories/fetish/", false),
        PimpbunnyCategory("gang-bang", "Gang Bang", "/categories/gang-bang/", false),
        PimpbunnyCategory("latina", "Latina", "/categories/latina/", false),
        PimpbunnyCategory("lesbian", "Lesbian", "/categories/lesbian/", false),
        PimpbunnyCategory("masturbation", "Masturbation", "/categories/masturbation/", false),
        PimpbunnyCategory("milf", "MILF", "/categories/milf/", false),
        PimpbunnyCategory("outdoor", "Outdoor", "/categories/outdoor/", false),
        PimpbunnyCategory("pawg", "PAWG", "/categories/pawg/", false),
        PimpbunnyCategory("petite", "Petite", "/categories/petite/", false),
        PimpbunnyCategory("seduction", "Seduction", "/categories/seduction/", false),
        PimpbunnyCategory("sex", "Sex", "/categories/sex/", false),
        PimpbunnyCategory("striptease", "Striptease", "/categories/striptease/", false),
        PimpbunnyCategory("teen", "Teen", "/categories/teen/", false),
        PimpbunnyCategory("threesome", "Threesome", "/categories/threesome/", false)
    )

    val DEFAULT_ENABLED_KEYS: Set<String> =
        ALL_CATEGORIES.filter { it.defaultEnabled }.map { it.key }.toSet()

    private val ALL_KEYS: Set<String> = ALL_CATEGORIES.map { it.key }.toSet()

    private fun prefs(context: Context?) =
        (context ?: PimpbunnyPlugin.appContextOrNull())
            ?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getEnabledKeys(context: Context? = null): Set<String> {
        val sp = prefs(context) ?: return DEFAULT_ENABLED_KEYS
        if (!sp.contains(KEY_ENABLED_CATEGORIES)) {
            return DEFAULT_ENABLED_KEYS
        }
        val saved = sp.getStringSet(KEY_ENABLED_CATEGORIES, null)
            ?.filter { it in ALL_KEYS }
            ?.toSet()
        return if (saved.isNullOrEmpty()) setOf("videos") else saved
    }

    fun saveEnabledKeys(context: Context? = null, keys: Set<String>) {
        val sanitized = keys.filter { it in ALL_KEYS }.toSet().ifEmpty { setOf("videos") }
        prefs(context)?.edit()
            ?.putStringSet(KEY_ENABLED_CATEGORIES, HashSet(sanitized))
            ?.apply()
    }

    fun getEnabledCategories(context: Context? = null): List<PimpbunnyCategory> {
        val enabled = getEnabledKeys(context)
        return ALL_CATEGORIES.filter { it.key in enabled }
            .ifEmpty { listOf(ALL_CATEGORIES.first()) }
    }

    fun isFetchModelRecommendations(context: Context? = null): Boolean =
        prefs(context)?.getBoolean(KEY_FETCH_MODEL_RECS, false) ?: false

    fun setFetchModelRecommendations(context: Context? = null, enabled: Boolean) {
        prefs(context)?.edit()
            ?.putBoolean(KEY_FETCH_MODEL_RECS, enabled)
            ?.apply()
    }
}

class PimpbunnySettingsDialog(
    private val activity: AppCompatActivity,
    private val onSave: () -> Unit = {}
) {
    private val colorBg = "#1A1C1E"
    private val colorSurface = "#24272B"
    private val colorAccent = "#FF4D8D"
    private val colorSecondary = "#2F3542"
    private val fontBold = Typeface.create("sans-serif", Typeface.BOLD)

    private fun dpToPx(dp: Int): Int = (dp * activity.resources.displayMetrics.density).toInt()

    private fun createRoundedDrawable(color: String, radiusDp: Int = 12): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpToPx(radiusDp).toFloat()
            setColor(Color.parseColor(color))
        }
    }

    private fun applyTvEffect(view: View) {
        view.isFocusable = true
        view.setOnFocusChangeListener { v, hasFocus ->
            (v.background as? GradientDrawable)?.let { gd ->
                if (hasFocus) {
                    gd.setStroke(dpToPx(2), Color.WHITE)
                    v.scaleX = 1.02f
                    v.scaleY = 1.02f
                } else {
                    gd.setStroke(0, Color.TRANSPARENT)
                    v.scaleX = 1f
                    v.scaleY = 1f
                }
            }
        }
    }

    fun show() {
        val screenWidth = activity.resources.displayMetrics.widthPixels
        val dialogWidth = minOf(dpToPx(380), screenWidth - dpToPx(32))
        val screenHeight = activity.resources.displayMetrics.heightPixels
        val listMaxHeight = minOf(dpToPx(320), (screenHeight * 0.45f).toInt())

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = createRoundedDrawable(colorBg, 20)
            setPadding(dpToPx(20), dpToPx(20), dpToPx(20), dpToPx(18))
            layoutParams = ViewGroup.LayoutParams(dialogWidth, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        root.addView(TextView(activity).apply {
            text = "Pimpbunny Settings"
            setTextColor(Color.WHITE)
            textSize = 20f
            typeface = fontBold
            setPadding(0, 0, 0, dpToPx(4))
        })

        val statusText = TextView(activity).apply {
            setTextColor(Color.parseColor("#B0B7C3"))
            textSize = 12f
            setPadding(0, 0, 0, dpToPx(12))
        }
        root.addView(statusText)

        // Toggle extra model recommendation requests
        val modelRecCheck = CheckBox(activity).apply {
            text = "Ambil rekomendasi dari halaman model (lebih lambat)"
            isChecked = PimpbunnySettings.isFetchModelRecommendations(activity)
            setTextColor(Color.WHITE)
            textSize = 13f
            buttonTintList = ColorStateList.valueOf(Color.parseColor(colorAccent))
            isFocusable = true
        }
        root.addView(modelRecCheck, LinearLayout.LayoutParams(-1, -2).apply {
            bottomMargin = dpToPx(10)
        })

        root.addView(View(activity).apply {
            setBackgroundColor(Color.parseColor("#333840"))
        }, LinearLayout.LayoutParams(-1, dpToPx(1)).apply { bottomMargin = dpToPx(10) })

        root.addView(TextView(activity).apply {
            text = "Kategori yang ditampilkan di beranda:"
            setTextColor(Color.WHITE)
            textSize = 13f
            typeface = fontBold
            setPadding(0, 0, 0, dpToPx(8))
        })

        // Quick selection buttons
        val quickRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val btnAll = Button(activity).apply {
            text = "Semua"
            isAllCaps = false
            setTextColor(Color.WHITE)
            textSize = 12f
            background = createRoundedDrawable(colorSecondary, 8)
            applyTvEffect(this)
        }
        val btnDefault = Button(activity).apply {
            text = "Default"
            isAllCaps = false
            setTextColor(Color.WHITE)
            textSize = 12f
            background = createRoundedDrawable(colorSecondary, 8)
            applyTvEffect(this)
        }
        val btnMinimal = Button(activity).apply {
            text = "Minimal"
            isAllCaps = false
            setTextColor(Color.WHITE)
            textSize = 12f
            background = createRoundedDrawable(colorSecondary, 8)
            applyTvEffect(this)
        }
        quickRow.addView(btnAll, LinearLayout.LayoutParams(0, dpToPx(36), 1f).apply { marginEnd = dpToPx(6) })
        quickRow.addView(btnDefault, LinearLayout.LayoutParams(0, dpToPx(36), 1f).apply { marginEnd = dpToPx(6) })
        quickRow.addView(btnMinimal, LinearLayout.LayoutParams(0, dpToPx(36), 1f))
        root.addView(quickRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dpToPx(10) })

        // Scrollable category checklist
        val currentEnabled = PimpbunnySettings.getEnabledKeys(activity)
        val checkMap = LinkedHashMap<String, CheckBox>()

        val listContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = createRoundedDrawable(colorSurface, 12)
            setPadding(dpToPx(8), dpToPx(6), dpToPx(8), dpToPx(6))
        }

        val listScroll = ScrollView(activity).apply {
            addView(listContainer)
        }

        fun updateCounter() {
            val activeCount = checkMap.values.count { it.isChecked }
            statusText.text = "Kategori aktif: $activeCount / ${PimpbunnySettings.ALL_CATEGORIES.size}"
        }

        PimpbunnySettings.ALL_CATEGORIES.forEach { category ->
            val cb = CheckBox(activity).apply {
                text = category.name
                isChecked = category.key in currentEnabled
                setTextColor(Color.WHITE)
                textSize = 14f
                setPadding(dpToPx(6), dpToPx(8), dpToPx(6), dpToPx(8))
                buttonTintList = ColorStateList.valueOf(Color.parseColor(colorAccent))
                isFocusable = true
                setOnCheckedChangeListener { _, _ -> updateCounter() }
            }
            checkMap[category.key] = cb
            listContainer.addView(cb, LinearLayout.LayoutParams(-1, -2))
        }
        updateCounter()

        root.addView(listScroll, LinearLayout.LayoutParams(-1, listMaxHeight).apply {
            bottomMargin = dpToPx(14)
        })

        // Action buttons
        val actionRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val btnCancel = Button(activity).apply {
            text = "Batal"
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = createRoundedDrawable(colorSecondary, 10)
            applyTvEffect(this)
        }
        val btnSave = Button(activity).apply {
            text = "Simpan"
            isAllCaps = false
            setTextColor(Color.WHITE)
            typeface = fontBold
            background = createRoundedDrawable(colorAccent, 10)
            applyTvEffect(this)
        }
        actionRow.addView(btnCancel, LinearLayout.LayoutParams(0, dpToPx(44), 1f).apply { marginEnd = dpToPx(8) })
        actionRow.addView(btnSave, LinearLayout.LayoutParams(0, dpToPx(44), 1f))
        root.addView(actionRow, LinearLayout.LayoutParams(-1, -2))

        val dialog = AlertDialog.Builder(activity).setView(root).create()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        btnAll.setOnClickListener {
            checkMap.values.forEach { it.isChecked = true }
            updateCounter()
        }
        btnDefault.setOnClickListener {
            checkMap.forEach { (key, cb) -> cb.isChecked = key in PimpbunnySettings.DEFAULT_ENABLED_KEYS }
            updateCounter()
        }
        btnMinimal.setOnClickListener {
            checkMap.forEach { (key, cb) -> cb.isChecked = key == "videos" }
            updateCounter()
        }
        btnCancel.setOnClickListener { dialog.dismiss() }
        btnSave.setOnClickListener {
            val selected = checkMap.filterValues { it.isChecked }.keys
            if (selected.isEmpty()) {
                Toast.makeText(activity, "Minimal 1 kategori harus aktif.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            PimpbunnySettings.saveEnabledKeys(activity, selected)
            PimpbunnySettings.setFetchModelRecommendations(activity, modelRecCheck.isChecked)
            onSave()
            Toast.makeText(
                activity,
                "Pengaturan disimpan (${selected.size} kategori aktif).",
                Toast.LENGTH_SHORT
            ).show()
            MainActivity.reloadHomeEvent.invoke(true)
            dialog.dismiss()
        }

        dialog.show()
    }
}
