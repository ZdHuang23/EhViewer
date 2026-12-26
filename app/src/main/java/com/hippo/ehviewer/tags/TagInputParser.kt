package com.hippo.ehviewer.tags

import com.hippo.ehviewer.client.EhTagDatabase
import java.util.Locale

object TagInputParser {
    private val SEARCH_PREFIXES = listOf("f", "m", "x", "o", "p", "c", "g", "a", "l", "cos", "loc", "r")

    private val appDbLookup: (String, String) -> String? = { prefix, name ->
        if (EhTagDatabase.isInitialized()) EhTagDatabase.findCanonicalTag(prefix, name) else null
    }

    fun canonicalKey(namespace: String, name: String): String = "${TagQuery.canonicalNamespace(namespace)}:${name.trim().lowercase(Locale.US)}"

    fun parseSingle(
        rawText: String,
        lookup: ((String, String) -> String?)? = null,
    ): Pair<String, String>? {
        val cleaned = rawText.trim()
            .removePrefix("-")
            .removePrefix("~")
            .replace("\"", "")
            .removeSuffix("$")
            .trim()
        if (cleaned.isEmpty()) return null
        val colonIdx = cleaned.indexOf(':')
        if (colonIdx > 0) {
            val prefix = cleaned.substring(0, colonIdx).trim()
            val name = cleaned.substring(colonIdx + 1).trim().lowercase(Locale.US)
            if (name.isEmpty()) return null
            return TagQuery.canonicalNamespace(prefix) to name
        }
        if (lookup != null) {
            for (prefix in SEARCH_PREFIXES) {
                val canonical = lookup(prefix, cleaned)
                if (canonical != null) {
                    return TagQuery.canonicalNamespace(prefix) to canonical.lowercase(Locale.US)
                }
            }
        }
        return "misc" to cleaned.lowercase(Locale.US)
    }

    fun parseMultiple(
        rawText: String,
        lookup: ((String, String) -> String?)? = null,
    ): List<Pair<String, String>> = rawText.split('\n', ',', '，')
        .mapNotNull { parseSingle(it, lookup) }
        .distinctBy { canonicalKey(it.first, it.second) }

    fun parseWithAppDb(rawText: String): Pair<String, String>? = parseSingle(rawText, appDbLookup)

    fun parseMultipleWithAppDb(rawText: String): List<Pair<String, String>> = parseMultiple(rawText, appDbLookup)
}
