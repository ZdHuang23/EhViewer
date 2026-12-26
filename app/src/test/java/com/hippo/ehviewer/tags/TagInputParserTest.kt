package com.hippo.ehviewer.tags

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TagInputParserTest {
    @Test
    fun parseSingleHandlesNamespaceAliasesAndDecorators() {
        assertEquals("artist" to "foo", TagInputParser.parseSingle("a:Foo"))
        assertEquals("female" to "big breasts", TagInputParser.parseSingle("f:\"big breasts$\""))
        assertEquals("group" to "my circle", TagInputParser.parseSingle("-circle:My Circle"))
        assertNull(TagInputParser.parseSingle("   "))
        assertNull(TagInputParser.parseSingle("artist:   "))
    }

    @Test
    fun parseSingleUsesLookupWhenNamespaceOmitted() {
        val lookup: (String, String) -> String? = { prefix, name ->
            if (prefix == "f" && name == "黑丝") "stockings" else null
        }
        assertEquals("female" to "stockings", TagInputParser.parseSingle("黑丝", lookup))
    }

    @Test
    fun parseSingleFallsBackToMiscForCustomTag() {
        assertEquals("misc" to "自定义冷门标签", TagInputParser.parseSingle("自定义冷门标签"))
    }

    @Test
    fun parseMultipleSplitsAndDeduplicates() {
        val result = TagInputParser.parseMultiple("a:foo, artist:FOO，自定义\nfemale:stockings")
        assertEquals(
            listOf(
                "artist" to "foo",
                "misc" to "自定义",
                "female" to "stockings",
            ),
            result,
        )
    }
}
