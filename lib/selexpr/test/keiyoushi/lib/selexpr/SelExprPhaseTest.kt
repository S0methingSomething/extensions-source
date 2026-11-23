package keiyoushi.lib.selexpr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class SelExprPhaseTest {

    private val variables = setOf(
        "group",
        "slug",
        "title",
        "partial",
        "pages",
        "size",
        "number",
        "official",
        "likes",
        "width",
    )

    private fun score(source: String, bindings: Map<String, Any?>): Double = SelExpr.compile(source, variables).score(bindings)

    @Test
    fun `block and line comments are inert`() {
        val rules = SelExpr.compile("/* ordinary note */ group == 'Asura' // trailing note", variables)
        assertEquals(1.0, rules.score(mapOf("group" to "Asura")), 1e-9)
    }

    @Test
    fun `deprecated hide comment is rejected instead of changing behavior`() {
        val error = assertThrows(Exception::class.java) {
            SelExpr.compile("/* hide */ partial", variables)
        }
        assertTrue(error.message!!.contains("hide:"))
    }

    @Test
    fun `legacy hide text inside a string is not a comment`() {
        val rules = SelExpr.compile("group == '/* hide */'", variables)
        assertEquals(1.0, rules.score(mapOf("group" to "/* hide */")), 1e-9)
    }

    @Test
    fun `explicit directives provide hide score tier and veto rules`() {
        val rules = SelExpr.compile(
            """
                hide: partial
                score: pages / 10
                tier(5): group == 'Official'
                veto(20): source == 'Bad'
            """.trimIndent(),
            variables + "source",
        )

        assertEquals(15.0, rules.score(mapOf("partial" to false, "pages" to 100, "group" to "Official", "source" to "Good")), 1e-9)
        assertEquals(-10.0, rules.score(mapOf("partial" to false, "pages" to 100, "group" to "Other", "source" to "Bad")), 1e-9)
        assertTrue(rules.hides(mapOf("partial" to true)))
        assertFalse(rules.hides(mapOf("partial" to false)))
    }

    @Test
    fun `numeric expressions require the score directive`() {
        val error = assertThrows(Exception::class.java) {
            SelExpr.compile("pages / 10", variables)
        }
        assertTrue(error.message!!.contains("score:"))
    }

    @Test
    fun `boolean expressions reject numeric literals in boolean positions`() {
        val error = assertThrows(Exception::class.java) {
            SelExpr.compile("hide: 10", variables)
        }
        assertTrue(error.message!!.contains("Boolean"))
    }

    @Test
    fun `let bindings are lexical checked and evaluated once`() {
        val reads = mutableMapOf<String, Int>()
        val values = mapOf<String, Any?>("pages" to 4.0, "number" to 9.0)
        val bindings = object : AbstractMap<String, Any?>() {
            override val entries: Set<Map.Entry<String, Any?>> get() = values.entries

            override fun containsKey(key: String): Boolean = values.containsKey(key)

            override fun get(key: String): Any? {
                reads[key] = reads.getOrDefault(key, 0) + 1
                return values[key]
            }
        }
        val rules = SelExpr.compile(
            """
                let threshold = pages * 2
                1: number > threshold
                2: number > threshold
            """.trimIndent(),
            variables,
        )

        assertEquals(3.0, rules.score(bindings), 1e-9)
        assertEquals(1, reads["pages"])
    }

    @Test
    fun `let bindings reject forward references duplicates and built-in shadowing`() {
        val forward = assertThrows(Exception::class.java) {
            SelExpr.compile("let first = second\n1: first", variables)
        }
        assertTrue(forward.message!!.contains("second"))

        val duplicate = assertThrows(Exception::class.java) {
            SelExpr.compile("let first = pages\nlet first = number\n1: first", variables)
        }
        assertTrue(duplicate.message!!.contains("already"))

        val builtin = assertThrows(Exception::class.java) {
            SelExpr.compile("let clamp = pages\n1: clamp", variables)
        }
        assertTrue(builtin.message!!.contains("built-in"))
    }

    @Test
    fun `structural common subexpressions are evaluated once`() {
        val reads = mutableMapOf<String, Int>()
        val values = mapOf<String, Any?>("pages" to 4.0, "number" to 9.0)
        val bindings = object : AbstractMap<String, Any?>() {
            override val entries: Set<Map.Entry<String, Any?>> get() = values.entries

            override fun containsKey(key: String): Boolean = values.containsKey(key)

            override fun get(key: String): Any? {
                reads[key] = reads.getOrDefault(key, 0) + 1
                return values[key]
            }
        }
        val rules = SelExpr.compile("(pages + number) > 5 and (pages + number) < 20", variables)

        assertEquals(1.0, rules.score(bindings), 1e-9)
        assertEquals(1, reads["pages"])
        assertEquals(1, reads["number"])
    }

    @Test
    fun `null safe numeric builtins handle nulls and extremes`() {
        val rules = SelExpr.compile(
            "score: clamp(pages, 10, 100) + exp(size) + ln(width) + sigmoid(pages, 50, 1)",
            variables,
        )
        assertEquals(0.0, rules.score(mapOf("pages" to null, "size" to null, "width" to null)), 1e-9)

        val sigmoid = SelExpr.compile("score: sigmoid(pages, 0, 1)", variables)
        val low = sigmoid.score(mapOf("pages" to -1_000_000.0))
        val high = sigmoid.score(mapOf("pages" to 1_000_000.0))
        assertTrue(low.isFinite() && high.isFinite())
        assertTrue(low < high)
    }

    @Test
    fun `coalesce uses the first non null value`() {
        val rules = SelExpr.compile("score: coalesce(pages, size, number)", variables)
        assertEquals(2.0, rules.score(mapOf("pages" to null, "size" to 2.0, "number" to 3.0)), 1e-9)
    }

    @Test
    fun `norm uses root locale strips accents and normalizes separators`() {
        val separatorRules = SelExpr.compile("norm(group) == 'k manga'", variables)
        val accentRules = SelExpr.compile("norm(group) == 'ka manga'", variables)
        assertEquals(1.0, separatorRules.score(mapOf("group" to "K-Manga")), 1e-9)
        assertEquals(1.0, accentRules.score(mapOf("group" to "KÀ Manga")), 1e-9)

        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            assertEquals(1.0, separatorRules.score(mapOf("group" to "K-Manga")), 1e-9)
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test
    fun `hasWord respects separators and word boundaries`() {
        val rules = SelExpr.compile("hasWord(group, 'k manga', 'k-manga')", variables)
        assertEquals(1.0, rules.score(mapOf("group" to "K-Manga")), 1e-9)
        assertEquals(0.0, rules.score(mapOf("group" to "Dark Manga")), 1e-9)
    }

    @Test
    fun `includes supports null safe list and string membership`() {
        val list = SelExpr.compile("includes(genres, 'romance fantasy')", variables + "genres")
        assertEquals(1.0, list.score(mapOf("genres" to listOf("Romance Fantasy"))), 1e-9)
        assertEquals(0.0, list.score(mapOf("genres" to null)), 1e-9)

        val string = SelExpr.compile("includes(group, 'asura')", variables)
        assertEquals(1.0, string.score(mapOf("group" to "ASURA Scans")), 1e-9)
        assertEquals(0.0, string.score(mapOf("group" to null)), 1e-9)
    }

    @Test
    fun `frames are reusable without binding maps`() {
        val rules = SelExpr.compile("score: pages + number", variables)
        val frame = rules.newFrame()

        frame.set("pages", 2.0)
        frame.set("number", 3.0)
        assertEquals(5.0, rules.score(frame), 1e-9)

        frame.clear()
        frame.set("pages", 4.0)
        frame.set("number", 6.0)
        assertEquals(10.0, rules.score(frame), 1e-9)
    }

    @Test
    fun `specialization folds series branches once per manga`() {
        val rules = SelExpr.compile("score: title == 'A' ? pages : title == 'B' ? number : 0", variables)
        val specialized = rules.specialize(mapOf("title" to "A"))

        assertFalse("title" in specialized.variables)
        assertEquals(7.0, specialized.score(mapOf("pages" to 7.0)), 1e-9)
    }

    @Test
    fun `rules report score and hide dependencies`() {
        val rules = SelExpr.compile(
            "hide: likes < 10\nscore: likes + pages",
            variables,
        )

        assertTrue(rules.scoreDependsOn("likes"))
        assertTrue(rules.hideDependsOn("likes"))
        assertFalse(rules.scoreDependsOn("width"))
        assertFalse(rules.hideDependsOn("width"))
    }

    @Test
    fun `null and known widths select the expected ternary branches`() {
        val rules = SelExpr.compile(
            "score: (width == null ? 5 : 100) + (width == null ? 0 : 7)",
            variables,
        )

        val nullWidth = rules.newFrame().apply { set("width", null) }
        assertEquals(5.0, rules.score(nullWidth), 1e-9)

        val knownWidth = rules.newFrame().apply { set("width", 1200.0) }
        assertEquals(107.0, rules.score(knownWidth), 1e-9)
    }

    @Test
    fun `literal matcher returns stable bit masks`() {
        val matcher = AhoCorasickMatcher(listOf("asura", "official"))
        val mask = matcher.match("ASURA Scans")
        assertEquals(1L, mask)
        assertNotEquals(mask, matcher.match("Official"))
        assertEquals(2L, matcher.match("Official"))
    }

    @Test
    fun `literal needles share one matcher per field`() {
        val rules = SelExpr.compile(
            "includes(group, 'asura') or includes(group, 'official') or includes(slug, 'mangaplus')",
            variables,
        )

        assertEquals(2, rules.program.matcherCount)
        assertEquals(1.0, rules.score(mapOf("group" to "ASURA Scans", "slug" to null)), 1e-9)
    }

    @Test
    fun `pure clauses evaluate comparisons before literal matching`() {
        val rules = SelExpr.compile(
            "includes(group, 'asura') or source == 'official'",
            variables + "source",
        )
        val expression = rules.program.scoreRules.single().expression as BinaryNode

        assertTrue(expression.left is BinaryNode)
        assertEquals("==", (expression.left as BinaryNode).operator)
        assertTrue(expression.right is CallNode)
    }
}
