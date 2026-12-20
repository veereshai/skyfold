package ai.skyfold.core

import java.text.Normalizer

internal object Text {
    private val nonWord = Regex("[^\\p{L}\\p{N}]+")

    fun normalize(s: String): String =
        Normalizer.normalize(s, Normalizer.Form.NFKD)
            .replace(Regex("\\p{M}+"), "")
            .lowercase()
            .replace(nonWord, " ")
            .trim()

    fun tokens(s: String): List<String> = normalize(s).split(' ').filter { it.isNotEmpty() }

    /** 0..1 similarity between a spoken phrase and a label, both already normalised. */
    fun matchScore(query: String, label: String): Double {
        if (query.isEmpty() || label.isEmpty()) return 0.0
        if (query == label) return 1.0
        val compactQ = query.replace(" ", "")
        val compactL = label.replace(" ", "")
        if (compactQ == compactL) return 0.97
        if (label.startsWith(query)) return 0.9
        if (Regex("\\b" + Regex.escape(query) + "\\b").containsMatchIn(label)) return 0.85
        if (compactL.contains(compactQ) && compactQ.length >= 3) return 0.75
        val qt = query.split(' ').toSet()
        val lt = label.split(' ').toSet()
        val overlap = qt.intersect(lt).size.toDouble() / qt.size
        val edit = 1.0 - levenshtein(compactQ, compactL).toDouble() / maxOf(compactQ.length, compactL.length)
        return maxOf(overlap * 0.8, if (edit >= 0.75) edit * 0.8 else 0.0)
    }

    fun levenshtein(a: String, b: String): Int {
        var prev = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val cur = IntArray(b.length + 1)
            cur[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = minOf(cur[j - 1] + 1, prev[j] + 1, prev[j - 1] + cost)
            }
            prev = cur
        }
        return prev[b.length]
    }
}
