package com.scanx.app

import com.google.android.gms.tasks.Tasks
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.translate.TranslateLanguage

/** On-device language detection for translation and read aloud. Blocking: off the main thread. */
object Lang {
    private val client by lazy { LanguageIdentification.getClient() }

    /** A language tag such as "fr", "en" or "zh", or "" when unsure. */
    fun detect(text: String): String {
        val sample = text.take(2000)
        if (sample.isBlank()) return ""
        val han = sample.count { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN }
        if (han >= 4 && han * 3 >= sample.count { it.isLetter() }) return "zh"
        return try {
            Tasks.await(client.identifyLanguage(sample)).takeIf { it != "und" }?.substringBefore('-').orEmpty()
        } catch (e: Exception) {
            ""
        }
    }

    /** ML Kit translation code for a detected tag, or null when translation doesn't support it. */
    fun translateCode(tag: String): String? = TranslateLanguage.fromLanguageTag(tag)
}
