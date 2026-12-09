package dev.trueform.player.library

import dev.trueform.player.audio.Native

/**
 * A track's embedded lyrics (docs/plan/04-ui-ux.md "Lyrics"): timed lines when the tag holds LRC text
 * ("[01:02.50]words"), else the text's own lines. Read from the file when the player shows the track, not stored.
 */
class Lyrics(val lines: List<Line>, val synced: Boolean) {
    /** [timeMs] is -1 in plain lyrics; an empty [text] in synced lyrics is a break in the singing. */
    data class Line(val timeMs: Long, val text: String)

    /** The synced line playing at [posMs], the last one that has started; -1 before the first and in plain lyrics. */
    fun lineAt(posMs: Long): Int {
        if (!synced) return -1
        var lo = 0
        var hi = lines.size - 1
        var at = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (lines[mid].timeMs <= posMs) { at = mid; lo = mid + 1 } else hi = mid - 1
        }
        return at
    }

    companion object {
        /** One or more times at the start of a line: [mm:ss], [mm:ss.xx], [mm:ss.xxx] or [mm:ss:xx]. */
        private val STAMPS = Regex("""^((?:\[\d{1,3}:\d{1,2}(?:[.:]\d{1,3})?])+)(.*)""")
        private val STAMP = Regex("""\[(\d{1,3}):(\d{1,2})(?:[.:](\d{1,3}))?]""")
        /** Enhanced LRC's word times inside a line: <mm:ss.xx>. */
        private val WORD = Regex("""<\d{1,3}:\d{1,2}(?:[.:]\d{1,3})?>""")
        private val SPACES = Regex("""\s+""")
        /** LRC header tags ([ar:Artist], [offset:+250]); "[Chorus: Name]" in plain lyrics is text. */
        private val HEADER = Regex("""^\[(ar|al|ti|au|by|length|offset|re|ve|tool|id|la|lang|#)\s*:(.*)]$""", RegexOption.IGNORE_CASE)

        /** The file's lyrics tags: the first synced one, else the first with text; null without any. Blocking. */
        fun read(path: String): Lyrics? =
            Native.lyrics(path.toByteArray(Charsets.UTF_8), -1)?.let { tags -> pick(tags.map { String(it, Charsets.UTF_8) }) }

        fun pick(texts: List<String>): Lyrics? {
            val all = texts.mapNotNull(::parse)
            return all.firstOrNull { it.synced } ?: all.firstOrNull()
        }

        /** Synced when at least as many lines carry times as not; null when there is no text. */
        fun parse(text: String): Lyrics? {
            var offset = 0L
            val timed = ArrayList<Line>()
            val plain = ArrayList<String>()
            for (raw in text.replace("\r\n", "\n").replace('\r', '\n').split('\n')) {
                val line = raw.trim()
                val m = STAMPS.find(line)
                if (m != null) {
                    val words = m.groupValues[2].replace(WORD, "").replace(SPACES, " ").trim()
                    for (s in STAMP.findAll(m.groupValues[1])) {
                        val (min, sec, frac) = s.destructured
                        timed += Line(min.toLong() * 60_000 + sec.toLong() * 1000 + frac.padEnd(3, '0').toLong(), words)
                    }
                    continue
                }
                val h = HEADER.find(line)
                if (h != null) {
                    if (h.groupValues[1].equals("offset", ignoreCase = true)) offset = h.groupValues[2].trim().removePrefix("+").toLongOrNull() ?: 0L
                    continue
                }
                plain += raw.trimEnd()
            }
            if (timed.isNotEmpty() && timed.size >= plain.count { it.isNotBlank() }) {
                // a positive offset shows the lines sooner
                val lines = timed.sortedBy { it.timeMs }.map { it.copy(timeMs = (it.timeMs - offset).coerceAtLeast(0)) }
                // one break between two lines is enough
                return Lyrics(lines.filterIndexed { i, l -> i == 0 || l.text.isNotEmpty() || lines[i - 1].text.isNotEmpty() }, true)
            }
            val lines = plain.dropWhile { it.isBlank() }.dropLastWhile { it.isBlank() }
            return if (lines.isEmpty()) null else Lyrics(lines.map { Line(-1, it) }, false)
        }
    }
}
