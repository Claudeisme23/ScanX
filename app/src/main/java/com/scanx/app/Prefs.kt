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

    // ---- Quick send, amount currency, word lookup language ----

    private fun sp(ctx: Context) = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    const val SEND_EMAIL = "email"
    const val SEND_WHATSAPP = "whatsapp"

    /** (kind, address or number); the address is "" until it is set up. */
    fun quickSend(ctx: Context): Pair<String, String> =
        sp(ctx).getString("qs_kind", SEND_EMAIL).orEmpty() to sp(ctx).getString("qs_to", "").orEmpty()

    fun setQuickSend(ctx: Context, kind: String, to: String) =
        sp(ctx).edit().putString("qs_kind", kind).putString("qs_to", to).apply()

    /** "" = the currency written on the scan. */
    fun currency(ctx: Context) = sp(ctx).getString("currency", "").orEmpty()

    fun setCurrency(ctx: Context, c: String) = sp(ctx).edit().putString("currency", c).apply()

    /** Language words are looked up into; "" = the app's language. */
    fun lookupTarget(ctx: Context) = sp(ctx).getString("lookup_to", "").orEmpty()

    fun setLookupTarget(ctx: Context, tag: String) = sp(ctx).edit().putString("lookup_to", tag).apply()

    // ---- Scan clean-up for new scans ----

    /** Filter applied to new camera and gallery pages; Magic clean unless the user turns it off. */
    fun scanFilter(ctx: Context) = sp(ctx).getInt("scan_filter", Filters.MAGIC)

    fun setScanFilter(ctx: Context, kind: Int) = sp(ctx).edit().putInt("scan_filter", kind).apply()

    fun autoRotate(ctx: Context) = sp(ctx).getBoolean("auto_rotate", true)

    fun setAutoRotate(ctx: Context, on: Boolean) = sp(ctx).edit().putBoolean("auto_rotate", on).apply()

    fun blurCheck(ctx: Context) = sp(ctx).getBoolean("blur_check", true)

    fun setBlurCheck(ctx: Context, on: Boolean) = sp(ctx).edit().putBoolean("blur_check", on).apply()
}
