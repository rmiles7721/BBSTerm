package net.shadowscope.bbsterm.terminal

/**
 * Finds web links in text: http(s)://, ftp://, telnet:// and www. addresses.
 * Trailing punctuation (".", ",", ")" ...) is left out, as people write
 * "see https://example.com." in messages.
 */
object Links {
    private val RX = Regex("""(?i)\b(?:(?:https?|ftp|telnet)://|www\.)[^\s<>"'`]+""")
    private const val TRAIL = ".,;:!?)]}>'\""

    data class Found(val url: String, val start: Int, val end: Int)

    /** Every link in [text] with its start/end character positions. */
    fun findAll(text: String): List<Found> = RX.findAll(text).mapNotNull { m ->
        var end = m.range.last + 1
        while (end > m.range.first && text[end - 1] in TRAIL) {
            // keep a closing bracket that belongs to the link, e.g. .../Foo_(bar)
            if (text[end - 1] == ')' && text.substring(m.range.first, end).count { it == '(' } >=
                text.substring(m.range.first, end).count { it == ')' }) break
            end--
        }
        val url = text.substring(m.range.first, end)
        if (url.length < 8) null else Found(url, m.range.first, end)
    }.toList()

    /** The link at character [index] of [text], if any (one character of slack either side). */
    fun at(text: String, index: Int): String? =
        findAll(text).firstOrNull { index >= it.start - 1 && index <= it.end }?.url

    /**
     * The link at a cell of a text screen.  Links that run past the end of a row and carry
     * on at the start of the next (a full row, no gap) are joined back together.
     */
    fun atCell(rowText: (Int) -> String, rows: Int, cols: Int, row: Int, col: Int): String? {
        if (row !in 0 until rows) return null
        fun full(r: Int) = rowText(r).length >= cols
        var first = row
        while (first > 0 && full(first - 1)) first--
        var last = row
        while (last < rows - 1 && full(last)) last++
        val sb = StringBuilder()
        for (r in first..last) sb.append(rowText(r).padEnd(if (r < last) cols else 0))
        return at(sb.toString(), (row - first) * cols + col)
    }

    /** What to hand the browser: "www.x.com" becomes "http://www.x.com". */
    fun forBrowser(url: String): String = if (url.startsWith("www.", ignoreCase = true)) "http://$url" else url
}
