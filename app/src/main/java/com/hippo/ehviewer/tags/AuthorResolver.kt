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

    private val LEADING_PAREN_PREFIX = Regex("^(?:\\([^()]*\\)\\s*)+")
    private val FIRST_BRACKET = Regex("^\\[([^\\[\\]]+)]")
    private val GROUP_ARTIST_PAREN = Regex("^(.+?)\\(([^()]+)\\)\\s*$")

    fun parseTitle(title: String?): ParsedTitle {
        if (title.isNullOrBlank()) return ParsedTitle(null, null)
        val trimmed = title.trim().replaceFirst(LEADING_PAREN_PREFIX, "").trimStart()
        val bracket = FIRST_BRACKET.find(trimmed)?.groupValues?.get(1)?.trim() ?: return ParsedTitle(null, null)
        if (bracket.isEmpty()) return ParsedTitle(null, null)
        val groupArtist = GROUP_ARTIST_PAREN.find(bracket)
        return if (groupArtist != null) {
            val group = groupArtist.groupValues[1].trim().takeIf { it.isNotEmpty() }
            val artist = groupArtist.groupValues[2].trim().takeIf { it.isNotEmpty() }
            ParsedTitle(group, artist)
        } else {
            ParsedTitle(null, bracket)
        }
    }

    fun resolve(
        artistTags: List<String>,
        groupTags: List<String>,
        title: String?,
        titleJpn: String?,
        lookup: TagLookup = TagLookup { _, _ -> null },
    ): ResolvedAuthor {
        val tagArtist = artistTags.firstOrNull { it.isNotBlank() }?.trim()?.lowercase()
        val tagGroup = groupTags.firstOrNull { it.isNotBlank() }?.trim()?.lowercase()
        if (tagArtist != null) {
            val key = tagArtist
            return ResolvedAuthor(key, tagArtist, tagGroup, "tag")
        }
        if (tagGroup != null) {
            val fromTitle = parseFirstTitle(title, titleJpn)
            val titleArtist = if (fromTitle.group != null && fromTitle.artist != null) {
                lookup.findCanonical("a", fromTitle.artist) ?: fromTitle.artist.lowercase()
            } else {
                null
            }
            return ResolvedAuthor(titleArtist ?: tagGroup, titleArtist, tagGroup, "tag")
        }

        val parsed = parseFirstTitle(title, titleJpn)
        if (parsed.group != null && parsed.artist != null) {
            val artist = lookup.findCanonical("a", parsed.artist) ?: parsed.artist.lowercase()
            val group = lookup.findCanonical("g", parsed.group) ?: parsed.group.lowercase()
            return ResolvedAuthor(artist, artist, group, "title")
        }
        val single = parsed.artist
        if (!single.isNullOrBlank()) {
            val artistMatch = lookup.findCanonical("a", single)
            if (artistMatch != null) {
                return ResolvedAuthor(artistMatch, artistMatch, null, "title")
            }
            val groupMatch = lookup.findCanonical("g", single)
            if (groupMatch != null) {
                return ResolvedAuthor(groupMatch, null, groupMatch, "title")
            }
            val normalized = single.lowercase()
            return ResolvedAuthor(normalized, normalized, null, "title")
        }
        return ResolvedAuthor("", null, null, "none")
    }

    private fun parseFirstTitle(title: String?, titleJpn: String?): ParsedTitle {
        val primary = parseTitle(title)
        if (primary.group != null || primary.artist != null) return primary
        return parseTitle(titleJpn)
    }
}
