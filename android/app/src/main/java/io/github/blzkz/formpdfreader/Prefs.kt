package io.github.blzkz.formpdfreader

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate

/** App settings (the Settings tab). */
object Prefs {
    private const val THEME = "theme"
    private const val CONTINUOUS_XFA = "continuous_xfa"
    private const val SCAN_FILTER = "scan_filter"
    private const val SCAN_OCR = "scan_ocr"
    private const val SCAN_QUALITY = "scan_quality"

    private fun prefs(c: Context) = c.getSharedPreferences("settings", Context.MODE_PRIVATE)

    /** One of the AppCompatDelegate.MODE_NIGHT_* values. */
    fun themeMode(c: Context): Int =
        prefs(c).getInt(THEME, AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)

    fun setThemeMode(c: Context, mode: Int) {
        prefs(c).edit().putInt(THEME, mode).apply()
        AppCompatDelegate.setDefaultNightMode(mode)
    }

    /** Shows dynamic XFA forms as one continuous page (as on the desktop). */
    fun continuousXfa(c: Context): Boolean = prefs(c).getBoolean(CONTINUOUS_XFA, true)

    fun setContinuousXfa(c: Context, value: Boolean) {
        prefs(c).edit().putBoolean(CONTINUOUS_XFA, value).apply()
    }

    /** The last filter used when scanning (the name of a ScanFilter). */
    fun scanFilter(c: Context): String = prefs(c).getString(SCAN_FILTER, null) ?: "COLOR"

    fun setScanFilter(c: Context, name: String) {
        prefs(c).edit().putString(SCAN_FILTER, name).apply()
    }

    /** Read the text (OCR) of scanned documents (on by default). */
    fun scanOcr(c: Context): Boolean = prefs(c).getBoolean(SCAN_OCR, true)

    fun setScanOcr(c: Context, on: Boolean) {
        prefs(c).edit().putBoolean(SCAN_OCR, on).apply()
    }

    /** How much scanned pages are reduced in the PDF (the name of a ScanActivity quality). */
    fun scanQuality(c: Context): String = prefs(c).getString(SCAN_QUALITY, null) ?: "MEDIUM"

    fun setScanQuality(c: Context, name: String) {
        prefs(c).edit().putString(SCAN_QUALITY, name).apply()
    }
}
