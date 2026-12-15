package net.shadowscope.bbsterm

import net.shadowscope.bbsterm.terminal.AnsiParser
import net.shadowscope.bbsterm.terminal.BitmapFont
import net.shadowscope.bbsterm.terminal.Screen
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

/**
 * Developer tool, not a normal test: renders .ANS files through the app's own
 * parser and font into PNGs, so emulation changes can be checked by eye.
 *
 *   BBSTERM_RENDER=/path/to/ans/folder ./gradlew testDebugUnitTest --tests '*RenderAnsiTool*'
 *
 * Output goes to app/build/render/.  Skipped when the variable is not set.
 */
class RenderAnsiTool {
    @Test fun render() {
        val dir = System.getenv("BBSTERM_RENDER")
        assumeTrue(dir != null)
        val font = BitmapFont("vga", 16, File("src/main/assets/fonts/vga8x16.bin").readBytes())
        val out = File("build/render").apply { mkdirs() }
        File(dir!!).listFiles { f -> f.name.lowercase().endsWith(".ans") }!!.sorted().forEach { f ->
            var data = f.readBytes()
            val eof = data.indexOf(0x1A)               // SAUCE record starts after ^Z
            if (eof >= 0) data = data.copyOf(eof)
            val s = Screen(80, 25)
            s.scrollbackLimit = 0
            val p = AnsiParser(s)
            p.feed(data)
            ImageIO.write(image(s, font, 0, 80), "png", File(out, f.nameWithoutExtension + ".png"))
            ImageIO.write(image(s, font, 0, 40), "png", File(out, f.nameWithoutExtension + "_40L.png"))
        }
    }

    private fun image(s: Screen, f: BitmapFont, x0: Int, w: Int): BufferedImage {
        val img = BufferedImage(w * 8, s.rows * f.height, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until s.rows) for (x in x0 until x0 + w) {
            val a = s.attrAt(x, y)
            var bg = Screen.bgOf(a)
            if (Screen.blinkOf(a) && s.iceColors) bg = bg or 8
            val fc = AnsiParser.PALETTE[Screen.fgOf(a)]; val bc = AnsiParser.PALETTE[bg]
            for (line in 0 until f.height) {
                val bits = f.row(s.glyphAt(x, y), line)
                for (px in 0 until 8) img.setRGB((x - x0) * 8 + px, y * f.height + line, if (bits and (0x80 ushr px) != 0) fc else bc)
            }
        }
        return img
    }
}
