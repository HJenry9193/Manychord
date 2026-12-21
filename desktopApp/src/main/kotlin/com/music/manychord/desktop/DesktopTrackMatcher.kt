package com.music.manychord.desktop

import com.music.manychord.data.model.Song
import com.music.manychord.data.model.durationMillis
import java.util.Locale
import kotlin.math.abs

/** Conservative cross-catalogue matching for source fallback. */
internal object DesktopTrackMatcher {

    /** A title split into what it is and what is said about it. */
    internal data class TitleParts(
        val words: List<String>,
        val core: String,
        val versions: Set<String>,
        val aliasWords: List<String> = emptyList(),
        val aliasCore: String? = null,
    )

    fun best(candidates: List<Song>, target: Song): Song? = ranked(candidates, target).firstOrNull()

    /** Every candidate that is the same recording, most confident first. */
    fun ranked(candidates: List<Song>, target: Song): List<Song> = candidates
        .mapNotNull { candidate -> score(candidate, target)?.let { candidate to it } }
        .sortedByDescending { it.second }
        .map { it.first }

    /** Whether two rows agree on runtime to within [seconds]. */
    fun withinSeconds(candidate: Song, target: Song, seconds: Int): Boolean {
        val wanted = target.durationMillis().takeIf { it > 0L } ?: return false
        val got = candidate.durationMillis().takeIf { it > 0L } ?: return false
        return abs(wanted - got) <= seconds * 1_000L
    }

    /** What to ask a catalogue for, in the order to ask it. */
    fun queries(target: Song): List<String> {
        val parts = parseTitle(target.title, target.artist)
        val title = (parts.words + parts.versions).joinToString(" ")
        if (title.isBlank()) return emptyList()
        val artists = primaryArtists(target.artist)
        val out = mutableListOf<String>()
        val mainArtist = artists.firstOrNull().orEmpty()
        if (mainArtist.isNotBlank()) out += "$title $mainArtist"
        out += title
        if (parts.aliasWords.isNotEmpty()) {
            val aliasTitle = (parts.aliasWords + parts.versions).joinToString(" ")
            val aliasArtist = artists.lastOrNull().orEmpty()
            if (aliasArtist.isNotBlank()) out += "$aliasTitle $aliasArtist"
            out += aliasTitle
        } else if (artists.size > 1) {
            out += "$title ${artists[1]}"
        }
        return out.distinct()
    }

    /** The title with the packaging taken off, version markers kept. */
    internal fun searchableTitle(title: String, artist: String = ""): String =
        parseTitle(title, artist).let { (it.words + it.versions).joinToString(" ") }

    /** The first credited artist — who a catalogue is most likely to file the track under. */
    internal fun primaryArtist(artist: String): String =
        primaryArtists(artist).firstOrNull().orEmpty()

    private fun primaryArtists(artist: String): List<String> {
        val first = artist.lowercase(Locale.ROOT).split(ARTIST_SEPARATOR).firstOrNull()?.trim().orEmpty()
        if (first.isBlank()) return emptyList()
        val out = mutableListOf<String>()
        val paren = BRACKETED.find(first)
        if (paren != null) {
            val outside = first.removeRange(paren.range).trim()
            val inside = paren.groupValues[1].trim()
            if (outside.isNotBlank()) out += outside
            if (inside.isNotBlank() && hasDifferentScript(outside, inside)) out += inside
        } else {
            out += first
        }
        return out.distinct()
    }

    private fun score(candidate: Song, target: Song): Int? {
        val wanted = parseTitle(target.title, target.artist)
        val got = parseTitle(candidate.title, candidate.artist)
        if (wanted.core.isEmpty() || got.core.isEmpty()) return null
        val coreMatches = wanted.core == got.core ||
            (wanted.aliasCore != null && (wanted.aliasCore == got.core || wanted.aliasCore == got.aliasCore)) ||
            (got.aliasCore != null && wanted.core == got.aliasCore)
        if (!coreMatches) return null
        // Direction matters both ways round: asking for the album cut must not land on the live
        // take, and asking for the live take must not land on the album cut.
        if (wanted.versions != got.versions) return null

        val targetArtists = artistNames(target.artist)
        val candidateArtists = artistNames(candidate.artist)
        if (targetArtists.isNotEmpty() && candidateArtists.isNotEmpty() &&
            targetArtists.none { wanted -> candidateArtists.any { got -> sameArtist(wanted, got) } }
        ) return null

        val wantedDuration = target.durationMillis().takeIf { it > 0L }
        val candidateDuration = candidate.durationMillis().takeIf { it > 0L }
        if (wantedDuration != null && candidateDuration != null &&
            abs(wantedDuration - candidateDuration) > DURATION_TOLERANCE_MS
        ) return null

        val artistScore = when {
            targetArtists.isEmpty() || candidateArtists.isEmpty() -> 0
            targetArtists == candidateArtists -> 30
            else -> 20
        }
        val durationScore = when {
            wantedDuration == null || candidateDuration == null -> 0
            else -> (20 - (abs(wantedDuration - candidateDuration) / 1_000L).toInt()).coerceAtLeast(0)
        }
        return 100 + artistScore + durationScore
    }

    /** A title split into its core words and the qualifiers around them. */
    internal fun parseTitle(raw: String, artist: String = ""): TitleParts {
        val versions = sortedSetOf<String>()
        val bracketCandidates = mutableListOf<List<String>>()
        var text = raw.lowercase(Locale.ROOT).replace("&", " and ")

        // Bracketed asides, innermost first: (From "Awarapan 2"), [Official Audio], (Live at
        // Wembley), or bilingual aliases like '옥탑방 (Rooftop)'.
        repeat(BRACKET_PASSES) {
            if (!BRACKETED.containsMatchIn(text)) return@repeat
            text = BRACKETED.replace(text) { match ->
                classify(match.groupValues[1], versions, bracketCandidates)
                " "
            }
        }
        // An unbalanced bracket — a title truncated mid-aside — takes the rest of the line with it
        // rather than leaving half an aside in the core.
        text.indexOfFirst { it == '(' || it == '[' }.takeIf { it >= 0 }?.let { open ->
            classify(text.substring(open), versions, null)
            text = text.substring(0, open)
        }
        // Dash- and pipe-separated tails.
        repeat(DASH_PASSES) {
            val dash = DASH.find(text) ?: return@repeat
            val head = text.substring(0, dash.range.first)
            val tail = text.substring(dash.range.last + 1)
            text = if (isArtistName(head, artist)) {
                classify(head, versions, null)
                tail
            } else {
                classify(tail, versions, null)
                head
            }
        }
        // A feat.
        text = text.replace(FEATURING, " ")

        var words = text.split(WORD_SEPARATOR)
            .map { it.replace(NON_ALNUM, "") }
            .filter { it.isNotEmpty() && it !in JOINING_WORDS }
        // An upload's trailing label, printed without brackets to hang it on.
        while (words.size > 1 && words.last() in TRAILING_NOISE) {
            words = words.dropLast(1)
        }
        val core = words.joinToString("")
        val alias = bracketCandidates.firstOrNull { candidate ->
            val candidateCore = candidate.joinToString("")
            candidateCore.isNotEmpty() && hasDifferentScript(core, candidateCore)
        }.orEmpty()
        return TitleParts(
            words = words,
            core = core,
            versions = versions,
            aliasWords = alias,
            aliasCore = alias.joinToString("").takeIf { it.isNotEmpty() },
        )
    }

    /** Files one dropped segment under [versions], records a potential bilingual alias, or discards it. */
    private fun classify(
        segment: String,
        versions: MutableSet<String>,
        aliasCandidates: MutableList<List<String>>?,
    ) {
        val words = segment.split(WORD_SEPARATOR)
            .map { it.replace(NON_ALNUM, "") }
            .filter { it.isNotEmpty() }
        if (words.isEmpty()) return
        val joined = words.joinToString("")
        if (joined in NEUTRAL_SEGMENTS) return
        val marks = words.filter { it in VERSION_WORDS }
        if (marks.isNotEmpty()) {
            versions += marks
            return
        }
        if (aliasCandidates != null &&
            words.none { it in PACKAGING_WORDS || it in TRAILING_NOISE } &&
            !segment.contains('"') &&
            !segment.contains('\'')
        ) {
            aliasCandidates += words
        }
    }

    private fun hasDifferentScript(a: String, b: String): Boolean {
        if (a.isBlank() || b.isBlank()) return false
        val aNonAscii = a.any { it.code > 0x7F }
        val bNonAscii = b.any { it.code > 0x7F }
        return aNonAscii != bNonAscii
    }

    private fun isArtistName(text: String, artist: String): Boolean {
        if (artist.isBlank()) return false
        val words = text.split(WORD_SEPARATOR).map { it.replace(NON_ALNUM, "") }.filter { it.isNotEmpty() }
        if (words.isEmpty()) return false
        val credited = artist.lowercase(Locale.ROOT).split(WORD_SEPARATOR)
            .map { it.replace(NON_ALNUM, "") }
            .filter { it.isNotEmpty() }
            .toSet()
        return words.all { it in credited }
    }

    private fun artistNames(value: String): Set<List<String>> {
        val normalized = value.lowercase(Locale.ROOT).trim()
        if (normalized.isUnknownArtist()) return emptySet()
        return normalized
            .split(ARTIST_NAME_SPLIT)
            .map { name ->
                name.split(WORD_SEPARATOR)
                    .map { it.replace(NON_ALNUM, "") }
                    .filter { it.length > 1 || it.any { ch -> ch.code > 0x7F } }
            }
            .filter { it.isNotEmpty() }
            .toSet()
    }

    private fun String.isUnknownArtist(): Boolean =
        this in setOf("unknown", "unknown artist", "unknown artist(s)")

    private fun sameArtist(first: List<String>, second: List<String>): Boolean =
        containsWords(first, second) || containsWords(second, first) ||
            first.joinToString("") == second.joinToString("")

    private fun containsWords(outer: List<String>, inner: List<String>): Boolean =
        inner.isNotEmpty() && inner.size <= outer.size &&
            (0..outer.size - inner.size).any { start ->
                outer.subList(start, start + inner.size) == inner
            }

    private const val BRACKET_PASSES = 3
    private const val DASH_PASSES = 3

    private val WORD_SEPARATOR = Regex("""[\s.·]+""")
    private val NON_ALNUM = Regex("""[^\p{L}\p{N}]""")
    private val BRACKETED = Regex("""[(\[]([^()\[\]]*)[)\]]""")
    private val DASH = Regex("""\s+[-–—|]+\s+""")
    private val FEATURING = Regex("""\b(feat|ft|featuring|with)\b.*""")
    private val ARTIST_SEPARATOR =
        Regex("""\s*(?:[,&/;·|]|\band\b|\bx\b|\bvs\.?\b|\bfeat\.?\b|\bft\.?\b|\bfeaturing\b|\bwith\b)\s*""")
    private val ARTIST_NAME_SPLIT =
        Regex("""\s*(?:[,&/;·|()\[\]]|\band\b|\bx\b|\bvs\.?\b|\bfeat\.?\b|\bft\.?\b|\bfeaturing\b|\bwith\b)\s*""")

    private val PACKAGING_WORDS = setOf(
        "from", "feat", "ft", "featuring", "prod", "produced", "by", "ver", "mv", "pv", "remastered", "remaster",
    )

    private val VERSION_WORDS = setOf(
        "remix", "remixes", "rmx", "refix", "flip", "bootleg", "mashup", "medley",
        "live", "concert", "unplugged", "acoustic", "instrumental", "karaoke",
        // A stem is not the song: "Vocals Only", "Acapella" and friends carry the right title and
        // the right artist and are not remotely the recording anybody asked for.
        "vocals", "vocal", "acapella", "acappella", "backing", "stems", "stem",
        "cover", "demo", "reprise", "remake", "rework", "extended", "edit",
        "version", "mix", "dub", "vip", "session", "sessions",
        "sped", "slowed", "reverb", "nightcore", "lofi", "orchestral", "symphonic",
        "part", "pt", "chapter",
    )

    private val NEUTRAL_SEGMENTS = setOf(
        "albumversion", "originalversion", "originalmix", "singleversion",
        "radioversion", "radioedit", "stereoversion", "monoversion",
        "studioversion", "fullversion", "standardversion", "explicitversion",
        "deluxeversion", "originaltrack",
    )

    private val TRAILING_NOISE = setOf(
        "song", "songs", "video", "audio", "lyrics", "lyric", "lyrical",
        "official", "full", "hd", "hq", "4k", "mp3", "ost", "soundtrack",
    )

    private val JOINING_WORDS = setOf("and")

    private const val DURATION_TOLERANCE_MS = 30_000L
}
