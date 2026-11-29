package com.pdftreasury.core

/** Invalid page-range text; the message is meant for the user. */
class RangeException(message: String) : IllegalArgumentException(message)

object Ranges {
    private val PART = Regex("""(\d+)\s*(?:[-–]\s*(\d+|end))?""", RegexOption.IGNORE_CASE)

    /** "1-3, 5, 8-10" -> [[0,1,2],[4],[7,8,9]] (0-based), with clear errors. */
    fun parse(text: String, nPages: Int): List<List<Int>> {
        val t = text.trim()
        if (t.isEmpty()) throw RangeException("Enter page ranges, for example: 1-3, 5, 8-10")
        val out = mutableListOf<List<Int>>()
        for (raw in t.split(',', ';')) {
            val part = raw.trim()
            if (part.isEmpty()) continue
            val m = PART.matchEntire(part) ?: throw RangeException("'$part' is not a page or range (use e.g. 4 or 2-7)")
            val a = m.groupValues[1].toInt()
            val g2 = m.groupValues[2]
            val b = when {
                g2.equals("end", true) -> nPages
                g2.isEmpty() -> a
                else -> g2.toInt()
            }
            if (a < 1 || b < 1) throw RangeException("'$part': pages start at 1")
            if (a > nPages || b > nPages) throw RangeException("'$part': this PDF only has $nPages page(s)")
            if (b < a) throw RangeException("'$part': the range goes backwards (did you mean $b-$a?)")
            out += (a - 1 until b).toList()
        }
        if (out.isEmpty()) throw RangeException("Enter page ranges, for example: 1-3, 5, 8-10")
        return out
    }

    fun everyN(nPages: Int, n: Int): List<List<Int>> {
        if (n < 1) throw RangeException("'Every N pages' needs N of at least 1")
        return (0 until nPages step n).map { (it until minOf(it + n, nPages)).toList() }
    }

    fun label(pages: List<Int>): String =
        if (pages.size == 1) "${pages[0] + 1}" else "${pages.first() + 1}-${pages.last() + 1}"
}
