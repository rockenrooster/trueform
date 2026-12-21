package dev.trueform.player.library

/** Playlist files (M3U, M3U8): TrueForm's own, and other players', also ones made on a PC. */
object M3u {
    /** UTF-8, or Windows' Latin letters where it is not. */
    fun decode(bytes: ByteArray): String {
        val utf = String(bytes, Charsets.UTF_8).removePrefix("\uFEFF")
        return if ('\uFFFD' in utf) String(bytes, charset("windows-1252")) else utf
    }

    /**
     * The library's file for each song [text] names, in order; null for one it does not have. A song is found by the end of
     * its path, as "D:\Music\Queen\One.flac" on the PC is "/storage/emulated/0/Music/Queen/One.flac" here: of the files with
     * its name, the one with most folders in common. [base]: the playlist's own folder, where its relative paths start.
     */
    fun resolve(text: String, base: String, paths: Collection<String>): List<String?> {
        val byName = paths.groupBy { it.substringAfterLast('/').lowercase() }
        fun find(entry: String): String? {
            val e = entry.replace('\\', '/')
            val parts = ArrayDeque<String>()
            for (p in (if (e.startsWith("/") || ':' in e) e else "$base/$e").lowercase().split('/')) when (p) {
                "", "." -> Unit
                ".." -> parts.removeLastOrNull()
                else -> parts.addLast(p)
            }
            val want = parts.reversed()
            return byName[want.firstOrNull()]?.maxByOrNull { p ->
                want.zip(p.lowercase().split('/').reversed()).takeWhile { (a, b) -> a == b }.size
            }
        }
        return text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
            // some players write addresses: "Queen/One%20Vision.flac"
            .map { find(it) ?: runCatching { java.net.URLDecoder.decode(it.replace("+", "%2B"), "UTF-8") }.getOrNull()?.let(::find) }
            .toList()
    }
}
