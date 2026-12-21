package dev.trueform.player.library

import java.text.Normalizer

/**
 * What a search looks through: the library's names in plain lower case letters, held in memory (LibraryRepo keeps the
 * last one). Every word typed has to be somewhere in a song's title, artists, album or file name, in any order ("queen
 * bohemian"), with or without its accents ("bjork", "dont stop"). The closest names come first, then what is played most.
 */
class SearchIndex(tracks: List<Track>, albums: List<Album>, artists: List<Artist>, folders: List<Folder>) {
    /** [name] is what a row shows, [all] everything it can be found by. */
    private class Entry<T>(val item: T, name: String, rest: String = "") {
        val name = fold(name)
        val all = if (rest.isEmpty()) this.name else this.name + '\n' + fold(rest)
    }

    private val tracks = tracks.map { Entry(it, it.displayTitle, "${it.artist} ${it.albumArtist} ${it.album} ${it.fileName}") }
    private val albums = albums.map { Entry(it, it.title, it.artist) }
    private val artists = artists.map { Entry(it, it.name) }
    private val folders = folders.map { Entry(it, it.name) }

    fun search(text: String, limit: Int = 50): LibraryRepo.SearchResult {
        val phrase = fold(text)
        if (phrase.isEmpty()) return LibraryRepo.SearchResult(emptyList(), emptyList(), emptyList(), emptyList())
        val words = phrase.split(' ')
        val r = search(phrase, words, limit) { e -> words.all { it in e.all } }
        if (!r.isEmpty) return r
        val run = phrase.replace(" ", "")   // "acdc" for AC/DC, "black hole" for Blackhole
        return search(phrase, words, limit) { e -> run in e.all.replace(" ", "") }
    }

    private fun search(phrase: String, words: List<String>, limit: Int, match: (Entry<*>) -> Boolean): LibraryRepo.SearchResult {
        fun <T> best(entries: List<Entry<T>>, plays: (T) -> Int = { 0 }): List<T> =
            entries.filter(match).map { it to rank(it.name, phrase, words) }
                .sortedWith(compareBy({ it.second }, { -plays(it.first.item) }, { it.first.name })).take(limit).map { it.first.item }
        return LibraryRepo.SearchResult(best(tracks) { it.playCount + if (it.thumbsUp) 1000 else 0 }, best(albums), best(artists), best(folders))
    }

    companion object {
        /** 0 the name itself, 1 it starts so, 2 a word of it does, 3 all the words are in it, 4 they are elsewhere (artist, album). */
        internal fun rank(name: String, phrase: String, words: List<String>): Int = when {
            name == phrase -> 0
            name.startsWith(phrase) -> 1
            " $phrase" in name -> 2
            words.all { it in name } -> 3
            else -> 4
        }

        /** Lower case, no accents or apostrophes, anything else that is not a letter or digit as one space. */
        fun fold(s: String): String {
            val plain = if (s.all { it.code < 128 }) s else Normalizer.normalize(s, Normalizer.Form.NFD)
            val out = StringBuilder(plain.length)
            for (ch in plain) when {
                ch in 'a'..'z' || ch in '0'..'9' -> out.append(ch)
                ch in 'A'..'Z' -> out.append(ch + 32)
                ch == '\'' || ch == '’' || ch == '`' || Character.getType(ch) == Character.NON_SPACING_MARK.toInt() -> Unit
                Character.isLetterOrDigit(ch) || Character.isSurrogate(ch) -> when (val c = ch.lowercaseChar()) {
                    // letters of their own, which normalizing leaves alone
                    'ø' -> out.append('o'); 'æ' -> out.append("ae"); 'œ' -> out.append("oe"); 'ß' -> out.append("ss")
                    'ł' -> out.append('l'); 'đ', 'ð' -> out.append('d'); 'þ' -> out.append("th"); 'ı' -> out.append('i')
                    else -> out.append(c)
                }
                else -> if (out.isNotEmpty() && out.last() != ' ') out.append(' ')
            }
            return out.toString().trimEnd()
        }
    }
}
