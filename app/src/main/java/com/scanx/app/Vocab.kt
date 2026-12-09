package com.scanx.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Words looked up in scans, kept in filesDir/vocab.json. Disk work: off the main thread. */
data class Word(val word: String, val translation: String, val from: String, val to: String, val source: String, val date: Long)

object VocabStore {
    private fun file(ctx: Context) = File(ctx.filesDir, "vocab.json")

    fun list(ctx: Context): List<Word> = try {
        val arr = JSONArray(file(ctx).takeIf { it.exists() }?.readText() ?: "[]")
        (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            Word(o.getString("w"), o.getString("t"), o.optString("f"), o.optString("to"), o.optString("s"), o.optLong("d"))
        }
    } catch (e: Exception) {
        emptyList()
    }

    private fun save(ctx: Context, words: List<Word>) {
        val arr = JSONArray()
        words.forEach {
            arr.put(JSONObject().put("w", it.word).put("t", it.translation).put("f", it.from)
                .put("to", it.to).put("s", it.source).put("d", it.date))
        }
        val tmp = File(ctx.filesDir, "vocab.tmp")
        tmp.writeText(arr.toString())
        tmp.renameTo(file(ctx))
    }

    /** Newest first; the same word into the same language is kept once. */
    fun add(ctx: Context, w: Word) =
        save(ctx, listOf(w) + list(ctx).filterNot { it.word.equals(w.word, true) && it.to == w.to })

    fun remove(ctx: Context, w: Word) = save(ctx, list(ctx).filterNot { it.word == w.word && it.to == w.to })

    fun clear(ctx: Context) = save(ctx, emptyList())

    fun toCsv(words: List<Word>): String {
        fun q(s: String) = "\"" + s.replace("\"", "\"\"") + "\""
        return (listOf("word,translation,from,to,scan") +
            words.map { listOf(it.word, it.translation, it.from, it.to, it.source).joinToString(",") { s -> q(s) } })
            .joinToString("\r\n")
    }

    /** Tab-separated front and back, which Anki and most flashcard apps import directly. */
    fun toFlashcards(words: List<Word>): String {
        fun clean(s: String) = s.replace('\t', ' ').replace('\n', ' ')
        return (listOf("#separator:tab", "#html:false") + words.map { "${clean(it.word)}\t${clean(it.translation)}" })
            .joinToString("\n")
    }
}
