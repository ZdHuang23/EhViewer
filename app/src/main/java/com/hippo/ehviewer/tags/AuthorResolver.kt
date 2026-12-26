package com.hippo.ehviewer.tags

object AuthorResolver {
    data class ParsedTitle(val group: String?, val artist: String?)

    data class ResolvedAuthor(
        val authorKey: String,
        val artist: String?,
        val groupName: String?,
        val source: String,
    )

    fun interface TagLookup {
        fun findCanonical(prefix: String, candidate: String): String?
    }

    private val BRACKET_BLOCK = Regex("\\[([^\\[\\]]+)]")
    private val GROUP_ARTIST_PAREN = Regex("^(.+?)\\(([^()]+)\\)\\s*$")

    fun parseTitle(title: String?): ParsedTitle = parseAllBrackets(title).firstOrNull() ?: ParsedTitle(null, null)

    fun parseAllBrackets(title: String?): List<ParsedTitle> {
        if (title.isNullOrBlank()) return emptyList()
        return BRACKET_BLOCK.findAll(title).mapNotNull { match ->
            val bracket = match.groupValues[1].trim()
            if (bracket.isEmpty()) return@mapNotNull null
            val groupArtist = GROUP_ARTIST_PAREN.find(bracket)
            if (groupArtist != null) {
                val group = groupArtist.groupValues[1].trim().takeIf { it.isNotEmpty() }
                val artist = groupArtist.groupValues[2].trim().takeIf { it.isNotEmpty() }
                if (group == null && artist == null) null else ParsedTitle(group, artist)
            } else {
                ParsedTitle(null, bracket)
            }
        }.toList()
    }

    fun resolve(
        artistTags: List<String>,
        groupTags: List<String>,
        title: String?,
        titleJpn: String?,
        lookup: TagLookup = TagLookup { _, _ -> null },
        blacklist: Set<String> = emptySet(),
    ): ResolvedAuthor {
        val rawTagArtist = artistTags.firstOrNull { it.isNotBlank() }?.trim()
        val rawTagGroup = groupTags.firstOrNull { it.isNotBlank() }?.trim()
        if (rawTagArtist != null) {
            val key = rawTagArtist.lowercase()
            val displayArtist = findCasedMatch(key, title, titleJpn) ?: rawTagArtist
            return ResolvedAuthor(key, displayArtist, rawTagGroup, "tag")
        }
        if (rawTagGroup != null) {
            val groupKey = rawTagGroup.lowercase()
            val titleArtist = resolveFromBrackets(title, lookup, artistOnly = true, blacklist = blacklist, allowUnmatchedFallback = false)
                ?: resolveFromBrackets(titleJpn, lookup, artistOnly = true, blacklist = blacklist, allowUnmatchedFallback = false)
            if (titleArtist != null) {
                return ResolvedAuthor(titleArtist.authorKey, titleArtist.artist, rawTagGroup, "tag")
            }
            val displayGroup = findCasedMatch(groupKey, title, titleJpn) ?: rawTagGroup
            return ResolvedAuthor(groupKey, null, displayGroup, "tag")
        }

        return resolveFromBrackets(title, lookup, artistOnly = false, blacklist = blacklist, allowUnmatchedFallback = false)
            ?: resolveFromBrackets(titleJpn, lookup, artistOnly = false, blacklist = blacklist, allowUnmatchedFallback = false)
            ?: resolveFromBrackets(title, lookup, artistOnly = false, blacklist = blacklist, allowUnmatchedFallback = true)
            ?: resolveFromBrackets(titleJpn, lookup, artistOnly = false, blacklist = blacklist, allowUnmatchedFallback = true)
            ?: ResolvedAuthor("", null, null, "none")
    }

    private fun isBlacklisted(candidate: String?, blacklist: Set<String>): Boolean {
        if (candidate.isNullOrBlank() || blacklist.isEmpty()) return false
        return candidate.trim().replace(" ", "").lowercase() in blacklist
    }

    private fun resolveFromBrackets(
        title: String?,
        lookup: TagLookup,
        artistOnly: Boolean,
        blacklist: Set<String>,
        allowUnmatchedFallback: Boolean,
    ): ResolvedAuthor? {
        var firstGroupFallback: ResolvedAuthor? = null
        var firstUnmatchedFallback: ResolvedAuthor? = null
        for (parsed in parseAllBrackets(title)) {
            if (parsed.group != null && parsed.artist != null) {
                if (isBlacklisted("${parsed.group}(${parsed.artist})", blacklist)) continue
                val artistBlacklisted = isBlacklisted(parsed.artist, blacklist)
                val groupBlacklisted = isBlacklisted(parsed.group, blacklist)
                if (!artistBlacklisted) {
                    val canonicalArtist = lookup.findCanonical("a", parsed.artist)
                    if (canonicalArtist != null) {
                        val canonicalGroup = if (!groupBlacklisted) lookup.findCanonical("g", parsed.group) else null
                        val groupDisplay = if (!groupBlacklisted) canonicalGroup ?: parsed.group else null
                        return ResolvedAuthor(canonicalArtist, parsed.artist, groupDisplay, "title")
                    }
                    if (allowUnmatchedFallback && firstUnmatchedFallback == null) {
                        val groupDisplay = if (!groupBlacklisted) parsed.group else null
                        firstUnmatchedFallback = ResolvedAuthor(parsed.artist.lowercase(), parsed.artist, groupDisplay, "title")
                    }
                }
                if (!artistOnly && !groupBlacklisted && firstGroupFallback == null) {
                    val canonicalGroup = lookup.findCanonical("g", parsed.group)
                    if (canonicalGroup != null) {
                        firstGroupFallback = ResolvedAuthor(canonicalGroup, null, parsed.group, "title")
                    } else if (allowUnmatchedFallback && artistBlacklisted && firstUnmatchedFallback == null) {
                        firstUnmatchedFallback = ResolvedAuthor(parsed.group.lowercase(), null, parsed.group, "title")
                    }
                }
            } else if (!parsed.artist.isNullOrBlank()) {
                if (isBlacklisted(parsed.artist, blacklist)) continue
                val canonicalArtist = lookup.findCanonical("a", parsed.artist)
                if (canonicalArtist != null) {
                    return ResolvedAuthor(canonicalArtist, parsed.artist, null, "title")
                }
                if (!artistOnly && firstGroupFallback == null) {
                    val canonicalGroup = lookup.findCanonical("g", parsed.artist)
                    if (canonicalGroup != null) {
                        firstGroupFallback = ResolvedAuthor(canonicalGroup, null, parsed.artist, "title")
                    }
                }
                if (allowUnmatchedFallback && firstUnmatchedFallback == null) {
                    firstUnmatchedFallback = ResolvedAuthor(parsed.artist.lowercase(), parsed.artist, null, "title")
                }
            }
        }
        return firstGroupFallback ?: if (allowUnmatchedFallback) firstUnmatchedFallback else null
    }

    private fun findCasedMatch(key: String, title: String?, titleJpn: String?): String? {
        val normKey = key.replace(" ", "").lowercase()
        for (t in listOf(title, titleJpn)) {
            for (parsed in parseAllBrackets(t)) {
                val a = parsed.artist
                if (a != null && a.replace(" ", "").equals(normKey, ignoreCase = true)) {
                    return a
                }
                val g = parsed.group
                if (g != null && g.replace(" ", "").equals(normKey, ignoreCase = true)) {
                    return g
                }
            }
        }
        return null
    }
}
