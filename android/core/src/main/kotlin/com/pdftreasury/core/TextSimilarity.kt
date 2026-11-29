package com.pdftreasury.core

/**
 * Word-level text similarity, the same measure as the desktop app
 * (Python difflib.SequenceMatcher(autojunk=False).ratio() over words).
 */
object TextSimilarity {
    const val WARN_BELOW = 0.90
    const val MIN_SOURCE_CHARS = 40

    private val WORD = Regex("[a-z0-9]+")

    fun words(text: String): List<String> = WORD.findAll(text.lowercase()).map { it.value }.toList()

    fun hasEnoughText(text: String) = text.count { !it.isWhitespace() } >= MIN_SOURCE_CHARS

    fun similarity(a: String, b: String): Double {
        val wa = words(a); val wb = words(b)
        if (wa.isEmpty() && wb.isEmpty()) return 1.0
        val matches = matchingCount(wa, wb)
        return 2.0 * matches / (wa.size + wb.size)
    }

    /** Sum of matching-block sizes, as difflib.get_matching_blocks() computes them. */
    private fun matchingCount(a: List<String>, b: List<String>): Int {
        val b2j = HashMap<String, MutableList<Int>>()
        b.forEachIndexed { j, s -> b2j.getOrPut(s) { mutableListOf() }.add(j) }
        var total = 0
        val queue = ArrayDeque<IntArray>()
        queue.add(intArrayOf(0, a.size, 0, b.size))
        while (queue.isNotEmpty()) {
            val (alo, ahi, blo, bhi) = queue.removeLast()
            // find_longest_match
            var bi = alo; var bj = blo; var bk = 0
            var j2len = HashMap<Int, Int>()
            for (i in alo until ahi) {
                val newJ2len = HashMap<Int, Int>()
                for (j in b2j[a[i]] ?: emptyList()) {
                    if (j < blo) continue
                    if (j >= bhi) break
                    val k = (j2len[j - 1] ?: 0) + 1
                    newJ2len[j] = k
                    if (k > bk) { bi = i - k + 1; bj = j - k + 1; bk = k }
                }
                j2len = newJ2len
            }
            // extend with equal elements at the edges (no junk -> plain equality)
            while (bi > alo && bj > blo && a[bi - 1] == b[bj - 1]) { bi--; bj--; bk++ }
            while (bi + bk < ahi && bj + bk < bhi && a[bi + bk] == b[bj + bk]) bk++
            if (bk > 0) {
                total += bk
                if (alo < bi && blo < bj) queue.add(intArrayOf(alo, bi, blo, bj))
                if (bi + bk < ahi && bj + bk < bhi) queue.add(intArrayOf(bi + bk, ahi, bj + bk, bhi))
            }
        }
        return total
    }
}
