package net.shadowscope.bbsterm.terminal

/**
 * A 256-glyph, 8-pixel-wide bitmap font in the classic PC ROM layout:
 * [height] bytes per glyph, one byte per scan line, bit 7 = leftmost pixel.
 * Glyph index = CP437 byte.
 */
class BitmapFont(val name: String, val height: Int, private val data: ByteArray) {
    val width = 8

    init { require(data.size >= 256 * height) { "font $name is too short" } }

    /** Row bits of [glyph] at scan line [y]. */
    fun row(glyph: Int, y: Int): Int = data[(glyph and 0xFF) * height + y].toInt() and 0xFF

    companion object {
        /** Fonts shipped in assets/fonts: display name -> (file, height). */
        val BUILT_IN = linkedMapOf(
            "IBM VGA 8x16" to ("fonts/vga8x16.bin" to 16),
            "IBM EGA 8x8" to ("fonts/ega8x8.bin" to 8),
        )
    }
}
