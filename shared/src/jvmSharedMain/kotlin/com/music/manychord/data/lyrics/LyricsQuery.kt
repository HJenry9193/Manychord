package com.music.manychord.data.lyrics

import java.util.Locale

/**
 * Separator used to combine multiple distinct title or artist representations
 * (e.g. Korean localized title + YouTube Music's official English title) into a
 * single string that [titleCandidatesForLyricsSearch], [artistCandidatesForLyricsSearch],
 * [searchQueriesFor], and [LrcRed.matchesTitleAndArtist] transparently unpack.
 */
const val MULTI_CANDIDATE_SEPARATOR = " / "

/**
 * Combines the primary (e.g. Korean) title/artist and an optional official English
 * title/artist from YouTube Music into a unified representation so every lyrics
 * provider and title matcher searches and accepts both Korean and English names.
 */
fun combineBilingualMetadata(primary: String, english: String?): String {
    val p = primary.trim()
    val e = english?.trim().orEmpty()
    if (e.isBlank() || p.equals(e, ignoreCase = true)) return p
    if (p.isBlank()) return e
    return "$p$MULTI_CANDIDATE_SEPARATOR$e"
}

/**
 * A YouTube title, as a lyrics database would have indexed it.
 *
 * Strips parenthetical and bracketed annotations (`(...)`, `[...]`, `（...）`, `【...】`)
 * and credit/packaging suffixes so providers are queried with the clean song title first.
 */
fun String.forLyricsSearch(): String {
    val primarySegment = substringBefore(MULTI_CANDIDATE_SEPARATOR).ifBlank { this }
    var name = primarySegment
    CREDITS.forEach { pattern -> name = pattern.replace(name, " ") }
    name = BRACKET_GROUP.replace(name, " ")
    name = TILDE_WRAPPED.replace(name, " ")
    return name.replace(WHITESPACE, " ").trim().trim(*TRIM_SYMBOLS).trim()
        .ifBlank {
            var fallback = primarySegment
            CREDITS.forEach { pattern -> fallback = pattern.replace(fallback, " ") }
            fallback.replace(WHITESPACE, " ").trim().trim(*TRIM_SYMBOLS).trim().ifBlank { primarySegment.trim() }
        }
}

/**
 * Trims " - Topic" and any parenthetical/bracketed annotations off an artist name.
 */
fun String.artistForLyricsSearch(): String {
    val primarySegment = substringBefore(MULTI_CANDIDATE_SEPARATOR).ifBlank { this }
    val withoutTopic = primarySegment.removeSuffix(" - Topic").trim()
    val stripped = BRACKET_GROUP.replace(withoutTopic, " ")
        .replace(WHITESPACE, " ")
        .trim()
        .trim(*TRIM_SYMBOLS)
        .trim()
    return stripped.ifBlank { withoutTopic.ifBlank { primarySegment.trim() } }
}

/**
 * Splits a song title (including bilingual Korean + official English titles,
 * parenthetical aliases, and symbol/delimiter-separated titles such as
 * `"옥탑방 (Rooftop)"`, `"회전목마 (Feat. Zion.T, 원슈타인) (Prod. Slom) / MERRY-GO-ROUND (feat. Zion.T & Wonstein)"`,
 * `"옥탑방 / Rooftop"`, `"옥탑방 - Rooftop"`, `"Title : Subtitle"`, or `"タイトル ~Title~"`)
 * into clean search candidates:
 *  1. Both the Korean/original title and the official English title with all `(...)` / `[...]` removed.
 *  2. Symbol-split sub-parts (`/` `|` `-` `~` `:` `;` `·` `•`) and punctuation-normalized variants
 *     (e.g. `"MERRY-GO-ROUND"` → `"MERRY-GO-ROUND"` and `"MERRY GO ROUND"`).
 *  3. Any alternate title inside `(...)` (`"Rooftop"`), when it is not metadata like
 *     `Official Video`, `Live`, `Remix`, `feat. ...`, `Prod. ...`, `Ver.`, etc.
 */
fun String.titleCandidatesForLyricsSearch(): List<String> {
    if (isBlank()) return emptyList()
    val topSegments = split(MULTI_CANDIDATE_SEPARATOR)
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .ifEmpty { listOf(trim()) }

    val primaryCandidates = mutableListOf<String>()
    val secondaryCandidates = mutableListOf<String>()

    for (segment in topSegments) {
        extractSingleTitleCandidates(segment, primaryCandidates, secondaryCandidates)
    }

    return (primaryCandidates + secondaryCandidates)
        .map { it.replace(WHITESPACE, " ").trim() }
        .filter { it.isNotEmpty() }
        .distinctBy { it.lowercase(Locale.ROOT) }
}

private fun extractSingleTitleCandidates(
    rawInput: String,
    primaryOut: MutableList<String>,
    secondaryOut: MutableList<String>,
) {
    var withCreditsRemoved = rawInput
    CREDITS.forEach { pattern -> withCreditsRemoved = pattern.replace(withCreditsRemoved, " ") }
    val rawCleaned = withCreditsRemoved.replace(WHITESPACE, " ").trim().trim(*TRIM_SYMBOLS).trim()
    if (rawCleaned.isBlank()) return

    val brackets = BRACKET_GROUP.findAll(rawCleaned).toList()
    val aliasBrackets = brackets.filter { match ->
        val inner = match.groupValues[1].trim()
        inner.isNotEmpty() && !isVersionOrMetadataBracket(inner)
    }

    var stripped = rawCleaned
    brackets.forEach { match ->
        stripped = stripped.replaceFirst(match.value, " ")
    }
    var coreWithoutBrackets = stripped.replace(WHITESPACE, " ").trim().trim(*TRIM_SYMBOLS).trim()
    // Strip any unbracketed trailing credits that became exposed after bracket removal
    CREDITS.forEach { pattern -> coreWithoutBrackets = pattern.replace(coreWithoutBrackets, " ") }
    coreWithoutBrackets = coreWithoutBrackets.replace(WHITESPACE, " ").trim().trim(*TRIM_SYMBOLS).trim()

    val tildeMatches = TILDE_WRAPPED.findAll(coreWithoutBrackets).toList()
    val tildeAliases = tildeMatches.mapNotNull { match ->
        match.groupValues[1].replace(WHITESPACE, " ").trim()
            .takeIf { it.isNotEmpty() && !isVersionOrMetadataBracket(it) }
    }
    val coreAfterTilde = if (tildeMatches.isNotEmpty()) {
        var s = coreWithoutBrackets
        tildeMatches.forEach { m -> s = s.replaceFirst(m.value, " ") }
        s.replace(WHITESPACE, " ").trim().trim(*TRIM_SYMBOLS).trim()
    } else {
        coreWithoutBrackets
    }

    val delimiterParts = splitTitleDelimiters(coreAfterTilde)
    if (delimiterParts.size > 1) {
        for (part in delimiterParts) {
            addWithSymbolVariants(part, primaryOut, secondaryOut)
        }
        // Also keep the unsplit core as a secondary candidate in case the delimiter is part of the official title
        addWithSymbolVariants(coreAfterTilde, secondaryOut, secondaryOut)
    } else if (coreAfterTilde.isNotEmpty()) {
        addWithSymbolVariants(coreAfterTilde, primaryOut, secondaryOut)
    }

    for (tildeAlias in tildeAliases) {
        for (part in splitTitleDelimiters(tildeAlias)) {
            addWithSymbolVariants(part, secondaryOut, secondaryOut)
        }
    }

    for (aliasMatch in aliasBrackets) {
        val aliasCore = aliasMatch.groupValues[1].replace(WHITESPACE, " ").trim()
        if (aliasCore.isNotEmpty()) {
            for (part in splitTitleDelimiters(aliasCore)) {
                addWithSymbolVariants(part, secondaryOut, secondaryOut)
            }
        }
    }

    if (primaryOut.isEmpty() && secondaryOut.isEmpty()) {
        addWithSymbolVariants(rawCleaned, primaryOut, secondaryOut)
    }
}

/**
 * Adds [candidate] to [mainOut] and also generates a symbol-stripped/space-separated variant
 * into [variantOut] when the title contains internal symbols like hyphens, colons, dots, or
 * punctuation (e.g. `"MERRY-GO-ROUND"` -> `"MERRY GO ROUND"`, `"Re:make"` -> `"Re make"`).
 */
private fun addWithSymbolVariants(
    candidate: String,
    mainOut: MutableList<String>,
    variantOut: MutableList<String>,
) {
    val clean = candidate.replace(WHITESPACE, " ").trim().trim(*TRIM_SYMBOLS).trim()
    if (clean.isEmpty()) return
    mainOut += clean

    // If the candidate has internal symbols/hyphens/punctuation (other than apostrophes),
    // also add a space-separated version with symbols separated out.
    val symbolSeparated = clean
        .replace(APOSTROPHE_LIKE, "'")
        .replace(INTERNAL_SYMBOL_TO_SPACE, " ")
        .replace(WHITESPACE, " ")
        .trim()
    if (symbolSeparated.isNotEmpty() && !symbolSeparated.equals(clean, ignoreCase = true)) {
        variantOut += symbolSeparated
    }

    // If the candidate has a colon/subtitle or dash without spaces (e.g. "Song: Part 2"),
    // also split into individual parts if each part is a valid non-metadata title.
    if (COLON_OR_MIDDLE_DOT.containsMatchIn(clean)) {
        val subParts = clean.split(COLON_OR_MIDDLE_DOT)
            .map { it.replace(WHITESPACE, " ").trim().trim(*TRIM_SYMBOLS).trim() }
            .filter { it.length >= 2 && !isVersionOrMetadataBracket(it) }
        if (subParts.size >= 2) {
            variantOut.addAll(subParts)
        }
    }
}

/**
 * Splits a bilingual or multi-artist string such as `"소코도모 / sokodomo"`,
 * `"엔플라잉 (N.Flying)"`, or `"ROSÉ & Bruno Mars"` into clean artist search candidates.
 */
fun String.artistCandidatesForLyricsSearch(fromTitle: String? = null): List<String> {
    if (isBlank() && fromTitle.isNullOrBlank()) return emptyList()
    val topSegments = split(MULTI_CANDIDATE_SEPARATOR)
        .map { it.removeSuffix(" - Topic").trim() }
        .filter { it.isNotEmpty() }
        .ifEmpty { listOf(removeSuffix(" - Topic").trim()) }

    val primaryOut = mutableListOf<String>()
    val aliasOut = mutableListOf<String>()

    for (rawCleaned in topSegments) {
        var withoutCredits = rawCleaned
        CREDITS.forEach { pattern -> withoutCredits = pattern.replace(withoutCredits, " ") }
        val brackets = BRACKET_GROUP.findAll(withoutCredits).toList()

        val aliases = brackets.mapNotNull { match ->
            match.groupValues[1].replace(WHITESPACE, " ").trim().takeIf {
                it.isNotEmpty() && !isVersionOrMetadataBracket(it)
            }
        }

        var stripped = withoutCredits
        brackets.forEach { match -> stripped = stripped.replaceFirst(match.value, " ") }
        val primary = stripped.replace(WHITESPACE, " ").trim().trim(*TRIM_SYMBOLS).trim()
        val slashParts = splitSlashOrPipeDelimiters(primary)

        if (slashParts.size > 1) {
            primaryOut.addAll(slashParts)
        } else if (primary.isNotEmpty()) {
            primaryOut.add(primary)
        }
        for (alias in aliases) {
            val subParts = splitSlashOrPipeDelimiters(alias)
            if (subParts.size > 1) aliasOut.addAll(subParts) else aliasOut.add(alias)
        }
    }

    // If the video title contains a hyphen-separated segment (e.g. "회전목마 - 소코도모" or "sokodomo - 회전목마"),
    // also include the hyphen-split title segments as potential secondary artist candidates so uploader channel
    // names like "Mnet TV" can still match the real artist embedded in the video title.
    if (!fromTitle.isNullOrBlank()) {
        for (titleSeg in fromTitle.split(MULTI_CANDIDATE_SEPARATOR)) {
            if (HYPHEN_TILDE_DELIMITER.containsMatchIn(titleSeg)) {
                var cleanSeg = titleSeg
                CREDITS.forEach { pattern -> cleanSeg = pattern.replace(cleanSeg, " ") }
                cleanSeg = BRACKET_GROUP.replace(cleanSeg, " ")
                val parts = cleanSeg.split(HYPHEN_TILDE_DELIMITER)
                    .map { it.replace(WHITESPACE, " ").trim().trim(*TRIM_SYMBOLS).trim() }
                    .filter { it.isNotEmpty() && !isVersionOrMetadataBracket(it) }
                if (parts.size == 2) {
                    aliasOut.addAll(parts)
                }
            }
        }
    }

    return (primaryOut + aliasOut)
        .map { it.replace(WHITESPACE, " ").trim() }
        .filter { it.isNotEmpty() }
        .ifEmpty { listOf(trim()) }
        .distinctBy { it.lowercase(Locale.ROOT) }
}

private fun splitSlashOrPipeDelimiters(text: String): List<String> {
    if (!SLASH_PIPE_DELIMITER.containsMatchIn(text)) return listOf(text).filter { it.isNotEmpty() }
    val parts = text.split(SLASH_PIPE_DELIMITER)
        .map { it.replace(WHITESPACE, " ").trim().trim(*TRIM_SYMBOLS).trim() }
        .filter { it.isNotEmpty() && !isVersionOrMetadataBracket(it) }
    return if (parts.size >= 2) parts else listOf(text).filter { it.isNotEmpty() }
}

private fun splitTitleDelimiters(text: String): List<String> {
    val slashParts = splitSlashOrPipeDelimiters(text)
    if (slashParts.size >= 2) return slashParts

    if (HYPHEN_TILDE_DELIMITER.containsMatchIn(text)) {
        val rawParts = text.split(HYPHEN_TILDE_DELIMITER)
            .map { it.replace(WHITESPACE, " ").trim().trim(*TRIM_SYMBOLS).trim() }
            .filter { it.isNotEmpty() }
        if (rawParts.size >= 2) {
            val nonMetaParts = rawParts.filter { !isVersionOrMetadataBracket(it) }
            if (nonMetaParts.size == 1) {
                // e.g. "Bohemian Rhapsody - 2011 Remaster" -> keep only "Bohemian Rhapsody"
                return nonMetaParts
            }
            if (rawParts.size == 2) {
                val left = rawParts[0]
                val right = rawParts[1]
                // Split on " - " / " ~ " whenever neither side is a version/remaster tag
                // (covers both bilingual titles like "옥탑방 - Rooftop" and "Title - Artist" /
                // "Artist - Title" video titles like "회전목마 - 소코도모").
                if (!isVersionOrMetadataBracket(left) && !isVersionOrMetadataBracket(right)) {
                    return listOf(left, right)
                }
            }
        }
    }
    return listOf(text).filter { it.isNotEmpty() }
}

private fun hasDifferentScripts(a: String, b: String): Boolean {
    val scriptA = dominantScript(a) ?: return false
    val scriptB = dominantScript(b) ?: return false
    return scriptA != scriptB
}

private fun dominantScript(text: String): Character.UnicodeScript? =
    text.codePoints()
        .filter { Character.isLetter(it) }
        .mapToObj { Character.UnicodeScript.of(it) }
        .findFirst()
        .orElse(null)

/**
 * Ordered `(title, artist)` search pairs to try for a track whose title or
 * artist may include both Korean and official English YouTube Music names,
 * parenthetical aliases, or symbols/delimiters.
 *
 * Order prioritizes:
 *  1. Same-language / paired Korean `(korTitle, korArtist)` and English `(engTitle, engArtist)` first.
 *  2. Cross-language combinations `(engTitle, korArtist)` and `(korTitle, engArtist)`.
 *  3. Symbol-split / secondary title aliases and individual collaboration lead artists.
 */
fun searchQueriesFor(title: String, artist: String): List<Pair<String, String>> {
    val titles = title.titleCandidatesForLyricsSearch().ifEmpty { listOf(title.trim()) }
    val artists = artist.artistCandidatesForLyricsSearch(fromTitle = title).ifEmpty { listOf(artist.trim()) }
    val primaryArtist = artists.first()
    val leadSubArtists = artists
        .flatMap { it.split(COLLAB_ARTIST_DELIMITER).map(String::trim) }
        .filter { it.isNotEmpty() && artists.none { a -> a.equals(it, ignoreCase = true) } }
        .distinctBy { it.lowercase(Locale.ROOT) }

    val pairs = mutableListOf<Pair<String, String>>()

    // 1. Pair scripts that match naturally first (e.g. Latin title with Latin artist, Korean title with Korean artist)
    // alongside the primary title + primary artist so official English (engTitle, engArtist) is tried immediately!
    val firstTitle = titles.first()
    pairs += firstTitle to primaryArtist

    for (t in titles) {
        val tScript = dominantScript(t)
        val matchingArtist = artists.firstOrNull { dominantScript(it) == tScript }
        if (matchingArtist != null) {
            pairs += t to matchingArtist
        }
        pairs += t to primaryArtist
    }

    // 2. Pair each candidate title with any remaining artist aliases (e.g. Korean title + English artist, English title + Korean artist)
    for (a in artists.drop(1)) {
        for (t in titles) {
            pairs += t to a
        }
    }

    // 3. If the artist is a collaboration ("ROSÉ & Bruno Mars", "A, B"), also include the individual lead artist ("ROSÉ")
    for (sub in leadSubArtists.take(2)) {
        for (t in titles.take(4)) {
            pairs += t to sub
        }
    }

    return pairs
        .filter { (t, a) -> t.isNotBlank() && a.isNotBlank() }
        .distinctBy { (t, a) -> "${t.lowercase(Locale.ROOT)}|${a.lowercase(Locale.ROOT)}" }
        .take(5)
}

internal fun isVersionOrMetadataBracket(inner: String): Boolean {
    val tokens = inner.lowercase(Locale.ROOT)
        .split(NON_WORD_CHAR)
        .filter { it.isNotEmpty() }
    if (tokens.isEmpty()) return true
    if (tokens.all { it.all(Char::isDigit) }) return true
    return tokens.any { it in NON_ALIAS_BRACKET_WORDS }
}

private val TRIM_SYMBOLS = charArrayOf(',', '-', '–', '—', '~', '～', ':', '：', ';', '/', '／', '|', '｜', '·', '•', '♬', '♪', '♫', '♩', '@')
private val WHITESPACE = Regex("""\s+""")
private val BRACKET_GROUP = Regex("""[(（\[【「『〈《{]([^)）\]】」』〉》}]+)[)）\]】」』〉》}]""")
private val TILDE_WRAPPED = Regex("""[~～]([^~～]+)[~～]""")
private val SLASH_PIPE_DELIMITER = Regex("""\s*[/／|｜ㅣ]\s*""")
private val COLLAB_ARTIST_DELIMITER = Regex(
    """\s*(?:,|&|;|/|\+|×|\s+and\s+|\s+x\s+|\s+with\s+|\s+feat\.?\s+|\s+ft\.?\s+)\s*""",
    RegexOption.IGNORE_CASE,
)
private val HYPHEN_TILDE_DELIMITER = Regex("""\s+[-–—~～@]\s+""")
private val TILDE_DELIMITER = Regex("""\s+[~～]\s+""")
private val COLON_OR_MIDDLE_DOT = Regex("""\s*[:：;·•♬♪♫♩]\s*""")
private val APOSTROPHE_LIKE = Regex("""[’‘`´]""")
private val INTERNAL_SYMBOL_TO_SPACE = Regex("""[-–—~～:：;/／|｜ㅣ·•+&,*_♬♪♫♩@]+""")
private val NON_WORD_CHAR = Regex("""[^\p{L}\p{N}]+""")

private val NON_ALIAS_BRACKET_WORDS = setOf(
    "live", "remix", "remixed", "mix", "acoustic", "unplugged", "instrumental",
    "inst", "karaoke", "cappella", "acapella", "demo", "edit", "version", "ver",
    "cover", "sped", "slowed", "reverb", "nightcore", "lofi", "orchestral",
    "extended", "remaster", "remastered", "deluxe", "bonus", "mono", "stereo",
    "explicit", "clean", "radio", "club", "dub", "vip", "reprise", "interlude",
    "intro", "outro", "ost", "soundtrack", "theme", "from", "prod", "produced",
    "feat", "ft", "featuring", "with", "official", "video", "audio", "mv",
    "lyrics", "lyric", "visualizer", "visualiser", "hd", "hq", "4k",
    "part", "pt", "act", "vol", "japanese", "korean", "english", "chinese",
    "spanish", "french", "german", "italian", "russian", "portuguese",
    "tv", "size", "short", "full", "original", "studio", "session", "encore",
)

private val CREDITS = listOf(
    // Bracketed credits: (feat. X), [ft. X], (with X), (Prod. X), (Produced by X).
    Regex("""\s*[(（\[【]\s*(?:feat|ft|featuring|with|prod|produced(?:\s+by)?)\b[^)）\]】]*[)）\]】]""", RegexOption.IGNORE_CASE),
    // Unbracketed credits running to the end of the title or before a bracket/slash.
    Regex("""\s+(?:feat|ft|featuring|prod|produced\s+by)\.?\s+[^/／|｜(（\[【]+""", RegexOption.IGNORE_CASE),
    // How the upload was labelled, not what was recorded.
    Regex(
        """\s*[(（\[【]\s*(?:official\s*)?(?:music\s*)?""" +
            """(?:video|audio|visuali[sz]er|lyrics?\s*video|lyrics?|m/?v|hd|hq|4k|full\s*song)""" +
            """\s*[)）\]】]""",
        RegexOption.IGNORE_CASE,
    ),
    Regex("""\s*[(（\[【]\s*official\s*[)）\]】]""", RegexOption.IGNORE_CASE),
)
