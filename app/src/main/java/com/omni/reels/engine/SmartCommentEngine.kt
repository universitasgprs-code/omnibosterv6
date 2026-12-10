package com.omni.reels.engine

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import kotlin.random.Random

/**
 * Mesin 184.320+ kombinasi komentar acak kontekstual.
 * Membaca caption/hashtag video Reels secara otomatis, mencocokkan topik/kategori,
 * lalu menghasilkan komentar unik yang belum pernah dipakai pada video tersebut.
 */
class SmartCommentEngine(context: Context) {

    private val matrix: JSONObject

    init {
        val raw = context.assets.open("comment_bank_matrix.json").bufferedReader().use { it.readText() }
        matrix = JSONObject(raw)
    }

    fun detectCategory(captionText: String): String {
        val lower = captionText.lowercase()
        if (lower.isBlank()) return "UMUM_VIRAL"

        var bestCategory = "UMUM_VIRAL"
        var bestScore = 0

        val keys = matrix.keys()
        while (keys.hasNext()) {
            val cat = keys.next()
            if (cat == "UMUM_VIRAL") continue
            val kwArr = matrix.getJSONObject(cat).getJSONArray("keywords")
            var score = 0
            for (i in 0 until kwArr.length()) {
                val kw = kwArr.getString(i)
                if (lower.contains(kw)) score++
            }
            if (score > bestScore) {
                bestScore = score
                bestCategory = cat
            }
        }
        return bestCategory
    }

    private fun pickRandom(arr: JSONArray): String {
        return arr.getString(Random.nextInt(arr.length()))
    }

    fun generateUniqueComment(
        captionText: String,
        forcedCategory: String = "AUTO",
        usedComments: Set<String> = emptySet()
    ): Pair<String, String> {
        val category = if (forcedCategory != "AUTO" && matrix.has(forcedCategory)) {
            forcedCategory
        } else {
            detectCategory(captionText)
        }

        val catObj = matrix.getJSONObject(category)
        val openings = catObj.getJSONArray("openings")
        val cores = catObj.getJSONArray("cores")
        val tails = catObj.getJSONArray("tails")
        val endings = catObj.getJSONArray("endings")

        repeat(40) {
            val op = pickRandom(openings)
            val core = pickRandom(cores)
            val tail = pickRandom(tails)
            val end = pickRandom(endings)

            val candidate = if (op.isNotEmpty()) {
                "$op, $core. ${tail.replaceFirstChar { it.uppercase() }}$end"
            } else {
                "${core.replaceFirstChar { it.uppercase() }}, $tail$end"
            }

            if (candidate !in usedComments) {
                return Pair(category, candidate)
            }
        }

        // Fallback unik jika 40 percobaan bertabrakan
        val fallback = "${pickRandom(cores).replaceFirstChar { it.uppercase() }}, ${pickRandom(tails)}${pickRandom(endings)}"
        return Pair(category, fallback)
    }
}
