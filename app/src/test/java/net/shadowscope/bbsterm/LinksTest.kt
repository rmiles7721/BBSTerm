package net.shadowscope.bbsterm

import net.shadowscope.bbsterm.terminal.Links
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LinksTest {
    @Test fun findsLinksAndDropsTrailingDots() {
        val t = "go to https://www.hobbynet.hobbyline.com. or www.mystic-hobbies.com, thanks"
        val all = Links.findAll(t).map { it.url }
        assertEquals(listOf("https://www.hobbynet.hobbyline.com", "www.mystic-hobbies.com"), all)
        assertEquals("http://www.mystic-hobbies.com", Links.forBrowser(all[1]))
    }

    @Test fun linkAtPosition() {
        val t = "see https://x.example.com/a now"
        assertEquals("https://x.example.com/a", Links.at(t, 10))
        assertNull(Links.at(t, 0))
    }

    @Test fun linkWrappedAcrossRows() {
        val rows = listOf("1234567 https://ab", "cd.example.com/x", "")
        val url = Links.atCell({ rows[it] }, rows.size, 18, 1, 3)
        assertEquals("https://abcd.example.com/x", url)
    }

}
