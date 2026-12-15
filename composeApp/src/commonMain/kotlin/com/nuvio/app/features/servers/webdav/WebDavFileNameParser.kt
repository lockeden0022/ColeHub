package com.nuvio.app.features.servers.webdav

/**
 * Parses media titles, years and episode positions out of file and folder names found on
 * WebDAV shares. Handles both the tidy `Name (Year)` library layout and scene-style names
 * like `Name.Of.Movie.2024.1080p.WEB-DL`.
 */
internal object WebDavFileNameParser {

    val videoExtensions = setOf(
        "mkv", "mp4", "m4v", "avi", "mov", "wmv", "flv", "webm", "ts", "m2ts", "mpg", "mpeg", "3gp",
    )

    val subtitleExtensions = setOf("srt", "ass", "ssa", "sub", "vtt")

    fun isVideo(fileName: String): Boolean =
        fileName.substringAfterLast('.', "").lowercase() in videoExtensions

    fun isSubtitle(fileName: String): Boolean =
        fileName.substringAfterLast('.', "").lowercase() in subtitleExtensions

    data class ParsedTitle(
        val title: String,
        val year: Int?,
    )

    private val parenthesesYear = Regex("""\((19|20)\d{2}\)""")
    private val bracketed = Regex("""[\[\(][^\[\]\(\)]*[\]\)]""")
    private val sceneYear = Regex("""(?:^|[.\s_\-])(19\d{2}|20\d{2})(?:[.\s_\-]|$)""")
    private val qualityTail = Regex(
        """(?:^|[.\s_])(480p|576p|720p|1080p|2160p|4320p|4k|8k|hdr|hdr10|dv|bluray|blu-ray|bdrip|brrip|web-dl|webdl|webrip|web|hdtv|hdrip|dvdrip|x264|x265|h264|h265|hevc|avc|aac|dts|ac3|eac3|atmos|truehd|ddp5[.\s_]?1|remux|repack|proper|complete|internal|multi|dual)([.\s_].*)?$""",
        RegexOption.IGNORE_CASE,
    )

    /** Extracts the display title and year from a file or folder name. */
    fun parseTitleYear(rawName: String): ParsedTitle {
        var name = rawName.substringAfterLast('/').trim()
        val ext = name.substringAfterLast('.', "")
        if (ext.length in 2..4 && ext.all { it.isLetterOrDigit() }) {
            name = name.substringBeforeLast('.')
        }
        var year: Int? = null

        parenthesesYear.find(name)?.let { match ->
            year = match.value.trim('(', ')').toIntOrNull()
            name = name.replace(match.value, " ")
        }

        // Scene naming: separators are dots/underscores.
        if (name.count { it == '.' } >= 2) {
            if (year == null) {
                year = sceneYear.find(name)?.groupValues?.getOrNull(1)?.toIntOrNull()
            }
            // Cut the quality tail first so it doesn't bleed into the title.
            qualityTail.find(name)?.let { match ->
                if (match.range.first > 0) name = name.substring(0, match.range.first)
            }
            name = name.replace(Regex("""[._]"""), " ")
        } else {
            if (year == null) {
                year = sceneYear.find(name)?.groupValues?.getOrNull(1)?.toIntOrNull()
            }
            qualityTail.find(name)?.let { match ->
                if (match.range.first > 0) name = name.substring(0, match.range.first)
            }
        }

        name = bracketed.replace(name, " ")
        name = name.replace(Regex("""\s+"""), " ").trim().trim('-', '–')

        return ParsedTitle(title = name, year = year)
    }

    data class ParsedEpisode(
        val season: Int,
        val episode: Int,
        /** Version suffix like the `(2)` in `Show - S01E01 (2).mp4`, used to group variants. */
        val variant: String?,
    )

    private val episodePatterns = listOf(
        Regex("""[sS](\d{1,2})[eE](\d{1,3})"""),
        Regex("""(?:^|[\s.\-_])(\d{1,2})x(\d{1,3})(?:[\s.\-_]|$)"""),
        Regex("""(?:^|[\s.\-_])[eE][pP]?(\d{1,3})(?:[\s.\-_]|$)"""),
    )
    private val variantSuffix = Regex("""\((\d+)\)\s*$""")

    /** Extracts season/episode out of a video file name; season defaults to 1 for E-only patterns. */
    fun parseEpisode(fileName: String): ParsedEpisode? {
        val base = fileName.substringAfterLast('/').substringBeforeLast('.')
        for ((index, pattern) in episodePatterns.withIndex()) {
            val match = pattern.find(base) ?: continue
            val season: Int
            val episode: Int
            if (pattern.pattern.startsWith("(?:^|[\\s.\\-_])[eE]")) {
                season = 1
                episode = match.groupValues[1].toIntOrNull() ?: continue
            } else {
                season = match.groupValues[1].toIntOrNull() ?: continue
                episode = match.groupValues[2].toIntOrNull() ?: continue
            }
            if (season < 0 || season > 99 || episode <= 0 || episode > 999) continue
            val variant = variantSuffix.find(base)?.groupValues?.getOrNull(1)
            return ParsedEpisode(season = season, episode = episode, variant = variant)
        }
        return null
    }

    /** Season number hints from a folder name like `Season 01`, `S01`, `Season 1`. */
    fun parseSeasonFolder(name: String): Int? {
        val match = Regex("""(?:season|s)\s*0*(\d{1,2})""", RegexOption.IGNORE_CASE).find(name.trim())
        return match?.groupValues?.getOrNull(1)?.toIntOrNull()
    }

    private val vietnameseFold = mapOf(
        'á' to 'a', 'à' to 'a', 'ả' to 'a', 'ã' to 'a', 'ạ' to 'a',
        'ă' to 'a', 'ắ' to 'a', 'ằ' to 'a', 'ẳ' to 'a', 'ẵ' to 'a', 'ặ' to 'a',
        'â' to 'a', 'ấ' to 'a', 'ầ' to 'a', 'ẩ' to 'a', 'ẫ' to 'a', 'ậ' to 'a',
        'đ' to 'd',
        'é' to 'e', 'è' to 'e', 'ẻ' to 'e', 'ẽ' to 'e', 'ẹ' to 'e',
        'ê' to 'e', 'ế' to 'e', 'ề' to 'e', 'ể' to 'e', 'ễ' to 'e', 'ệ' to 'e',
        'í' to 'i', 'ì' to 'i', 'ỉ' to 'i', 'ĩ' to 'i', 'ị' to 'i',
        'ó' to 'o', 'ò' to 'o', 'ỏ' to 'o', 'õ' to 'o', 'ọ' to 'o',
        'ô' to 'o', 'ố' to 'o', 'ồ' to 'o', 'ổ' to 'o', 'ỗ' to 'o', 'ộ' to 'o',
        'ơ' to 'o', 'ớ' to 'o', 'ờ' to 'o', 'ở' to 'o', 'ỡ' to 'o', 'ợ' to 'o',
        'ú' to 'u', 'ù' to 'u', 'ủ' to 'u', 'ũ' to 'u', 'ụ' to 'u',
        'ư' to 'u', 'ứ' to 'u', 'ừ' to 'u', 'ử' to 'u', 'ữ' to 'u', 'ự' to 'u',
        'ý' to 'y', 'ỳ' to 'y', 'ỷ' to 'y', 'ỹ' to 'y', 'ỵ' to 'y',
    )

    /**
     * Comparison form of a title: lowercase, Vietnamese diacritics folded to ASCII,
     * punctuation stripped — so `Tây Du Ký` and `Tay Du Ky` compare equal.
     */
    fun normalizeTitle(title: String): String {
        val lowered = title.lowercase()
        val folded = buildString(lowered.length) {
            for (char in lowered) {
                when {
                    char in vietnameseFold -> append(vietnameseFold[char])
                    char.isLetterOrDigit() -> append(char)
                    char == ' ' -> append(' ')
                }
            }
        }
        return folded.replace(Regex("""\s+"""), " ").trim()
    }

    /** True when both names refer to the same title loosely enough for library matching. */
    fun titlesMatch(a: String, b: String): Boolean {
        if (a.isBlank() || b.isBlank()) return false
        val na = normalizeTitle(a)
        val nb = normalizeTitle(b)
        return na == nb
    }
}
