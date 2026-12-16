package net.shadowscope.bbsterm.terminal

/**
 * Pictures shown with the Kitty graphics protocol, kept with the [Screen]
 * (under the same lock).  Image data and the places it is shown have separate
 * lifetimes, as in Kitty: a stored [KImage] stays until it is deleted or
 * evicted; a [Placement] shows (part of) it at a cell and moves with the
 * text when the screen scrolls.
 *
 * Picture pixels are character-cell pixels: 8 across a cell and as many
 * down as the font is tall (16 normally, 8 on 50-row screens), the same as
 * SyncTERM, so a 640x400 picture covers an 80x25 screen.
 */
class KImage(val id: Long, val width: Int, val height: Int, val pixels: IntArray) {
    /** Bumped when the picture is edited in place, so the renderer rebuilds its copy. */
    var version = 0
    var lastUsed = 0L
    val bytes get() = width.toLong() * height * 4
}

class Placement(
    val image: KImage,
    val placementId: Long,
    val col: Int,
    var row: Int,
    val cols: Int,
    val rows: Int,
    /** Source rectangle within the picture (pixels). */
    val srcX: Int, val srcY: Int, val srcW: Int, val srcH: Int,
    /** Offset within the first cell (pixels). */
    val offX: Int, val offY: Int,
    val z: Int,
    /** How the picture fills the cells: natural size, or scaled to the box. */
    val fit: Fit,
) {
    enum class Fit { NATURAL, BOX, COLS, ROWS }

    fun covers(x: Int, y: Int) = x >= col && x < col + cols && y >= row && y < row + rows
}

class KittyImages {
    val images = LinkedHashMap<Long, KImage>()
    val placements = ArrayList<Placement>()
    var bytesUsed = 0L; private set
    var limit = DEFAULT_LIMIT
    private var clock = 0L

    fun touch(img: KImage) { img.lastUsed = ++clock }

    /** Stores [img] (replacing an image with the same id and its placements). */
    fun store(img: KImage) {
        remove(img.id)
        makeRoom(img.bytes)
        images[img.id] = img
        bytesUsed += img.bytes
        touch(img)
    }

    fun remove(id: Long) {
        val old = images.remove(id) ?: return
        bytesUsed -= old.bytes
        placements.removeAll { it.image === old }
    }

    /** Frees the least recently used pictures that are not on screen. */
    private fun makeRoom(extra: Long) {
        if (bytesUsed + extra <= limit) return
        val shown = placements.mapTo(HashSet()) { it.image }
        for (img in images.values.sortedBy { it.lastUsed }) {
            if (bytesUsed + extra <= limit) break
            if (img in shown) continue
            images.remove(img.id); bytesUsed -= img.bytes
        }
    }

    /** Drops every placement (the pictures stay stored): clear screen, reset, resize. */
    fun clearPlacements() = placements.clear()

    fun clearAll() { placements.clear(); images.clear(); bytesUsed = 0 }

    /** Text in rows [top, bottom] moved up by [n]: pictures there go with it. */
    fun scrolledUp(top: Int, bottom: Int, n: Int) {
        val it = placements.iterator()
        while (it.hasNext()) {
            val p = it.next()
            if (p.row < top || p.row > bottom) continue
            p.row -= n
            if (p.row + p.rows <= top) it.remove()
        }
    }

    fun scrolledDown(top: Int, bottom: Int, n: Int) {
        val it = placements.iterator()
        while (it.hasNext()) {
            val p = it.next()
            if (p.row < top || p.row > bottom) continue
            p.row += n
            if (p.row > bottom) it.remove()
        }
    }

    companion object {
        /** Decoded picture bytes kept (Kitty bbs-common's default bank size). */
        const val DEFAULT_LIMIT = 64L shl 20
    }
}
