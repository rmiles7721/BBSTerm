package net.shadowscope.bbsterm.audio

import java.io.File
import java.security.MessageDigest

/**
 * SyncTERM's per-BBS file cache ("APC SyncTERM:C;S;name;base64" stores a file,
 * "C;L;glob" lists names and MD5 sums).  Doors upload sounds once and check the
 * list on later visits, so the cache is kept between sessions, one folder per
 * BBS, and trimmed (oldest first) when it grows past [maxBytes].
 */
class TermCache(val dir: File, private val maxBytes: Long = 96L shl 20) {
    @Volatile private var addedSinceTrim = 0L

    init { dir.mkdirs() }

    /** A cache name to a file inside [dir], or null if it tries to leave it. */
    fun file(name: String): File? {
        val n = name.trim()
        if (n.isEmpty() || n.length > 255 || n.startsWith("/") || n.contains('\\') || n.contains('\u0000')) return null
        val parts = n.split('/')
        if (parts.any { it.isEmpty() || it == "." || it == ".." }) return null
        val f = File(dir, n)
        return if (f.canonicalPath.startsWith(dir.canonicalPath + File.separator)) f else null
    }

    fun store(name: String, data: ByteArray): Boolean {
        val f = file(name) ?: return false
        return try {
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, f.name + ".part")
            tmp.writeBytes(data)
            if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
            addedSinceTrim += data.size
            if (addedSinceTrim > maxBytes / 4) trim()
            true
        } catch (_: Exception) { false }
    }

    fun read(name: String): ByteArray? {
        val f = file(name) ?: return null
        return try { if (f.isFile) f.readBytes().also { f.setLastModified(System.currentTimeMillis()) } else null } catch (_: Exception) { null }
    }

    /** Names (relative, '/'-separated) matching [glob] (* and ?, not crossing '/') with their MD5 sums. */
    fun list(glob: String): List<Pair<String, String>> {
        val re = globToRegex(glob.ifBlank { "*" })
        val out = ArrayList<Pair<String, String>>()
        val base = dir.canonicalFile
        base.walkTopDown().filter { it.isFile && !it.name.endsWith(".part") }.forEach { f ->
            val rel = f.relativeTo(base).invariantSeparatorsPath
            if (re.matches(rel)) out += rel to md5(f)
        }
        out.sortBy { it.first }
        return out
    }

    /** Deletes the least recently used files until the cache is under its limit. */
    @Synchronized fun trim() {
        addedSinceTrim = 0
        val files = dir.walkTopDown().filter { it.isFile }.toMutableList()
        var total = files.sumOf { it.length() }
        if (total <= maxBytes) return
        files.sortBy { it.lastModified() }
        for (f in files) {
            if (total <= maxBytes * 3 / 4) break
            total -= f.length()
            f.delete()
        }
    }

    companion object {
        fun md5(f: File): String {
            val md = MessageDigest.getInstance("MD5")
            f.inputStream().use { s ->
                val b = ByteArray(65536)
                while (true) { val n = s.read(b); if (n < 0) break; md.update(b, 0, n) }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }

        fun globToRegex(g: String): Regex {
            val sb = StringBuilder()
            for (c in g) when (c) {
                '*' -> sb.append("[^/]*")
                '?' -> sb.append("[^/]")
                else -> sb.append(Regex.escape(c.toString()))
            }
            return Regex(sb.toString())
        }

        /** One cache folder per BBS. */
        fun forHost(root: File, host: String, port: Int): TermCache {
            val safe = host.lowercase().map { if (it.isLetterOrDigit() || it == '.' || it == '-') it else '_' }.joinToString("")
            return TermCache(File(root, "${safe}_$port"))
        }
    }
}
