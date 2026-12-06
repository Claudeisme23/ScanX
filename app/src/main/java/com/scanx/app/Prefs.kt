package com.scanx.app

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat

/** Theme and interface language. The language is stored by AppCompat itself. */
object Prefs {
    private const val FILE = "scanx"
    private const val THEME = "theme"

    const val THEME_SYSTEM = 0
    const val THEME_LIGHT = 1
    const val THEME_DARK = 2

    fun theme(ctx: Context) =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getInt(THEME, THEME_DARK)

    fun setTheme(ctx: Context, value: Int) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putInt(THEME, value).apply()
        applyTheme(value)
    }

    fun applyTheme(value: Int) = AppCompatDelegate.setDefaultNightMode(
        when (value) {
            THEME_LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
            THEME_DARK -> AppCompatDelegate.MODE_NIGHT_YES
            else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        }
    )

    private const val OCR = "ocr_mode"

    fun ocrMode(ctx: Context) = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getInt(OCR, Ocr.AUTO)

    fun setOcrMode(ctx: Context, value: Int) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putInt(OCR, value).apply()
        Ocr.mode = value
    }

    /** "" = follow the phone, otherwise "en" or "fr". */
    fun language(): String = AppCompatDelegate.getApplicationLocales().toLanguageTags().substringBefore('-')

    fun setLanguage(tag: String) = AppCompatDelegate.setApplicationLocales(
        if (tag.isEmpty()) LocaleListCompat.getEmptyLocaleList() else LocaleListCompat.forLanguageTags(tag)
    )
}
