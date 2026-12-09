package com.music.manychord.data.lyrics

import com.music.manychord.platform.normalizeNfd

/**
 * Converts lyric lines or Latin romanizations into Korean Hangul phonetic script (한국어 발음 표기)
 * when the app/target language is Korean (`ko`), plus Kana-to-Romaji fallback for non-ICU JVM runtimes.
 */
object HangulPronunciation {

    fun toHangulLines(lines: List<String>, sourceLanguage: String): List<String> {
        val lang = sourceLanguage.lowercase()
        return lines.map { line -> toHangulLine(line, lang) }
    }

    fun toHangulLine(line: String, sourceLanguage: String = ""): String {
        if (line.isBlank()) return line
        if (Genius.isSectionHeader(line)) return line

        val hasKana = containsKana(line)
        val afterKana = if (hasKana) convertKanaInText(line) else line
        val isJapanese = sourceLanguage.lowercase().startsWith("ja") || hasKana
        return convertLatinTokensToHangul(afterKana, isJapanese = isJapanese)
    }

    fun containsNonHangulLetters(text: String): Boolean = text.anyCodePoint { cp ->
        cp.isUnicodeLetter() && cp.lyricScript() != LyricScript.HANGUL
    }

    internal fun containsKana(text: String): Boolean = text.any { ch ->
        val code = ch.code
        code in 0x3040..0x309F || code in 0x30A0..0x30FF
    }

    // ---- Japanese Kana -> Romaji (offline fallback when platform ICU is absent) ----

    private val KANA_TO_ROMAJI_DIGRAPHS = mapOf(
        "きゃ" to "kya", "きゅ" to "kyu", "きょ" to "kyo",
        "しゃ" to "sha", "しゅ" to "shu", "しょ" to "sho",
        "ちゃ" to "cha", "ちゅ" to "chu", "ちょ" to "cho",
        "にゃ" to "nya", "にゅ" to "nyu", "にょ" to "nyo",
        "ひゃ" to "hya", "ひゅ" to "hyu", "ひょ" to "hyo",
        "みゃ" to "mya", "みゅ" to "myu", "みょ" to "myo",
        "りゃ" to "rya", "りゅ" to "ryu", "りょ" to "ryo",
        "ぎゃ" to "gya", "ぎゅ" to "gyu", "ぎょ" to "gyo",
        "じゃ" to "ja", "じゅ" to "ju", "じょ" to "jo",
        "びゃ" to "bya", "びゅ" to "byu", "びょ" to "byo",
        "ぴゃ" to "pya", "ぴゅ" to "pyu", "ぴょ" to "pyo",
        "ふぁ" to "fa", "ふぃ" to "fi", "ふぇ" to "fe", "ふぉ" to "fo",
        "てぃ" to "ti", "でぃ" to "di", "とぅ" to "tu", "どぅ" to "du",
        "うぃ" to "wi", "うぇ" to "we", "うぉ" to "wo",
        "ゔぁ" to "va", "ゔぃ" to "vi", "ゔぇ" to "ve", "ゔぉ" to "vo",
        "しぇ" to "she", "ちぇ" to "che", "じぇ" to "je", "つぁ" to "tsa", "つぉ" to "tso",
    )

    private val KANA_TO_ROMAJI_MONOGRAPHS = mapOf(
        'あ' to "a", 'い' to "i", 'う' to "u", 'え' to "e", 'お' to "o",
        'か' to "ka", 'き' to "ki", 'く' to "ku", 'け' to "ke", 'こ' to "ko",
        'さ' to "sa", 'し' to "shi", 'す' to "su", 'せ' to "se", 'そ' to "so",
        'た' to "ta", 'ち' to "chi", 'つ' to "tsu", 'て' to "te", 'と' to "to",
        'な' to "na", 'に' to "ni", 'ぬ' to "nu", 'ね' to "ne", 'の' to "no",
        'は' to "ha", 'ひ' to "hi", 'ふ' to "fu", 'へ' to "he", 'ほ' to "ho",
        'ま' to "ma", 'み' to "mi", 'む' to "mu", 'め' to "me", 'も' to "mo",
        'や' to "ya", 'ゆ' to "yu", 'よ' to "yo",
        'ら' to "ra", 'り' to "ri", 'る' to "ru", 'れ' to "re", 'ろ' to "ro",
        'わ' to "wa", 'ゐ' to "i", 'ゑ' to "e", 'を' to "o",
        'が' to "ga", 'ぎ' to "gi", 'ぐ' to "gu", 'げ' to "ge", 'ご' to "go",
        'ざ' to "za", 'じ' to "ji", 'ず' to "zu", 'ぜ' to "ze", 'ぞ' to "zo",
        'だ' to "da", 'ぢ' to "ji", 'づ' to "zu", 'で' to "de", 'ど' to "do",
        'ば' to "ba", 'び' to "bi", 'ぶ' to "bu", 'べ' to "be", 'ぼ' to "bo",
        'ぱ' to "pa", 'ぴ' to "pi", 'ぷ' to "pu", 'ぺ' to "pe", 'ぽ' to "po",
        'ゔ' to "vu", 'ん' to "n",
        'ぁ' to "a", 'ぃ' to "i", 'ぅ' to "u", 'ぇ' to "e", 'ぉ' to "o",
        'ゃ' to "ya", 'ゅ' to "yu", 'ょ' to "yo", 'ゎ' to "wa",
    )

    internal fun kanaToRomaji(input: String): String {
        val hira = katakanaToHiragana(input)
        val out = StringBuilder()
        var i = 0
        var sokuon = false
        while (i < hira.length) {
            if (hira[i] == 'っ') {
                sokuon = true
                i++
                continue
            }
            if (i + 1 < hira.length) {
                val pair = hira.substring(i, i + 2)
                val mapped = KANA_TO_ROMAJI_DIGRAPHS[pair]
                if (mapped != null) {
                    if (sokuon && mapped.isNotEmpty()) {
                        out.append(if (mapped.startsWith("ch")) 't' else mapped[0])
                        sokuon = false
                    }
                    out.append(mapped)
                    i += 2
                    continue
                }
            }
            val ch = hira[i]
            if (ch == 'ー') {
                if (out.isNotEmpty() && out.last() in "aiueo") out.append(out.last())
                i++
                continue
            }
            val mono = KANA_TO_ROMAJI_MONOGRAPHS[ch]
            if (mono != null) {
                if (sokuon && mono.isNotEmpty()) {
                    out.append(if (mono.startsWith("ch")) 't' else mono[0])
                    sokuon = false
                }
                out.append(mono)
            } else {
                sokuon = false
                out.append(ch)
            }
            i++
        }
        return out.toString()
    }

    // ---- Japanese Kana -> Hangul ----

    private fun katakanaToHiragana(text: String): String = buildString(text.length) {
        for (ch in text) {
            val code = ch.code
            if (code in 0x30A1..0x30F6) {
                append((code - 0x60).toChar())
            } else {
                append(ch)
            }
        }
    }

    private val KANA_DIGRAPHS = mapOf(
        "きゃ" to "캬", "きゅ" to "큐", "きょ" to "쿄",
        "しゃ" to "샤", "しゅ" to "슈", "しょ" to "쇼",
        "ちゃ" to "차", "ちゅ" to "추", "ちょ" to "초",
        "にゃ" to "냐", "にゅ" to "뉴", "にょ" to "뇨",
        "ひゃ" to "햐", "ひゅ" to "휴", "ひょ" to "효",
        "みゃ" to "먀", "みゅ" to "뮤", "みょ" to "묘",
        "りゃ" to "랴", "りゅ" to "류", "りょ" to "료",
        "ぎゃ" to "갸", "ぎゅ" to "규", "ぎょ" to "교",
        "じゃ" to "자", "じゅ" to "주", "じょ" to "조",
        "びゃ" to "뱌", "びゅ" to "뷰", "びょ" to "뵤",
        "ぴゃ" to "퍄", "ぴゅ" to "퓨", "ぴょ" to "표",
        "ふぁ" to "파", "ふぃ" to "피", "ふぇ" to "페", "ふぉ" to "포",
        "てぃ" to "티", "でぃ" to "디", "とぅ" to "투", "どぅ" to "두",
        "うぃ" to "위", "うぇ" to "웨", "うぉ" to "워",
        "ゔぁ" to "바", "ゔぃ" to "비", "ゔぇ" to "베", "ゔぉ" to "보",
        "しぇ" to "셰", "ちぇ" to "체", "じぇ" to "제", "つぁ" to "차", "つぉ" to "초",
    )

    private val KANA_MONOGRAPHS = mapOf(
        'あ' to "아", 'い' to "이", 'う' to "우", 'え' to "에", 'お' to "오",
        'か' to "카", 'き' to "키", 'く' to "쿠", 'け' to "케", 'こ' to "코",
        'さ' to "사", 'し' to "시", 'す' to "스", 'せ' to "세", 'そ' to "소",
        'た' to "타", 'ち' to "치", 'つ' to "츠", 'て' to "테", 'と' to "토",
        'な' to "나", 'に' to "니", 'ぬ' to "누", 'ね' to "네", 'の' to "노",
        'は' to "하", 'ひ' to "히", 'ふ' to "후", 'へ' to "헤", 'ほ' to "호",
        'ま' to "마", 'み' to "미", 'む' to "무", 'め' to "메", 'も' to "모",
        'や' to "야", 'ゆ' to "유", 'よ' to "요",
        'ら' to "라", 'り' to "리", 'る' to "루", 'れ' to "레", 'ろ' to "로",
        'わ' to "와", 'ゐ' to "이", 'ゑ' to "에", 'を' to "오",
        'が' to "가", 'ぎ' to "기", 'ぐ' to "구", 'げ' to "게", 'ご' to "고",
        'ざ' to "자", 'じ' to "지", 'ず' to "즈", 'ぜ' to "제", 'ぞ' to "조",
        'だ' to "다", 'ぢ' to "지", 'づ' to "즈", 'で' to "데", 'ど' to "도",
        'ば' to "바", 'び' to "비", 'ぶ' to "부", 'べ' to "베", 'ぼ' to "보",
        'ぱ' to "파", 'ぴ' to "피", 'ぷ' to "푸", 'ぺ' to "페", 'ぽ' to "포",
        'ゔ' to "부",
        'ぁ' to "아", 'ぃ' to "이", 'ぅ' to "우", 'ぇ' to "에", 'ぉ' to "오",
        'ゃ' to "야", 'ゅ' to "유", 'ょ' to "요", 'ゎ' to "와",
    )

    private fun convertKanaInText(input: String): String {
        val hira = katakanaToHiragana(input)
        val out = StringBuilder()
        var i = 0
        while (i < hira.length) {
            if (i + 1 < hira.length) {
                val pair = hira.substring(i, i + 2)
                val mappedPair = KANA_DIGRAPHS[pair]
                if (mappedPair != null) {
                    out.append(mappedPair)
                    i += 2
                    continue
                }
            }
            val ch = hira[i]
            when (ch) {
                'っ' -> {
                    if (out.isNotEmpty() && isHangulSyllable(out.last())) {
                        val lastIdx = out.length - 1
                        out[lastIdx] = addBatchimIfEmpty(out[lastIdx], 19) // ㅅ 받침
                    }
                    i++
                }
                'ん' -> {
                    if (out.isNotEmpty() && isHangulSyllable(out.last())) {
                        val lastIdx = out.length - 1
                        val updated = addBatchimIfEmpty(out[lastIdx], 4) // ㄴ 받침
                        if (updated != out[lastIdx]) {
                            out[lastIdx] = updated
                        } else {
                            out.append('응')
                        }
                    } else {
                        out.append('응')
                    }
                    i++
                }
                'ー' -> {
                    i++
                }
                else -> {
                    val mono = KANA_MONOGRAPHS[ch]
                    if (mono != null) {
                        out.append(mono)
                    } else {
                        out.append(ch)
                    }
                    i++
                }
            }
        }
        return out.toString()
    }

    // ---- Latin (Romaji / English / Pinyin) -> Hangul ----

    private val WORD_REGEX = Regex("[A-Za-zÀ-ÖØ-öø-ÿĀ-žǍ-ǰ']+([\\u2019'][A-Za-z]+)*")
    private val COMBINING_MARKS = Regex("\\p{Mn}+")

    private fun convertLatinTokensToHangul(text: String, isJapanese: Boolean): String {
        val stripped = stripDiacritics(text)
        return WORD_REGEX.replace(stripped) { match ->
            val word = match.value.replace('\u2019', '\'').lowercase()
            if (isJapanese && isLikelyRomajiWord(word)) {
                romajiWordToHangul(word)
            } else {
                englishWordToHangul(word)
            }
        }
    }

    private fun stripDiacritics(text: String): String = buildString(text.length) {
        for (ch in text) {
            when {
                isHangulSyllable(ch) || ch.code in 0x3130..0x318F || ch.code in 0x1100..0x11FF -> append(ch)
                ch == 'ł' -> append('l')
                ch == 'Ł' -> append('L')
                ch == 'ø' -> append('o')
                ch == 'Ø' -> append('O')
                ch.code > 127 -> {
                    val nfd = normalizeNfd(ch.toString()).replace(COMBINING_MARKS, "")
                    append(nfd)
                }
                else -> append(ch)
            }
        }
    }

    private fun isLikelyRomajiWord(word: String): Boolean {
        val clean = word.replace("'", "")
        if (clean in ENGLISH_COMMON_WORDS) return false
        return ROMAJI_PATTERN.matches(clean)
    }

    private val ROMAJI_PATTERN = Regex(
        "^(?:[aiueo]|n(?![aiueoy])|(?:k|g|s|z|t|d|n|h|b|p|m|r|w|y|f|v|j|ch|sh|ts|ky|gy|sh|ch|ny|hy|by|py|my|ry)[aiueo])+$",
    )

    private val ROMAJI_SYLLABLES = listOf(
        "kya" to "캬", "kyu" to "큐", "kyo" to "쿄",
        "sha" to "샤", "shu" to "슈", "sho" to "쇼", "shi" to "시",
        "cha" to "차", "chu" to "추", "cho" to "초", "chi" to "치",
        "nya" to "냐", "nyu" to "뉴", "nyo" to "뇨",
        "hya" to "햐", "hyu" to "휴", "hyo" to "효",
        "mya" to "먀", "myu" to "뮤", "myo" to "묘",
        "rya" to "랴", "ryu" to "류", "ryo" to "료",
        "gya" to "갸", "gyu" to "규", "gyo" to "교",
        "jya" to "자", "jyu" to "주", "jyo" to "조",
        "bya" to "뱌", "byu" to "뷰", "byo" to "뵤",
        "pya" to "퍄", "pyu" to "퓨", "pyo" to "표",
        "tsu" to "츠", "dzu" to "즈", "dzi" to "지",
        "ka" to "카", "ki" to "키", "ku" to "쿠", "ke" to "케", "ko" to "코",
        "sa" to "사", "si" to "시", "su" to "스", "se" to "세", "so" to "소",
        "ta" to "타", "ti" to "티", "tu" to "투", "te" to "테", "to" to "토",
        "na" to "나", "ni" to "니", "nu" to "누", "ne" to "네", "no" to "노",
        "ha" to "하", "hi" to "히", "fu" to "후", "hu" to "후", "he" to "헤", "ho" to "호",
        "ma" to "마", "mi" to "미", "mu" to "무", "me" to "메", "mo" to "모",
        "ya" to "야", "yu" to "유", "yo" to "요",
        "ra" to "라", "ri" to "리", "ru" to "루", "re" to "레", "ro" to "로",
        "wa" to "와", "wi" to "위", "we" to "웨", "wo" to "오",
        "ga" to "가", "gi" to "기", "gu" to "구", "ge" to "게", "go" to "고",
        "za" to "자", "zi" to "지", "zu" to "즈", "ze" to "제", "zo" to "조",
        "ja" to "자", "ji" to "지", "ju" to "주", "je" to "제", "jo" to "조",
        "da" to "다", "di" to "디", "du" to "두", "de" to "데", "do" to "도",
        "ba" to "바", "bi" to "비", "bu" to "부", "be" to "베", "bo" to "보",
        "pa" to "파", "pi" to "피", "pu" to "푸", "pe" to "페", "po" to "포",
        "fa" to "파", "fi" to "피", "fe" to "페", "fo" to "포",
        "va" to "바", "vi" to "비", "vu" to "부", "ve" to "베", "vo" to "보",
        "la" to "라", "li" to "리", "lu" to "루", "le" to "레", "lo" to "로",
        "a" to "아", "i" to "이", "u" to "우", "e" to "에", "o" to "오",
    )

    internal fun romajiWordToHangul(word: String): String {
        val clean = word.lowercase().replace("'", "")
        val out = StringBuilder()
        var i = 0
        while (i < clean.length) {
            if (i + 1 < clean.length && clean[i] == clean[i + 1] && clean[i] !in "aiueon") {
                if (out.isNotEmpty() && isHangulSyllable(out.last())) {
                    out[out.length - 1] = addBatchimIfEmpty(out.last(), 19)
                }
                i++
                continue
            }
            if (clean.startsWith("tch", i)) {
                if (out.isNotEmpty() && isHangulSyllable(out.last())) {
                    out[out.length - 1] = addBatchimIfEmpty(out.last(), 19)
                }
                i++
                continue
            }
            if (clean[i] == 'n') {
                val next = clean.getOrNull(i + 1)
                if (next == null || (next !in "aiueoy")) {
                    if (out.isNotEmpty() && isHangulSyllable(out.last())) {
                        val updated = addBatchimIfEmpty(out.last(), 4)
                        if (updated != out.last()) {
                            out[out.length - 1] = updated
                        } else {
                            out.append('응')
                        }
                    } else {
                        out.append('응')
                    }
                    if (next == 'n') i += 2 else i += 1
                    continue
                }
            }
            var matched = false
            for ((rom, kor) in ROMAJI_SYLLABLES) {
                if (clean.startsWith(rom, i)) {
                    out.append(kor)
                    i += rom.length
                    matched = true
                    break
                }
            }
            if (!matched) {
                i++
            }
        }
        return out.toString().ifEmpty { word }
    }

    // ---- English / General Latin -> Hangul ----

    private val ENGLISH_COMMON_WORDS = mapOf(
        "i" to "아이", "i'm" to "아임", "im" to "아임", "i'll" to "아일", "i've" to "아이브", "i'd" to "아이드",
        "you" to "유", "you're" to "유어", "your" to "유어", "yours" to "유어스", "you'll" to "유일", "you've" to "유브",
        "he" to "히", "he's" to "히즈", "his" to "히즈", "him" to "힘",
        "she" to "쉬", "she's" to "쉬즈", "her" to "허", "hers" to "허즈",
        "we" to "위", "we're" to "위어", "we'll" to "윌", "we've" to "위브", "our" to "아워", "us" to "어스",
        "they" to "데이", "they're" to "데어", "their" to "데어", "them" to "뎀",
        "it" to "잇", "it's" to "잇츠", "its" to "잇츠",
        "me" to "미", "my" to "마이", "mine" to "마인",
        "the" to "더", "a" to "어", "an" to "앤",
        "and" to "앤드", "or" to "오어", "but" to "벗", "so" to "소", "if" to "이프",
        "in" to "인", "on" to "온", "at" to "앳", "to" to "투", "for" to "포", "of" to "오브", "with" to "위드",
        "from" to "프롬", "by" to "바이", "about" to "어바웃", "into" to "인투", "over" to "오버", "after" to "애프터",
        "under" to "언더", "between" to "비트윈", "through" to "스루", "without" to "위드아웃", "around" to "어라운드",
        "is" to "이즈", "am" to "앰", "are" to "아", "was" to "워즈", "were" to "워", "be" to "비", "been" to "빈",
        "have" to "해브", "has" to "해즈", "had" to "해드", "do" to "두", "does" to "더즈", "did" to "디드",
        "don't" to "돈트", "dont" to "돈트", "doesn't" to "더즌트", "didn't" to "디든트",
        "can" to "캔", "can't" to "캔트", "cant" to "캔트", "cannot" to "캐낫", "could" to "쿠드", "couldn't" to "쿠든트",
        "isn't" to "이즌트", "isnt" to "이즌트", "aren't" to "아른트", "arent" to "아른트",
        "wasn't" to "워즌트", "wasnt" to "워즌트", "weren't" to "워른트", "werent" to "워른트",
        "haven't" to "해븐트", "havent" to "해븐트", "hasn't" to "해즌트", "hasnt" to "해즌트", "hadn't" to "해든트", "hadnt" to "해든트",
        "ain't" to "에인트", "aint" to "에인트", "won't" to "원트", "wont" to "원트",
        "will" to "윌", "would" to "우드", "wouldn't" to "우든트", "wouldnt" to "우든트",
        "should" to "슈드", "shouldn't" to "슈든트", "shouldnt" to "슈든트", "must" to "머스트", "might" to "마이트", "may" to "메이",
        "not" to "낫", "no" to "노", "yes" to "예스", "yeah" to "예", "oh" to "오", "ah" to "아", "ooh" to "우",
        "hey" to "헤이", "uh" to "어", "hmm" to "음", "mm" to "음", "la" to "라", "na" to "나", "baby" to "베이비",
        "love" to "러브", "heart" to "하트", "night" to "나이트", "light" to "라이트", "right" to "라이트",
        "time" to "타임", "life" to "라이프", "like" to "라이크", "live" to "리브", "give" to "기브",
        "know" to "노우", "now" to "나우", "how" to "하우", "down" to "다운", "town" to "타운",
        "what" to "왓", "when" to "웬", "where" to "웨어", "why" to "와이", "who" to "후", "which" to "위치",
        "that" to "댓", "this" to "디스", "these" to "디즈", "those" to "도즈", "there" to "데어", "here" to "히어",
        "all" to "올", "call" to "콜", "fall" to "폴", "wall" to "월", "small" to "스몰", "tall" to "톨",
        "one" to "원", "two" to "투", "three" to "스리", "four" to "포", "five" to "파이브",
        "go" to "고", "going" to "고잉", "gonna" to "고너", "wanna" to "워너", "gotta" to "가터", "lemme" to "렛미",
        "come" to "컴", "some" to "썸", "home" to "홈", "done" to "던", "gone" to "곤", "none" to "넌",
        "see" to "씨", "feel" to "필", "keep" to "킵", "need" to "니드", "free" to "프리", "deep" to "딥",
        "make" to "메이크", "take" to "테이크", "wake" to "웨이크", "break" to "브레이크", "shake" to "셰이크",
        "name" to "네임", "same" to "세임", "game" to "게임", "came" to "케임", "fame" to "페임",
        "shine" to "샤인", "fine" to "파인", "line" to "라인", "nine" to "나인", "wine" to "와인",
        "hope" to "호프", "rope" to "로프", "share" to "셰어", "care" to "케어", "dare" to "데어", "future" to "퓨처",
        "way" to "웨이", "day" to "데이", "say" to "세이", "stay" to "스테이", "play" to "플레이", "away" to "어웨이",
        "world" to "월드", "girl" to "걸", "boy" to "보이", "joy" to "조이", "eyes" to "아이즈", "sky" to "스카이",
        "fly" to "플라이", "cry" to "크라이", "try" to "트라이", "high" to "하이", "sigh" to "사이", "die" to "다이", "lie" to "라이",
        "never" to "네버", "ever" to "에버", "forever" to "포에버", "together" to "투게더", "better" to "베터",
        "only" to "온리", "lonely" to "론리", "really" to "리얼리", "always" to "올웨이즈", "maybe" to "메이비",
        "just" to "저스트", "still" to "스틸", "till" to "틸", "until" to "언틸", "well" to "웰", "tell" to "텔",
        "back" to "백", "black" to "블랙", "track" to "트랙", "look" to "룩", "took" to "툭", "book" to "북", "good" to "굿",
        "more" to "모어", "before" to "비포", "door" to "도어", "floor" to "플로어",
        "mind" to "마인드", "find" to "파인드", "kind" to "카인드", "blind" to "블라인드", "behind" to "비하인드",
        "hold" to "홀드", "cold" to "콜드", "old" to "올드", "gold" to "골드", "told" to "톨드",
        "dance" to "댄스", "chance" to "찬스", "glance" to "글랜스", "romance" to "로맨스",
        "dream" to "드림", "dreams" to "드림즈", "sweet" to "스위트", "street" to "스트리트", "meet" to "미트",
        "fire" to "파이어", "desire" to "디자이어", "higher" to "하이어", "tired" to "타이어드",
        "water" to "워터", "nothing" to "낫싱", "something" to "썸싱", "everything" to "에브리싱", "anything" to "애니싱",
        "cause" to "커즈", "'cause" to "커즈", "because" to "비커즈", "enough" to "이너프", "tough" to "터프", "rough" to "러프",
        "thought" to "소트", "brought" to "브로트", "caught" to "코트", "taught" to "토트",
        "place" to "플레이스", "face" to "페이스", "space" to "스페이스", "grace" to "그레이스",
        "club" to "클럽", "bar" to "바", "star" to "스타", "far" to "파", "car" to "카",
        "lover" to "러버", "other" to "아더", "another" to "어나더", "mother" to "마더", "brother" to "브라더",
        "friends" to "프렌즈", "friend" to "프렌드", "end" to "엔드", "send" to "센드", "spend" to "스펜드",
        "table" to "테이블", "able" to "에이블", "shots" to "샷츠", "shot" to "샷", "hot" to "핫", "got" to "갓",
        "fast" to "패스트", "last" to "라스트", "past" to "패스트", "then" to "덴", "than" to "댄",
        "talk" to "토크", "walk" to "워크", "slow" to "슬로우", "show" to "쇼", "grow" to "그로우", "flow" to "플로우",
        "start" to "스타트", "part" to "파트", "art" to "아트", "up" to "업", "cup" to "컵",
        "trust" to "트러스트", "must" to "머스트", "dust" to "더스트", "put" to "풋", "push" to "푸시", "pull" to "풀",
        "body" to "바디", "somebody" to "썸바디", "nobody" to "노바디", "everybody" to "에브리바디",
        "stop" to "스톱", "top" to "톱", "drop" to "드롭", "shop" to "숍",
        "hand" to "핸드", "hands" to "핸즈", "stand" to "스탠드", "land" to "랜드", "band" to "밴드",
        "man" to "맨", "woman" to "우먼", "people" to "피플", "little" to "리틀", "middle" to "미들",
        "shape" to "셰이프", "taste" to "테이스트", "waste" to "웨이스트",
        "soul" to "소울", "control" to "컨트롤", "roll" to "롤", "whole" to "홀",
        "music" to "뮤직", "magic" to "매직", "tragic" to "트래직", "rhythm" to "리듬",
        "kiss" to "키스", "miss" to "미스", "wish" to "위시", "touch" to "터치", "much" to "머치", "such" to "서치",
        "rain" to "레인", "pain" to "페인", "again" to "어게인", "train" to "트레인", "brain" to "브레인",
        "sun" to "선", "run" to "런", "fun" to "펀", "gun" to "건",
        "moon" to "문", "soon" to "순", "room" to "룸", "boom" to "붐",
        "blue" to "블루", "true" to "트루", "new" to "뉴", "few" to "퓨", "knew" to "뉴",
        "head" to "헤드", "dead" to "데드", "red" to "레드", "bed" to "베드", "said" to "세드",
        "left" to "레프트", "next" to "넥스트", "best" to "베스트", "rest" to "레스트", "test" to "테스트",
        "real" to "리얼", "deal" to "딜", "heal" to "힐", "steal" to "스틸",
        "sound" to "사운드", "found" to "파운드", "ground" to "그라운드", "round" to "라운드",
        "voice" to "보이스", "choice" to "초이스", "noise" to "노이즈",
        "peace" to "피스", "piece" to "피스", "please" to "플리즈", "leave" to "리브", "believe" to "빌리브",
        "breathe" to "브리드", "breath" to "브레스", "death" to "데스",
        "close" to "클로즈", "lose" to "루즈", "choose" to "추즈",
        "open" to "오픈", "broken" to "브로큰", "spoken" to "스포큰",
        "turn" to "턴", "burn" to "번", "learn" to "런", "hurt" to "허트",
        "sing" to "싱", "ring" to "링", "bring" to "브링", "thing" to "싱", "things" to "싱즈", "wing" to "윙", "king" to "킹",
        "song" to "송", "long" to "롱", "strong" to "스트롱", "wrong" to "롱",
        "young" to "영", "sung" to "성", "hung" to "헝", "tongue" to "텅",
    )

    private fun englishWordToHangul(rawWord: String): String {
        val word = rawWord.lowercase()
        ENGLISH_COMMON_WORDS[word]?.let { return it }

        if (word.endsWith("in'") && word.length > 4) {
            val stem = word.dropLast(3) + "ing"
            ENGLISH_COMMON_WORDS[stem]?.let { return it }
            return phoneticEnglishToHangul(stem)
        }
        val clean = word.replace("'", "")
        ENGLISH_COMMON_WORDS[clean]?.let { return it }
        return phoneticEnglishToHangul(clean)
    }

    private data class ConsonantRule(
        val pattern: String,
        val initialIndex: Int,
        val standalone: String,
        val batchimIndex: Int = 0,
    )

    private val CONSONANT_RULES = listOf(
        ConsonantRule("tch", 14, "치", 19),
        ConsonantRule("sh", 9, "시", 0),
        ConsonantRule("ch", 14, "치", 0),
        ConsonantRule("th", 3, "스", 19),
        ConsonantRule("ph", 17, "프", 17),
        ConsonantRule("wh", 11, "와", 0),
        ConsonantRule("ck", 15, "크", 1),
        ConsonantRule("ng", 11, "응", 21),
        ConsonantRule("qu", 15, "쿠", 1),
        ConsonantRule("k", 15, "크", 1),
        ConsonantRule("g", 0, "그", 1),
        ConsonantRule("n", 2, "느", 4),
        ConsonantRule("d", 3, "드", 7),
        ConsonantRule("t", 16, "트", 19),
        ConsonantRule("r", 5, "르", 8),
        ConsonantRule("l", 5, "을", 8),
        ConsonantRule("m", 6, "므", 16),
        ConsonantRule("b", 7, "브", 17),
        ConsonantRule("v", 7, "브", 17),
        ConsonantRule("p", 17, "프", 17),
        ConsonantRule("f", 17, "프", 17),
        ConsonantRule("s", 9, "스", 19),
        ConsonantRule("z", 12, "즈", 0),
        ConsonantRule("j", 12, "지", 0),
        ConsonantRule("c", 15, "크", 1),
        ConsonantRule("h", 18, "흐", 0),
        ConsonantRule("w", 11, "우", 0),
        ConsonantRule("y", 11, "이", 0),
        ConsonantRule("x", 15, "크스", 1),
    )

    private data class VowelRule(
        val pattern: String,
        val jungIndex: Int,
        val extraSyllable: String = "",
    )

    private val VOWEL_RULES = listOf(
        VowelRule("igh", 0, "이"),
        VowelRule("eer", 20, "어"),
        VowelRule("ear", 20, "어"),
        VowelRule("air", 5, "어"),
        VowelRule("are", 5, "어"),
        VowelRule("our", 0, "워"),
        VowelRule("oor", 8, "어"),
        VowelRule("oo", 13),
        VowelRule("ee", 20),
        VowelRule("ea", 20),
        VowelRule("ai", 5, "이"),
        VowelRule("ay", 5, "이"),
        VowelRule("ey", 5, "이"),
        VowelRule("ei", 5, "이"),
        VowelRule("oa", 8),
        VowelRule("ow", 0, "우"),
        VowelRule("ou", 0, "우"),
        VowelRule("au", 8),
        VowelRule("aw", 8),
        VowelRule("oi", 8, "이"),
        VowelRule("oy", 8, "이"),
        VowelRule("ie", 20),
        VowelRule("ew", 17),
        VowelRule("ar", 0),
        VowelRule("er", 4),
        VowelRule("ir", 4),
        VowelRule("ur", 4),
        VowelRule("or", 8),
        VowelRule("ya", 2),
        VowelRule("yu", 17),
        VowelRule("yo", 12),
        VowelRule("ye", 7),
        VowelRule("wa", 9),
        VowelRule("wo", 14),
        VowelRule("wi", 16),
        VowelRule("we", 15),
        VowelRule("a", 1),
        VowelRule("e", 5),
        VowelRule("i", 20),
        VowelRule("o", 8),
        VowelRule("u", 4),
        VowelRule("y", 20),
    )

    private fun phoneticEnglishToHangul(word: String): String {
        if (word.isEmpty()) return word
        var w = word
            .replace("tion", "shun")
            .replace("sion", "zhun")
            .replace("ture", "cher")
            .replace("ight", "ait")
            .replace("ough", "of")
            .replace("dge", "j")

        if (w.length >= 4 && w.endsWith("e") && w[w.length - 2] !in "aeiouy" && w[w.length - 3] in "aeiouy") {
            val vPos = w.length - 3
            val vChar = w[vPos]
            val longVowelReplacement = when (vChar) {
                'a' -> "ei"
                'i' -> "ai"
                'o' -> "ou"
                'u' -> "yu"
                else -> vChar.toString()
            }
            w = w.substring(0, vPos) + longVowelReplacement + w[w.length - 2]
        }

        val out = StringBuilder()
        var i = 0
        while (i < w.length) {
            if (i + 1 < w.length && w[i] == w[i + 1] && w[i] !in "aeiouy") {
                i++
                continue
            }

            val directVowel = matchVowel(w, i)
            if (directVowel != null) {
                out.append(composeHangul(11, directVowel.jungIndex, 0))
                if (directVowel.extraSyllable.isNotEmpty()) out.append(directVowel.extraSyllable)
                i += directVowel.pattern.length
                continue
            }

            val cons = matchConsonant(w, i)
            if (cons == null) {
                i++
                continue
            }
            val afterCons = i + cons.pattern.length

            val effectiveInit = if (cons.pattern == "c" && w.getOrNull(afterCons) in listOf('e', 'i', 'y')) {
                9
            } else {
                cons.initialIndex
            }

            val nextVowel = matchVowel(w, afterCons)
            if (nextVowel != null) {
                out.append(composeHangul(effectiveInit, nextVowel.jungIndex, 0))
                if (nextVowel.extraSyllable.isNotEmpty()) out.append(nextVowel.extraSyllable)
                i = afterCons + nextVowel.pattern.length
            } else {
                if (cons.batchimIndex > 0 && out.isNotEmpty() && isHangulSyllable(out.last())) {
                    val last = out.last()
                    val withBatchim = addBatchimIfEmpty(last, cons.batchimIndex)
                    if (withBatchim != last) {
                        out[out.length - 1] = withBatchim
                    } else {
                        out.append(cons.standalone)
                    }
                } else {
                    out.append(cons.standalone)
                }
                i = afterCons
            }
        }
        return out.toString().ifEmpty { word }
    }

    private fun matchVowel(w: String, index: Int): VowelRule? {
        if (index >= w.length) return null
        for (rule in VOWEL_RULES) {
            if (w.startsWith(rule.pattern, index)) return rule
        }
        return null
    }

    private fun matchConsonant(w: String, index: Int): ConsonantRule? {
        if (index >= w.length) return null
        for (rule in CONSONANT_RULES) {
            if (w.startsWith(rule.pattern, index)) return rule
        }
        return null
    }

    private fun composeHangul(cho: Int, jung: Int, jong: Int): Char =
        (0xAC00 + (cho * 21 + jung) * 28 + jong).toChar()

    private fun isHangulSyllable(ch: Char): Boolean = ch.code in 0xAC00..0xD7A3

    private fun addBatchimIfEmpty(ch: Char, jong: Int): Char {
        val code = ch.code - 0xAC00
        if (code < 0 || code >= 11172) return ch
        val currentJong = code % 28
        if (currentJong != 0) return ch
        return (ch.code + jong).toChar()
    }
}
