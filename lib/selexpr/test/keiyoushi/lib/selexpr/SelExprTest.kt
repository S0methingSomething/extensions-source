package keiyoushi.lib.selexpr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.exp
import kotlin.math.ln
import java.util.Locale

class SelExprTest {

    private val vars = setOf(
        "group",
        "title",
        "genres",
        "partial",
        "pages",
        "size",
        "number",
        "official",
        "mangadex",
        "year",
        "slug",
    )

    private fun score(source: String, bindings: Map<String, Any?>): Double = SelExpr.compile(source, vars).score(bindings)

    @Test
    fun `simple scoring with default score`() {
        val rules = SelExpr.compile("includes(group, 'Asura')", vars)
        assertEquals(1.0, rules.score(mapOf("group" to "Asura Scans")), 1e-9)
        assertEquals(0.0, rules.score(mapOf("group" to "Mangadex")), 1e-9)
    }

    @Test
    fun `negative score as hard exclude`() {
        val rules = SelExpr.compile("-10000: partial", vars)
        assertEquals(-10_000.0, rules.score(mapOf("partial" to true)), 1e-9)
        // false binding is falsy
        assertEquals(0.0, rules.score(mapOf("partial" to false)), 1e-9)
    }

    @Test
    fun `null literal compares against missing values`() {
        val rules = SelExpr.compile("pages != null and (size == null or size < 3)", vars)
        assertEquals(1.0, rules.score(mapOf("pages" to 2, "size" to null)), 1e-9)
        assertEquals(0.0, rules.score(mapOf("pages" to null, "size" to 5.0)), 1e-9)
        assertEquals(0.0, rules.score(mapOf("pages" to 30, "size" to 12.0)), 1e-9)
    }

    @Test
    fun `weighted sum of multiple rules`() {
        val source = """
            /* fan-TL */ 500: includes(group, 'Princess Alliance', 'Bored Corona Kids')
            /* official */ 10: official
            -10000: partial
        """.trimIndent()
        val rules = SelExpr.compile(source, vars)
        assertEquals(
            510.0,
            rules.score(
                mapOf("group" to "Princess Alliance", "official" to true, "partial" to false),
            ),
            1e-9,
        )
        // a partial upload from the fan-TL group: 500 + 10 - 10000
        assertEquals(-9490.0, rules.score(mapOf("group" to "Princess Alliance", "official" to true, "partial" to true)), 1e-9)
        assertEquals(10.0, rules.score(mapOf("group" to "Some Other Group", "official" to true, "partial" to false)), 1e-9)
    }

    @Test
    fun `addition evaluates each operand once`() {
        val reads = mutableMapOf<String, Int>()
        val values = mapOf<String, Any?>("pages" to 1.0, "number" to 2.0, "year" to 3.0, "official" to 4.0)
        val bindings = object : AbstractMap<String, Any?>() {
            override val entries: Set<Map.Entry<String, Any?>> get() = values.entries

            override fun containsKey(key: String): Boolean = values.containsKey(key)

            override fun get(key: String): Any? {
                reads[key] = reads.getOrDefault(key, 0) + 1
                return values[key]
            }
        }

        val rules = SelExpr.compile("score: pages + number + year + official", vars)
        assertEquals(10.0, rules.score(bindings), 1e-9)
        assertEquals(mapOf("pages" to 1, "number" to 1, "year" to 1, "official" to 1), reads)
    }

    @Test
    fun `ternary and arithmetic`() {
        val source = "score: official ? 100 : number > 100 ? 50 : 10"
        val rules = SelExpr.compile(source, vars)
        assertEquals(100.0, rules.score(mapOf("official" to true, "number" to 1)), 1e-9)
        assertEquals(50.0, rules.score(mapOf("official" to false, "number" to 150)), 1e-9)
        assertEquals(10.0, rules.score(mapOf("official" to false, "number" to 5)), 1e-9)
    }

    @Test
    fun `ternary chained comparison as score`() {
        val source = "score: not partial ? pages / 100 : -10000"
        val rules = SelExpr.compile(source, vars)
        assertEquals(2.0, rules.score(mapOf("partial" to false, "pages" to 200)), 1e-9)
        assertEquals(-10_000.0, rules.score(mapOf("partial" to true, "pages" to 200)), 1e-9)
    }

    @Test
    fun `ternary and arithmetic expressions as scores`() {
        val source = "score: (pages / 100) * 5"
        val rules = SelExpr.compile(source, vars)
        // a number result contributes itself, not the SCORE: prefix
        assertEquals(10.0, rules.score(mapOf("pages" to 200)), 1e-9)
        assertEquals(0.0, rules.score(mapOf("pages" to 0)), 1e-9)
    }

    @Test
    fun `in operator with list binding and substring`() {
        val rules = SelExpr.compile("'Romance Fantasy' in genres", vars)
        assertEquals(1.0, rules.score(mapOf("genres" to listOf("Romance Fantasy", "Drama"))), 1e-9)
        assertEquals(0.0, rules.score(mapOf("genres" to listOf("Action"))), 1e-9)

        // `in` on strings is a case-insensitive substring check
        val substring = SelExpr.compile("'Fan' in title", vars)
        assertEquals(1.0, substring.score(mapOf("title" to "A Fansubber's Dream")), 1e-9)
        assertEquals(0.0, substring.score(mapOf("title" to "Official Copy")), 1e-9)
    }

    @Test
    fun `in operator with array literal`() {
        val rules = SelExpr.compile("group in ['Asura', 'Mangadex']", vars)
        assertEquals(1.0, rules.score(mapOf("group" to "Asura")), 1e-9)
        assertEquals(0.0, rules.score(mapOf("group" to "Flame")), 1e-9)
    }

    @Test
    fun `string comparison and concatenation`() {
        val concat = SelExpr.compile("group == 'asura' + ' scans'", vars)
        assertEquals(1.0, concat.score(mapOf("group" to "asura scans")), 1e-9)

        val ne = SelExpr.compile("group != 'official'", vars)
        assertEquals(1.0, ne.score(mapOf("group" to "fan")), 1e-9)
        assertEquals(0.0, ne.score(mapOf("group" to "official")), 1e-9)
    }

    @Test
    fun `case-insensitive includes with multiple needles`() {
        val rules = SelExpr.compile("includes(group, 'princess alliance', 'Bored Corona Kids')", vars)
        assertEquals(1.0, rules.score(mapOf("group" to "PRINCESS ALLIANCE")), 1e-9)
        assertEquals(1.0, rules.score(mapOf("group" to "the bored corona kids")), 1e-9)
        assertEquals(0.0, rules.score(mapOf("group" to "someone else")), 1e-9)
    }

    @Test
    fun `string matching uses the root locale`() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            val rules = SelExpr.compile("includes(group, 'i')", vars)
            assertEquals(1.0, rules.score(mapOf("group" to "I")), 1e-9)
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test
    fun `membership with null containers is false`() {
        val nullContainer = SelExpr.compile("group in null", vars)
        assertEquals(0.0, nullContainer.score(mapOf("group" to "Asura")), 1e-9)

        val nullItem = SelExpr.compile("null in ['Asura']", vars)
        assertEquals(0.0, nullItem.score(emptyMap()), 1e-9)
    }

    @Test
    fun `membership of strings is case insensitive`() {
        val rules = SelExpr.compile("group in ['Official']", vars)
        assertEquals(1.0, rules.score(mapOf("group" to "OFFICIAL")), 1e-9)
    }

    @Test
    fun `null coalescing is lazy and treats nan as missing`() {
        val rules = SelExpr.compile("score: pages ?? number", vars)
        assertEquals(7.0, rules.score(mapOf("pages" to null, "number" to 7.0)), 1e-9)
        assertEquals(7.0, rules.score(mapOf("pages" to Double.NaN, "number" to 7.0)), 1e-9)
        assertEquals(3.0, rules.score(mapOf("pages" to 3.0)), 1e-9)
    }

    @Test
    fun `matches regex with flags`() {
        val rules = SelExpr.compile("matches(group, '/(princess|corona)/i')", vars)
        assertEquals(1.0, rules.score(mapOf("group" to "Princess Alliance")), 1e-9)
        assertEquals(0.0, rules.score(mapOf("group" to "Other Group")), 1e-9)
    }

    @Test
    fun `min max abs arithmetic`() {
        val rules = SelExpr.compile("min(pages, 100) + max(number - 50, 0) + abs(0 - 5) == 105", vars)
        // pages=80: 80 + max(0,0)=0 + 5 = 85
        assertEquals(0.0, rules.score(mapOf("pages" to 80, "number" to 50)), 1e-9)
        val trueRules = SelExpr.compile("min(pages, 100) + abs(0 - 5) == 85", vars)
        assertEquals(1.0, trueRules.score(mapOf("pages" to 80)), 1e-9)
    }

    @Test
    fun `not and or keywords`() {
        val rules = SelExpr.compile("not official and (mangadex or includes(group, 'asura'))", vars)
        val base = mapOf("official" to false, "mangadex" to false, "group" to "")
        assertEquals(1.0, rules.score(base + mapOf("mangadex" to true)), 1e-9)
        assertEquals(1.0, rules.score(base + mapOf("group" to "asura scans")), 1e-9)
        assertEquals(0.0, rules.score(base + mapOf("official" to true, "mangadex" to true)), 1e-9)
        assertEquals(0.0, rules.score(base), 1e-9)
    }

    @Test
    fun `comment-only lines and comments are skipped`() {
        val source = """
            // just a comment
            /* leading comment */ group == 'asura'
            /* named */ -5: partial
        """.trimIndent()
        val rules = SelExpr.compile(source, vars)
        val variables = rules.variables
        assertEquals(setOf("group", "partial"), variables)
        assertEquals(-5.0 + 1.0, rules.score(mapOf("group" to "asura", "partial" to true)), 1e-9)
    }

    @Test
    fun `variables set for lazy fetch decisions`() {
        val rules = SelExpr.compile("official or number > 1", vars)
        assertEquals(setOf("official", "number"), rules.variables)
    }

    @Test
    fun `unknown variable is a compile error`() {
        val error = assertThrows(Exception::class.java) {
            SelExpr.compile("groupp == 'x'", vars)
        }
        assertTrue(error.message!!.contains("Unknown variable 'groupp'"))
        assertTrue(error.message!!.contains("line 1"))
    }

    @Test
    fun `unknown function is a compile error`() {
        val error = assertThrows(Exception::class.java) {
            SelExpr.compile("fancy(group)", vars)
        }
        assertTrue(error.message!!.contains("Unknown function 'fancy'"))
    }

    @Test
    fun `syntax errors are compile errors with line numbers`() {
        val source = """
            group == 'a'
            group ==
        """.trimIndent()
        val error = assertThrows(Exception::class.java) {
            SelExpr.compile(source, vars)
        }
        assertTrue(error.message!!.contains("line 2"))
    }

    @Test
    fun `missing binding throws at runtime with rule name`() {
        val source = "pages > 10"
        val rules = SelExpr.compile(source, vars)
        val error = assertThrows(Exception::class.java) {
            rules.score(mapOf("group" to "x"))
        }
        assertTrue(error.message!!.contains("pages"))
    }

    @Test
    fun `invalid regex fails at compile time`() {
        val error = assertThrows(Exception::class.java) {
            SelExpr.compile("matches(group, '/(unclosed/')", vars)
        }
        assertTrue(error.message!!.contains("Invalid regex"))
    }

    @Test
    fun `invalid regex flags fail at compile time`() {
        val error = assertThrows(Exception::class.java) {
            SelExpr.compile("matches(group, '/x/q')", vars)
        }
        assertTrue(error.message!!.contains("Invalid regex flags"))
    }

    @Test
    fun `numeric literals with comparisons`() {
        val rules = SelExpr.compile("number >= 3.5 and number <= 10", vars)
        assertEquals(1.0, rules.score(mapOf("number" to 4.0)), 1e-9)
        assertEquals(0.0, rules.score(mapOf("number" to 3.0)), 1e-9)
    }

    @Test
    fun `division by zero yields zero`() {
        val rules = SelExpr.compile("10 / 0 == 0", vars)
        assertEquals(1.0, rules.score(emptyMap()), 1e-9)
    }

    @Test
    fun `null and empty values are falsy`() {
        val rules = SelExpr.compile("group", vars)
        assertEquals(0.0, rules.score(mapOf("group" to null)), 1e-9)
        assertEquals(0.0, rules.score(mapOf("group" to "")), 1e-9)
        val listRules = SelExpr.compile("genres", vars)
        assertEquals(0.0, listRules.score(mapOf("genres" to emptyList<String>())), 1e-9)
    }

    @Test
    fun `empty source throws`() {
        assertThrows(Exception::class.java) {
            SelExpr.compile("   \n// comment\n", vars)
        }
    }

    @Test
    fun `line comments ignored inside expressions`() {
        val rules = SelExpr.compile("group == 'asura' // trailing comment", vars)
        assertEquals(1.0, rules.score(mapOf("group" to "asura")), 1e-9)
    }

    @Test
    fun `unary minus and parenthesized expressions`() {
        val rules = SelExpr.compile("-(number - 10) > 0", vars)
        assertEquals(1.0, rules.score(mapOf("number" to 5.0)), 1e-9)
        assertEquals(0.0, rules.score(mapOf("number" to 15.0)), 1e-9)
    }

    @Test
    fun `number type coercion`() {
        // Int/Long/Float/Boolean from Kotlin call sites all coerce
        val rules = SelExpr.compile("pages == 200 and year > 2020 and official", vars)
        assertEquals(
            1.0,
            rules.score(mapOf("pages" to 200, "year" to 2022L, "official" to true)),
            1e-9,
        )
    }

    @Test
    fun `hide rules remove items without contributing score`() {
        val source = """
            hide: partial or group == 'Reuploads'
            3: official
        """.trimIndent()
        val rules = SelExpr.compile(source, vars)
        // the hide rule matches, but adds nothing to the score
        assertEquals(3.0, rules.score(mapOf("partial" to true, "official" to true)), 1e-9)
        assertEquals(3.0, rules.score(mapOf("partial" to false, "official" to true)), 1e-9)
        assertTrue(rules.hides(mapOf("partial" to true, "official" to true)))
        assertTrue(rules.hides(mapOf("partial" to false, "group" to "Reuploads")))
        assertFalse(rules.hides(mapOf("partial" to false, "group" to "Asura")))

        val error = assertThrows(Exception::class.java) {
            SelExpr.compile("/* HIDE */ partial", vars)
        }
        assertTrue(error.message!!.contains("hide:"))
    }

    @Test
    fun `hide rule variables still compile-checked and visible`() {
        val error = assertThrows(Exception::class.java) {
            SelExpr.compile("hide: baned", vars)
        }
        assertTrue(error.message!!.contains("Unknown variable 'baned'"))

        val rules = SelExpr.compile("hide: partial", vars)
        assertEquals(setOf("partial"), rules.variables)
    }

    @Test
    fun `rofan style example from user`() {
        val source = """
            /* Rofan specialists */ 900: 'Romance Fantasy' in genres and includes(group, 'Princess Alliance', 'Bored Corona Kids', 'GoddessCafe')
            /* defaults */ 10: official
            /* penalize partials */ -10000: partial
        """.trimIndent()
        val rules = SelExpr.compile(source, vars)
        assertEquals(
            910.0,
            rules.score(
                mapOf(
                    "genres" to listOf("Romance Fantasy"),
                    "group" to "GoddessCafe Scans",
                    "official" to true,
                    "partial" to false,
                ),
            ),
            1e-9,
        )
        assertEquals(
            -9090.0,
            rules.score(
                mapOf(
                    "genres" to listOf("Romance Fantasy"),
                    "group" to "GoddessCafe Scans",
                    "official" to true,
                    "partial" to true,
                ),
            ),
            1e-9,
        )
    }

    @Test
    fun `label rules match in declaration order and expose labels`() {
        val rules = SelExpr.compile(
            """
            label 'Official': official
            label 'Partial': partial
            label 'Big': pages >= 10
            score: 1
            """.trimIndent(),
            vars,
        )

        assertEquals(listOf("Official", "Partial", "Big"), rules.labels)

        val matched = rules.matchedLabels(
            mapOf(
                "official" to true,
                "partial" to true,
                "pages" to 12.0,
            ),
        )
        assertEquals(listOf("Official", "Partial", "Big"), matched)

        assertEquals(listOf("Official"), rules.matchedLabels(mapOf("official" to true, "partial" to false, "pages" to 5.0)))
        assertEquals(emptyList<String>(), rules.matchedLabels(mapOf("official" to false, "partial" to false, "pages" to 5.0)))
    }

    @Test
    fun `label variables participate in variables and specialize`() {
        val rules = SelExpr.compile(
            """
            label 'Slow group': includes(group, 'slow')
            hide: partial
            score: 1
            """.trimIndent(),
            vars,
        )
        assertTrue("group" in rules.variables)

        val specialized = rules.specialize(mapOf("group" to "Slow Scans"))
        assertEquals(listOf("Slow group"), specialized.labels)
        assertEquals(listOf("Slow group"), specialized.matchedLabels(mapOf("partial" to false)))
        assertEquals(emptyList<String>(), rules.specialize(mapOf("group" to "Other Scans")).matchedLabels(mapOf("partial" to false)))
    }

    @Test
    fun `label rules accept truthy values`() {
        val rules = SelExpr.compile(
            """
            label 'Has title': title
            score: 1
            """.trimIndent(),
            vars,
        )
        assertEquals(listOf("Has title"), rules.matchedLabels(mapOf("title" to "Some Title")))
        assertEquals(emptyList<String>(), rules.matchedLabels(mapOf("title" to "")))
    }

    @Test
    fun `label rule errors are descriptive`() {
        val missing = assertThrows(Exception::class.java) {
            SelExpr.compile("label: official", vars)
        }
        assertTrue(missing.message!!.contains("Expected a quoted label after 'label'"))

        val blank = assertThrows(Exception::class.java) {
            SelExpr.compile("label '': official", vars)
        }
        assertTrue(blank.message!!.contains("Label must not be blank"))

        val noColon = assertThrows(Exception::class.java) {
            SelExpr.compile("label 'Name' official", vars)
        }
        assertTrue(noColon.message!!.contains("Expected ':' after the label 'Name'"))

        val nonBoolean = assertThrows(Exception::class.java) {
            SelExpr.compile("label 'Name': pages + 1", vars)
        }
        assertTrue(nonBoolean.message!!.contains("Expected a Boolean expression"))

        val unknown = assertThrows(Exception::class.java) {
            SelExpr.compile("label 'Name': baned", vars)
        }
        assertTrue(unknown.message!!.contains("Unknown variable 'baned'"))
    }

    @Test
    fun `ordered comparisons are false when an operand is null or NaN`() {
        val rules = SelExpr.compile(
            "score: (x > 0 ? 1 : 0) + (0 > x ? 1 : 0)" +
                " + (x >= 0 ? 1 : 0) + (0 >= x ? 1 : 0)" +
                " + (x < 0 ? 1 : 0) + (0 < x ? 1 : 0)" +
                " + (x <= 0 ? 1 : 0) + (0 <= x ? 1 : 0)",
            setOf("x"),
        )

        assertEquals(0.0, rules.score(mapOf("x" to null)), 0.0)
        assertEquals(0.0, rules.score(mapOf("x" to Double.NaN)), 0.0)
        // Concrete operands keep ordering normally.
        assertEquals(4.0, rules.score(mapOf("x" to 5.0)), 0.0)
        assertEquals(4.0, rules.score(mapOf("x" to -5.0)), 0.0)
        assertEquals(4.0, rules.score(mapOf("x" to 0.0)), 0.0)
    }

    @Test
    fun `equality is unchanged for null and NaN operands`() {
        val rules = SelExpr.compile(
            "score: (x == null ? 1 : 0) + (x != null ? 1 : 0) + (x == 5 ? 1 : 0)",
            setOf("x"),
        )

        assertEquals(1.0, rules.score(mapOf("x" to null)), 0.0)
        assertEquals(2.0, rules.score(mapOf("x" to 5.0)), 0.0)
        assertEquals(1.0, rules.score(mapOf("x" to 7.0)), 0.0)
    }

    @Test
    fun `between bounds inclusively and rejects null NaN and inverted ranges`() {
        val rules = SelExpr.compile("score: between(x, low, high) ? 1 : 0", setOf("x", "low", "high"))

        assertEquals(1.0, rules.score(mapOf("x" to 5.0, "low" to 1.0, "high" to 10.0)), 0.0)
        assertEquals(1.0, rules.score(mapOf("x" to 1.0, "low" to 1.0, "high" to 10.0)), 0.0)
        assertEquals(1.0, rules.score(mapOf("x" to 10.0, "low" to 1.0, "high" to 10.0)), 0.0)
        assertEquals(0.0, rules.score(mapOf("x" to 0.99, "low" to 1.0, "high" to 10.0)), 0.0)
        assertEquals(0.0, rules.score(mapOf("x" to 10.01, "low" to 1.0, "high" to 10.0)), 0.0)
        assertEquals(0.0, rules.score(mapOf("x" to null, "low" to 1.0, "high" to 10.0)), 0.0)
        assertEquals(0.0, rules.score(mapOf("x" to Double.NaN, "low" to 1.0, "high" to 10.0)), 0.0)
        assertEquals(0.0, rules.score(mapOf("x" to 5.0, "low" to null, "high" to 10.0)), 0.0)
        assertEquals(0.0, rules.score(mapOf("x" to 5.0, "low" to 1.0, "high" to null)), 0.0)
        assertEquals(0.0, rules.score(mapOf("x" to 5.0, "low" to Double.NaN, "high" to 10.0)), 0.0)
        assertEquals(0.0, rules.score(mapOf("x" to 5.0, "low" to 10.0, "high" to 1.0)), 0.0)
    }

    @Test
    fun `sqrt returns null for negative null and NaN inputs`() {
        val rules = SelExpr.compile("score: sqrt(x) ?? -7", setOf("x"))

        assertEquals(3.0, rules.score(mapOf("x" to 9.0)), 0.0)
        assertEquals(1.5, rules.score(mapOf("x" to 2.25)), 0.0)
        assertEquals(0.0, rules.score(mapOf("x" to 0.0)), 0.0)
        assertEquals(-7.0, rules.score(mapOf("x" to -1.0)), 0.0)
        assertEquals(-7.0, rules.score(mapOf("x" to null)), 0.0)
        assertEquals(-7.0, rules.score(mapOf("x" to Double.NaN)), 0.0)
    }

    @Test
    fun `pow returns null for undefined or overflowing results`() {
        val rules = SelExpr.compile("score: pow(x, p) ?? -7", setOf("x", "p"))

        assertEquals(1024.0, rules.score(mapOf("x" to 2.0, "p" to 10.0)), 0.0)
        assertEquals(0.25, rules.score(mapOf("x" to 2.0, "p" to -2.0)), 0.0)
        assertEquals(-7.0, rules.score(mapOf("x" to -8.0, "p" to 0.5)), 0.0)
        assertEquals(-7.0, rules.score(mapOf("x" to 0.0, "p" to -1.0)), 0.0)
        assertEquals(-7.0, rules.score(mapOf("x" to 10.0, "p" to 1000.0)), 0.0)
        assertEquals(-7.0, rules.score(mapOf("x" to null, "p" to 2.0)), 0.0)
        assertEquals(-7.0, rules.score(mapOf("x" to 2.0, "p" to null)), 0.0)
    }

    @Test
    fun `tanh saturates without overflowing`() {
        val rules = SelExpr.compile("score: tanh(x) ?? -7", setOf("x"))

        assertEquals(0.0, rules.score(mapOf("x" to 0.0)), 0.0)
        assertEquals(1.0, rules.score(mapOf("x" to 1000.0)), 1e-9)
        assertEquals(-1.0, rules.score(mapOf("x" to -1000.0)), 1e-9)
        assertEquals(-7.0, rules.score(mapOf("x" to null)), 0.0)
        assertEquals(-7.0, rules.score(mapOf("x" to Double.NaN)), 0.0)
    }

    @Test
    fun `log1p and log10 reject invalid domains`() {
        val log1pRules = SelExpr.compile("score: log1p(x) ?? -7", setOf("x"))
        assertEquals(0.0, log1pRules.score(mapOf("x" to 0.0)), 0.0)
        assertEquals(ln(10.0), log1pRules.score(mapOf("x" to 9.0)), 1e-12)
        assertEquals(ln(0.5), log1pRules.score(mapOf("x" to -0.5)), 1e-12)
        assertEquals(-7.0, log1pRules.score(mapOf("x" to -1.0)), 0.0)
        assertEquals(-7.0, log1pRules.score(mapOf("x" to -5.0)), 0.0)
        assertEquals(-7.0, log1pRules.score(mapOf("x" to null)), 0.0)
        assertEquals(-7.0, log1pRules.score(mapOf("x" to Double.NaN)), 0.0)

        val log10Rules = SelExpr.compile("score: log10(x) ?? -7", setOf("x"))
        assertEquals(2.0, log10Rules.score(mapOf("x" to 100.0)), 0.0)
        assertEquals(0.0, log10Rules.score(mapOf("x" to 1.0)), 0.0)
        assertEquals(-3.0, log10Rules.score(mapOf("x" to 0.001)), 1e-12)
        assertEquals(-7.0, log10Rules.score(mapOf("x" to 0.0)), 0.0)
        assertEquals(-7.0, log10Rules.score(mapOf("x" to -5.0)), 0.0)
        assertEquals(-7.0, log10Rules.score(mapOf("x" to null)), 0.0)
    }

    @Test
    fun `softplus is overflow safe and null hostile`() {
        val rules = SelExpr.compile("score: softplus(x) ?? -7", setOf("x"))

        assertEquals(ln(2.0), rules.score(mapOf("x" to 0.0)), 1e-12)
        assertEquals(ln(1.0 + exp(1.0)), rules.score(mapOf("x" to 1.0)), 1e-12)
        assertEquals(1000.0, rules.score(mapOf("x" to 1000.0)), 1e-9)
        assertEquals(0.0, rules.score(mapOf("x" to -1000.0)), 1e-9)
        assertEquals(-7.0, rules.score(mapOf("x" to null)), 0.0)
        assertEquals(-7.0, rules.score(mapOf("x" to Double.NaN)), 0.0)
    }

    @Test
    fun `exp ln and sigmoid stay finite on hostile inputs`() {
        val expRules = SelExpr.compile("score: exp(x) ?? -7", setOf("x"))
        assertEquals(1.0, expRules.score(mapOf("x" to 0.0)), 0.0)
        assertEquals(exp(1.0), expRules.score(mapOf("x" to 1.0)), 1e-12)
        assertEquals(0.0, expRules.score(mapOf("x" to -1000.0)), 1e-12)
        assertEquals(-7.0, expRules.score(mapOf("x" to 1000.0)), 0.0)
        assertEquals(-7.0, expRules.score(mapOf("x" to null)), 0.0)
        assertEquals(-7.0, expRules.score(mapOf("x" to Double.NaN)), 0.0)

        val lnRules = SelExpr.compile("score: ln(x) ?? -7", setOf("x"))
        assertEquals(0.0, lnRules.score(mapOf("x" to 1.0)), 0.0)
        assertEquals(1.0, lnRules.score(mapOf("x" to exp(1.0))), 1e-12)
        assertEquals(-7.0, lnRules.score(mapOf("x" to 0.0)), 0.0)
        assertEquals(-7.0, lnRules.score(mapOf("x" to -1.0)), 0.0)

        val sigmoidRules = SelExpr.compile("score: sigmoid(x, 0, 1) ?? -7", setOf("x"))
        assertEquals(0.5, sigmoidRules.score(mapOf("x" to 0.0)), 0.0)
        assertEquals(1.0, sigmoidRules.score(mapOf("x" to 1000.0)), 1e-9)
        assertEquals(0.0, sigmoidRules.score(mapOf("x" to -1000.0)), 1e-9)
        assertEquals(-7.0, sigmoidRules.score(mapOf("x" to null)), 0.0)
    }

    @Test
    fun `new builtins enforce their arities`() {
        val betweenArity = assertThrows(Exception::class.java) {
            SelExpr.compile("score: between(x, 1)", setOf("x"))
        }
        assertTrue(betweenArity.message!!.contains("between() needs exactly 3 arguments"))

        val powArity = assertThrows(Exception::class.java) {
            SelExpr.compile("score: pow(x)", setOf("x"))
        }
        assertTrue(powArity.message!!.contains("pow() needs exactly 2 arguments"))

        val sqrtArity = assertThrows(Exception::class.java) {
            SelExpr.compile("score: sqrt(x, 2)", setOf("x"))
        }
        assertTrue(sqrtArity.message!!.contains("sqrt() needs exactly 1 argument"))

        val shadow = assertThrows(Exception::class.java) {
            SelExpr.compile("score: softplus", setOf("x"))
        }
        assertTrue(shadow.message!!.contains("Built-in 'softplus' must be called"))
    }

    @Test
    fun `NaN operands cannot poison the score total`() {
        val rules = SelExpr.compile("score: x * 2\nscore: 5", setOf("x"))

        assertEquals(5.0, rules.score(mapOf("x" to Double.NaN)), 0.0)
        assertEquals(25.0, rules.score(mapOf("x" to 10.0)), 0.0)

        val infinityRules = SelExpr.compile("score: x\nscore: 0 - x", setOf("x"))
        assertEquals(
            "opposite infinities cancel to NaN and must not leak into the score",
            0.0,
            infinityRules.score(mapOf("x" to Double.POSITIVE_INFINITY)),
            0.0,
        )
    }

    @Test
    fun `normalize folds latin leftovers quotes and unicode separators`() {
        assertEquals("strasse", Values.normalize("Straße"))
        assertEquals("aeon", Values.normalize("Æon"))
        assertEquals("oeuvre", Values.normalize("Œuvre"))
        assertEquals("soren", Values.normalize("Søren"))
        assertEquals("wroclaw", Values.normalize("Wrocław"))
        assertEquals("diyar", Values.normalize("Dıyar"))
        assertEquals("don't 'quit'", Values.normalize("Don’t “Quit”"))
        assertEquals("flame scans", Values.normalize("Flame–Scans"))
        assertEquals("flame scans", Values.normalize("Flame\u00ADScans"))
        assertEquals("flame scans", Values.normalize("Flame\u2060Scans"))
        assertEquals("flame scans", Values.normalize("Flame\u200BScans"))
    }

    @Test
    fun `normalize recomposes hangul and japanese characters`() {
        // Decomposed Hangul jamo must recompose to the canonical syllables.
        assertEquals("한국", Values.normalize("\u1112\u1161\u11AB\u1100\u116E\u11A8"))
        assertEquals("한국", Values.normalize("한국"))
        // Japanese voiced marks survive Latin-only stripping and recompose.
        assertEquals("が", Values.normalize("か\u3099"))
        assertEquals("ガ", Values.normalize("ガ"))
    }

    @Test
    fun `compiled hasWord treats punctuation as word boundaries`() {
        val rules = SelExpr.compile("hide: hasWord(group, 'asura')", setOf("group"))
        assertTrue("the compiled rule must use the indexed matcher", rules.program.matcherCount > 0)
        val frame = rules.newFrame()
        fun hides(group: String): Boolean {
            frame.set("group", group)
            return rules.hides(frame)
        }

        assertTrue(hides("[Asura]"))
        assertTrue(hides("Asura/Flame"))
        assertTrue(hides("asura!"))
        assertTrue(hides("Asura's"))
        assertTrue(hides("Asura–Scans"))
        assertTrue(hides("(Asura)"))
        assertFalse(hides("Unasura"))
        assertFalse(hides("Flameasura"))
    }

    @Test
    fun `compiled hasWord ignores needles without word tokens`() {
        val rules = SelExpr.compile("hide: hasWord(group, '!!!')", setOf("group"))
        val frame = rules.newFrame()
        frame.set("group", "anything at all")
        assertFalse(rules.hides(frame))
    }

    @Test
    fun `hasGroup matches group name variants deterministically`() {
        val rules = SelExpr.compile("hide: hasGroup(group, 'flame')", setOf("group"))
        val frame = rules.newFrame()
        fun hides(group: String): Boolean {
            frame.set("group", group)
            return rules.hides(frame)
        }

        assertTrue(hides("Flame Scans"))
        assertTrue(hides("flamescans"))
        assertTrue(hides("Flame & Asura"))
        assertTrue(hides("Asura/Flame"))
        assertTrue(hides("Flame, Asura"))
        assertTrue(hides("Asura|Flame+Scans"))
        assertFalse(hides("Blue Flame Scans"))
        assertFalse(hides("Flamez Scans"))
        assertFalse(hides("Blueflame"))
        assertFalse(hides("null"))
    }

    @Test
    fun `hasGroup strips safe scan suffixes only`() {
        val rules = SelExpr.compile("hide: hasGroup(group, 's2') or hasGroup(group, 'hive')", setOf("group"))
        val frame = rules.newFrame()
        fun hides(group: String): Boolean {
            frame.set("group", group)
            return rules.hides(frame)
        }

        assertTrue(hides("S2Scans"))
        assertTrue(hides("s2scans"))
        assertFalse("manga is a meaningful word, never stripped", hides("S2Manga"))
        assertTrue(hides("Hive Fansubs"))
        // Only trailing generic suffixes strip; "Group" at the end blocks it.
        assertFalse(hides("Hive Scanlation Group"))
        assertFalse("press is a meaningful word, never stripped", hides("Hive Press"))
        assertTrue(hides("Toons & Hive"))
        assertFalse(hides("ToonKotsu"))
        assertFalse(hides("Comics"))
    }

    @Test
    fun `hasGroup accepts collaboration needles and runtime needles`() {
        val literal = SelExpr.compile("hide: hasGroup(group, 'Asura & Flame')", setOf("group"))
        val literalFrame = literal.newFrame()
        literalFrame.set("group", "Flame Scans")
        assertTrue(literal.hides(literalFrame))
        literalFrame.set("group", "Asura Scans")
        assertTrue(literal.hides(literalFrame))
        literalFrame.set("group", "Hive Scans")
        assertFalse(literal.hides(literalFrame))

        // Apostrophes are dropped before tokenizing, so "Flame's" canonicalizes to "flames".
        val apostropheRules = SelExpr.compile("hide: hasGroup(group, 'flames')", setOf("group"))
        val apostropheFrame = apostropheRules.newFrame()
        apostropheFrame.set("group", "Flame’s Scans")
        assertTrue(apostropheRules.hides(apostropheFrame))

        val runtime = SelExpr.compile("hide: hasGroup(group, other)", setOf("group", "other"))
        val runtimeFrame = runtime.newFrame()
        runtimeFrame.set("group", "Flame Scans")
        runtimeFrame.set("other", "flamescans")
        assertTrue(runtime.hides(runtimeFrame))
        runtimeFrame.set("group", "Blue Flame Scans")
        runtimeFrame.set("other", "flame")
        assertFalse(runtime.hides(runtimeFrame))

        // hasWord keeps its whole-token semantics: the same haystack matches.
        val wordRules = SelExpr.compile("hide: hasWord(group, 'flame')", setOf("group"))
        val wordFrame = wordRules.newFrame()
        wordFrame.set("group", "Blue Flame Scans")
        assertTrue(wordRules.hides(wordFrame))
    }

    @Test
    fun `hasGroup needs a haystack and at least one needle`() {
        val error = assertThrows(Exception::class.java) {
            SelExpr.compile("hide: hasGroup(group)", setOf("group"))
        }
        assertTrue(error.message!!.contains("hasGroup() needs a haystack and at least one needle"))
        val compactError = assertThrows(Exception::class.java) {
            SelExpr.compile("hide: hasCompact(group)", setOf("group"))
        }
        assertTrue(compactError.message!!.contains("hasCompact() needs a haystack and at least one needle"))
    }

    @Test
    fun `len empty floor ceil round frac and hasCompact work on edge inputs`() {
        val rules = SelExpr.compile(
            """
            let nLen = len(title) + len(genres) + len(number)
            let isEmpty = empty(title) and empty(genres) and not empty(number)
            let f = floor(number) + ceil(number) + round(number)
            let fr = frac(number)
            let compactMatch = hasCompact(group, 'yenpress', 'kmanga') or hasCompact(genres, 'longstrip')
            let listWord = hasWord(genres, '4 koma', 'action')
            let listGroup = hasGroup(genres, 'flame')
            score: (isEmpty ? 100 : 0) + nLen + (f ?? 0) + (fr ?? -1) + (compactMatch ? 10 : 0) + (listWord ? 2 : 0) + (listGroup ? 4 : 0)
            """.trimIndent(),
            mapOf(
                "title" to VariableType.STRING,
                "genres" to VariableType.LIST,
                "group" to VariableType.STRING,
                "number" to VariableType.NUMBER,
            ),
        )
        val frame = rules.newFrame()
        frame.set("title", "   ")
        frame.set("genres", emptyList<String>())
        frame.set("group", "Yen-Press!")
        frame.set("number", 12.10)
        // isEmpty=true (100), nLen=3+0+0=3, f=12+13+12=37, fr=0.1, compactMatch=true (10)
        assertEquals(150.1, rules.score(frame), 1e-6)

        frame.clear()
        frame.set("title", "Ab")
        frame.set("genres", listOf("4-Koma", "Flame Scans"))
        frame.set("group", null)
        frame.set("number", 12.005)
        // isEmpty=false, nLen=2+2+0=4, f=12+13+12=37, fr=0.005, compactMatch=false, listWord=true(2), listGroup=true(4)
        assertEquals(47.005, rules.score(frame), 1e-6)

        frame.clear()
        frame.set("title", null)
        frame.set("genres", listOf("Long-Strip"))
        frame.set("group", null)
        frame.set("number", null)
        // nLen=0+1+0=1; empty(null) && not empty(null) => false; compactMatch via genres=true (10); fr=null => -1
        assertEquals(10.0, rules.score(frame), 1e-6)

        // Runtime needles + non-string/list fallback checks
        val runtime = SelExpr.compile(
            "hide: hasWord(genres, needle) or hasGroup(genres, needle) or hasCompact(group, needle) or empty(number)",
            mapOf("genres" to VariableType.LIST, "group" to VariableType.STRING, "needle" to VariableType.STRING, "number" to VariableType.NUMBER),
        )
        val rFrame = runtime.newFrame()
        rFrame.set("genres", listOf("Flame Scans"))
        rFrame.set("group", "K Manga")
        rFrame.set("needle", "flame")
        rFrame.set("number", 1)
        assertTrue(runtime.hides(rFrame))
        rFrame.set("genres", listOf("Other"))
        rFrame.set("needle", "kmanga")
        assertTrue(runtime.hides(rFrame))
        rFrame.set("needle", "missing")
        assertFalse(runtime.hides(rFrame))
    }

    @Test
    fun `candidate rejects derived bucket and series baseline variables`() {
        val derivedVars = listOf(
            "bucketParts",
            "fullSameGroupPages",
            "sameNumberCount",
            "sameNumberGroups",
            "hasPrevChapter",
            "hasNextChapter",
            "seriesChapterCount",
            "seriesMedianPages",
            "seriesMedianWidth",
            "seriesMedianMbPerPage",
        )
        val schema = mapOf(
            "bucketParts" to VariableType.NUMBER,
            "fullSameGroupPages" to VariableType.NUMBER,
            "sameNumberCount" to VariableType.NUMBER,
            "sameNumberGroups" to VariableType.NUMBER,
            "hasPrevChapter" to VariableType.BOOLEAN,
            "hasNextChapter" to VariableType.BOOLEAN,
            "seriesChapterCount" to VariableType.NUMBER,
            "seriesMedianPages" to VariableType.NUMBER,
            "seriesMedianWidth" to VariableType.NUMBER,
            "seriesMedianMbPerPage" to VariableType.NUMBER,
        )
        for (variable in derivedVars) {
            val expr = if (schema.getValue(variable) == VariableType.BOOLEAN) {
                "candidate: $variable"
            } else {
                "candidate: $variable > 0"
            }
            assertThrows("expected $variable to be rejected in candidate:", SelExprException::class.java) {
                SelExpr.compile(expr, schema)
            }
        }
    }

    @Test
    fun `new builtins validate arity types and edge cases including specialize equivalence`() {
        val schema = mapOf(
            "number" to VariableType.NUMBER,
            "genres" to VariableType.LIST,
            "group" to VariableType.STRING,
        )
        listOf(
            "score: len()",
            "score: len('a', 'b')",
            "hide: len('a')",
            "hide: empty()",
            "hide: empty('a', 'b')",
            "score: empty('a')",
            "score: floor()",
            "score: ceil(1, 2)",
            "score: frac(1, 2)",
            "hide: hasCompact('a')",
            "score: hasCompact('a', 'b')",
        ).forEach { invalid ->
            assertThrows("expected compile failure for $invalid", SelExprException::class.java) {
                SelExpr.compile(invalid, schema)
            }
        }

        val badNumericFrame = SelExpr.compile("score: floor('x')", schema).newFrame()
        assertThrows(SelExprException::class.java) {
            SelExpr.compile("score: floor('x')", schema).score(badNumericFrame)
        }
        val nonTextHaystack = SelExpr.compile(
            "hide: hasCompact(number, 'a') or hasWord(number, 'a') or hasGroup(number, 'a')",
            schema,
        )
        val nonTextFrame = nonTextHaystack.newFrame()
        nonTextFrame.set("number", 42)
        assertFalse(nonTextHaystack.hides(nonTextFrame))

        val edgeRules = SelExpr.compile(
            """
            let fNeg = floor(-3.25)
            let cNeg = ceil(-3.25)
            let rNeg = round(-3.6)
            let frNeg = frac(-3.25)
            let frInt = frac(7.0)
            let wMatch = hasWord(genres, 'action', 'romance', 'sci fi', 'comedy')
            let gMatch = hasGroup(genres, 'flame scans', 'tcb', 'asura')
            let cmpMatch = hasCompact(genres, 'scifi')
            score: fNeg + cNeg + rNeg + frNeg + frInt + (wMatch ? 10 : 0) + (gMatch ? 20 : 0) + (cmpMatch ? 40 : 0) + (empty(group) ? 100 : 0) + len(group)
            """.trimIndent(),
            schema,
        )

        val dynamicFrame = edgeRules.newFrame()
        dynamicFrame.set("genres", listOf(null, 42, "Sci-Fi", "Flame Scans"))
        dynamicFrame.set("group", " \t ")
        // fNeg=-4, cNeg=-3, rNeg=-4, frNeg=0.25, frInt=0, wMatch=10, gMatch=20, cmpMatch=40, empty=100, len=3 => 162.25
        val expected = 162.25
        assertEquals(expected, edgeRules.score(dynamicFrame), 1e-6)

        val specialized = edgeRules.specialize(mapOf("genres" to listOf(null, 42, "Sci-Fi", "Flame Scans")))
        val specFrame = specialized.newFrame()
        specFrame.set("group", " \t ")
        assertEquals(expected, specialized.score(specFrame), 1e-6)

        val floatRules = SelExpr.compile("score: frac(number)", schema)
        val floatFrame = floatRules.newFrame()
        floatFrame.set("number", 12.005f)
        assertEquals(0.005, floatRules.score(floatFrame), 1e-9)
    }

    @Test
    fun `keep dedup and dedupKey directives support when allow explain specialize and typed errors`() {
        val schema = mapOf(
            "group" to VariableType.STRING,
            "isVolume" to VariableType.BOOLEAN,
            "number" to VariableType.NUMBER,
            "volume" to VariableType.NUMBER,
            "seriesSlug" to VariableType.STRING,
            "groupChapters" to VariableType.NUMBER,
        )

        assertThrows(SelExprException::class.java) {
            SelExpr.compile("candidate: groupChapters >= 2", schema)
        }
        assertThrows(SelExprException::class.java) {
            SelExpr.compile("dedupKey: isVolume", schema)
        }

        val rules = SelExpr.compile(
            """
            hide 'tiny-group': groupChapters < 2
            keep('official-safe'): group == 'Official'
            dedup('std-dedup'): not isVolume
            when seriesSlug == 'omnibus' {
                allow 'std-dedup': true
            }
            dedupKey('default-key'): number
            when seriesSlug == 'per-vol' {
                dedupKey: volume + ':' + number
            }
            when isVolume {
                dedupKey: null
            }
            """.trimIndent(),
            schema,
        )

        assertTrue(rules.hasDedupRules)
        assertTrue(rules.hasDedupKeyRules)
        assertTrue(rules.hasDedupPolicy)
        assertTrue(rules.policyDependsOn("groupChapters"))

        val keptBindings = mapOf(
            "group" to "Official",
            "isVolume" to false,
            "number" to 0.0,
            "volume" to 1.0,
            "seriesSlug" to "per-vol",
            "groupChapters" to 1,
        )
        assertFalse(rules.hides(keptBindings))
        assertTrue(rules.keeps(keptBindings))
        assertTrue(rules.dedups(keptBindings))
        assertEquals("1.0:0.0", rules.dedupKey(keptBindings))

        val explanation = rules.explain(keptBindings)
        assertFalse(explanation.hidden)
        assertTrue(explanation.kept)
        assertTrue(explanation.dedup)
        assertEquals("1.0:0.0", explanation.dedupKey)
        assertTrue(explanation.rules.any { it.kind == RuleKind.KEEP && it.fired })
        assertTrue(explanation.rules.any { it.kind == RuleKind.DEDUP && it.fired })
        assertTrue(explanation.rules.any { it.kind == RuleKind.DEDUP_KEY && it.fired })

        val volumeBindings = keptBindings + mapOf("isVolume" to true)
        assertFalse(rules.dedups(volumeBindings))
        assertNull(rules.dedupKey(volumeBindings))

        val omnibusSpecialized = rules.specialize(mapOf("seriesSlug" to "omnibus"))
        val omniFrame = omnibusSpecialized.newFrame()
        omniFrame.set("group", "Anon")
        omniFrame.set("isVolume", false)
        omniFrame.set("number", 5.0)
        omniFrame.set("groupChapters", 1)
        assertTrue(omnibusSpecialized.hides(omniFrame))
        assertFalse(omnibusSpecialized.dedups(omniFrame))
        assertEquals(5.0, omnibusSpecialized.dedupKey(omniFrame))

        // dedupKey-only policy implies dedup when key is non-null and normalizes -0.0 -> 0.0.
        val keyOnly = SelExpr.compile("dedupKey: isVolume ? null : number", schema)
        assertFalse(keyOnly.hasDedupRules)
        assertTrue(keyOnly.hasDedupKeyRules)
        assertTrue(keyOnly.hasDedupPolicy)
        assertTrue(keyOnly.dedups(mapOf("isVolume" to false, "number" to -0.0)))
        assertEquals(0.0, keyOnly.dedupKey(mapOf("isVolume" to false, "number" to -0.0)))
        assertFalse(keyOnly.dedups(mapOf("isVolume" to true, "number" to 1.0)))
    }

    @Test
    fun `dedupUnit and dedupSticky directives support when allow explain specialize and typed errors`() {
        val schema = mapOf(
            "group" to VariableType.STRING,
            "isVolume" to VariableType.BOOLEAN,
            "number" to VariableType.NUMBER,
            "seriesSlug" to VariableType.STRING,
            "bucketDecimalPagesSum" to VariableType.NUMBER,
        )

        assertThrows(SelExprException::class.java) {
            SelExpr.compile("candidate: bucketDecimalPagesSum > 0", schema)
        }
        assertThrows(SelExprException::class.java) {
            SelExpr.compile("dedupUnit: isVolume", schema)
        }
        assertThrows(SelExprException::class.java) {
            SelExpr.compile("dedupSticky: isVolume", schema)
        }

        val rules = SelExpr.compile(
            """
            dedup('std'): not isVolume
            dedupKey: floor(number)
            dedupUnit('split-unit'): isVolume ? null : group
            dedupSticky('sticky') 'default margin': 100
            when seriesSlug == 'fast-switch' {
                allow 'sticky': true
                dedupSticky('tight'): bucketDecimalPagesSum > 0 ? 25 : -10
            }
            """.trimIndent(),
            schema,
        )

        assertTrue(rules.hasDedupUnitRules)
        assertTrue(rules.hasDedupStickyRules)
        assertTrue(rules.policyDependsOn("bucketDecimalPagesSum"))

        val baseBindings = mapOf(
            "group" to "Flame",
            "isVolume" to false,
            "number" to 10.1,
            "seriesSlug" to "normal",
            "bucketDecimalPagesSum" to 0,
        )
        assertEquals("Flame", rules.dedupUnit(baseBindings))
        assertEquals(100.0, rules.dedupSticky(baseBindings))

        val explainBase = rules.explain(baseBindings)
        assertEquals("Flame", explainBase.dedupUnit)
        assertEquals(100.0, explainBase.dedupSticky)
        assertTrue(explainBase.rules.any { it.kind == RuleKind.DEDUP_UNIT && it.fired })
        assertTrue(explainBase.rules.any { it.kind == RuleKind.DEDUP_STICKY && it.fired })

        val specialized = rules.specialize(mapOf("seriesSlug" to "fast-switch"))
        val posFrame = specialized.newFrame()
        posFrame.set("group", "Flame")
        posFrame.set("isVolume", false)
        posFrame.set("number", 10.1)
        posFrame.set("bucketDecimalPagesSum", 12)
        assertEquals(25.0, specialized.dedupSticky(posFrame))

        // Negative margin clamps to 0.0 (disables sticking even against positive margins); null yields null.
        posFrame.set("bucketDecimalPagesSum", 0)
        assertEquals(0.0, specialized.dedupSticky(posFrame))

        val nullRules = SelExpr.compile("dedupSticky: isVolume ? null : 50", schema)
        assertNull(nullRules.dedupSticky(mapOf("isVolume" to true)))
        assertEquals(50.0, nullRules.dedupSticky(mapOf("isVolume" to false)))
    }

    @Test
    fun `extract extractNum toNum and when else chains work as expected`() {
        val schema = mapOf(
            "chapter" to VariableType.STRING,
            "type" to VariableType.STRING,
            "pages" to VariableType.NUMBER,
        )
        val rules = SelExpr.compile(
            """
            when type == 'Manhwa' {
                score('kind'): 100
            } else when type == 'Manga' {
                score('kind'): 50
            } else {
                score('kind'): 10
            }
            let part = extractNum(chapter, '/part\\s*(\\d+)/i')
            let tag = extract(chapter, '/\\[([A-Za-z]+)\\]/')
            let rawNum = toNum(' 42.50 ')
            score('parsed'): (part ?? 0) + (tag == 'HQ' ? 5 : 0) + (rawNum ?? 0) + (toNum('bad') ?? 0)
            """.trimIndent(),
            schema,
        )

        assertEquals(150.5, rules.score(mapOf("type" to "Manhwa", "chapter" to "Ch 10 Part 3 [HQ]", "pages" to 20)), 1e-6)
        assertEquals(92.5, rules.score(mapOf("type" to "Manga", "chapter" to "Ch 10", "pages" to 20)), 1e-6)
        assertEquals(52.5, rules.score(mapOf("type" to "OEL", "chapter" to "Ch 10", "pages" to 20)), 1e-6)

        val specialized = rules.specialize(mapOf("type" to "Manga"))
        assertEquals(92.5, specialized.score(mapOf("chapter" to "Ch 10", "pages" to 20)), 1e-6)

        // Single-line when/else chain and malformed/unquoted extract regex checks.
        val singleLine = SelExpr.compile(
            "when type == 'A' { 10: true } else when type == 'B' { 5: true } else { 1: true }",
            schema,
        )
        assertEquals(5.0, singleLine.score(mapOf("type" to "B")), 1e-6)
        assertEquals(1.0, singleLine.score(mapOf("type" to "C")), 1e-6)

        assertThrows(SelExprException::class.java) {
            SelExpr.compile("score: extractNum(chapter, chapter)", schema)
        }
        assertThrows(SelExprException::class.java) {
            SelExpr.compile("score: extract(chapter, '/([/')", schema)
        }
        assertThrows(SelExprException::class.java) {
            SelExpr.compile("else { 1: true }", schema)
        }
    }

    @Test
    fun `views lambda aggregates unitScore and dedupSticky dwell compile validate and evaluate`() {
        val schema = mapOf(
            "group" to VariableType.STRING,
            "number" to VariableType.NUMBER,
            "volume" to VariableType.NUMBER,
            "pages" to VariableType.NUMBER,
            "partial" to VariableType.BOOLEAN,
            "type" to VariableType.STRING,
        )

        // Compile-time guards: candidate cannot use views; unit/slot only allowed in unitScore; unknown u.field rejected.
        assertThrows(SelExprException::class.java) {
            SelExpr.compile("candidate: count(series, u -> u.pages > 0) > 1", schema)
        }
        assertThrows(SelExprException::class.java) {
            SelExpr.compile("score: sum(unit, u -> u.pages)", schema)
        }
        assertThrows(SelExprException::class.java) {
            SelExpr.compile("score: sum(slot, u -> u.score)", schema)
        }
        assertThrows(SelExprException::class.java) {
            SelExpr.compile("score: count(series, u -> u.nonexistent > 0)", schema)
        }
        assertThrows(SelExprException::class.java) {
            SelExpr.compile("unitScore: u.pages > 0 ? 1 : 0", schema) // u cannot leak outside lambda
        }
        assertThrows(SelExprException::class.java) {
            SelExpr.compile("dedupSticky(dwell = 0): 50", schema)
        }

        val rules = SelExpr.compile(
            """
            dedupSticky(dwell = 3): 120
            score('base'): median(series, u -> u.pages) + count(sameGroup, u -> not u.partial) + (any(bucket, u -> u.group == 'Official') ? 10 : 0) + sum(bucketAt(floor(number) - 1), u -> u.pages) + distinctCount(window(floor(number)), u -> u.group) + (all(sameBucketGroup, u -> u.pages >= 5) ? 1 : 0) + minOf(sameNumber, u -> u.pages) + maxOf(sameNumber, u -> u.pages) + avg(sameNumber, u -> u.pages)
            unitScore('cluster'): minOf(unit, u -> u.score) + sum(unit, u -> u.pages) - count(slot, u -> u.partial)
            """.trimIndent(),
            schema,
        )

        assertTrue(rules.usesViews)
        assertTrue(rules.hasUnitScoreRules)
        assertTrue(rules.policyDependsOn("pages"))

        val items = listOf(
            mapOf("group" to "A", "number" to 1.0, "volume" to null, "pages" to 20, "partial" to false, "type" to "Manga"),
            mapOf("group" to "Official", "number" to 2.1, "volume" to null, "pages" to 10, "partial" to false, "type" to "Manga"),
            mapOf("group" to "Official", "number" to 2.2, "volume" to null, "pages" to 12, "partial" to false, "type" to "Manga"),
            mapOf("group" to "B", "number" to 2.0, "volume" to null, "pages" to 25, "partial" to true, "type" to "Manga"),
        )
        val specialized = rules.specialize(mapOf("type" to "Manga"))
        val viewItems = items.map { row ->
            val f = specialized.newFrame()
            row.forEach { (k, v) -> if (k in specialized.variables) f.set(k, v) }
            f.captureViewItem(row["number"] as? Double, null, row["group"] as? String)
        }
        val ctx = specialized.createSeriesViewContext(viewItems)
        val f = specialized.newFrame()
        items.forEachIndexed { idx, row ->
            f.clear()
            row.forEach { (k, v) -> if (k in specialized.variables) f.set(k, v) }
            f.bindSeriesView(ctx, idx)
            val s = specialized.score(f)
            viewItems[idx].setScore(s)
        }
        // Check ch 2.1 item:
        // series median pages of [20, 10, 12, 25] = 16.0
        // sameGroup ('Official') non-partial count = 2
        // any(bucket, Official) = true -> +10
        // sum(bucketAt(1), pages) = 20
        // distinctCount(window(2), group) = 2 ('Official', 'B')
        // all(sameBucketGroup, pages>=5) = true -> +1
        // sameNumber (2.1): minOf=10, maxOf=10, avg=10 -> +30
        // Total = 16 + 2 + 10 + 20 + 2 + 1 + 30 = 81.0
        val ch21Score = f.run {
            clear()
            items[1].forEach { (k, v) -> if (k in specialized.variables) set(k, v) }
            bindSeriesView(ctx, 1)
            specialized.score(this)
        }
        assertEquals(81.0, ch21Score, 1e-6)

        val unitScore = specialized.evaluateUnitScore(f, listOf(viewItems[1], viewItems[2]), listOf(viewItems[1], viewItems[2], viewItems[3]))
        // minOf(unit, score) + (10+12=22) - count(slot, partial=true -> 1)
        val expectedMin = minOf(ch21Score, specialized.score(f.apply {
            clear()
            items[2].forEach { (k, v) -> if (k in specialized.variables) set(k, v) }
            bindSeriesView(ctx, 2)
        }))
        assertEquals(expectedMin + 22.0 - 1.0, requireNotNull(unitScore), 1e-6)

        val dwellPair = specialized.dedupStickyWithDwell(f)
        assertEquals(120.0, dwellPair.first)
        assertEquals(3, dwellPair.second)

        val explained = specialized.explain(f)
        assertEquals(3, explained.dedupStickyDwell)
    }

    @Test
    fun `views nested lambdas empty aggregates volume collision and syntax edge cases`() {
        val schema = mapOf(
            "group" to VariableType.STRING,
            "number" to VariableType.NUMBER,
            "volume" to VariableType.STRING,
            "pages" to VariableType.NUMBER,
            "partial" to VariableType.BOOLEAN,
            "chapter" to VariableType.STRING,
        )

        // Malformed when/else, dedupSticky(dwell=...), aggregate/view/lambda syntax errors.
        val invalidPrograms = listOf(
            "when number > 0 { 1: true } else 2: true",
            "when number > 0 { 1: true } else",
            "when number > 0 { 1: true } else { 1: true } else { 2: true }",
            "dedupSticky(bad = 2): 10",
            "dedupSticky('id', dwell = 0): 10",
            "unitScore: true",
            "score: count(number, u -> u.pages > 0)",
            "score: sum(series)",
            "score: avg(series, x)",
            "score: sum(series, u -> sum(bucket, u -> u.pages))",
            "score: sum(window(sum(series, u -> u.pages)), u -> u.pages)",
            "score: sum(window(u -> u.pages), u -> u.pages)",
            "score: sum(bucketAt(1, 2), u -> u.pages)",
            "score: sum(series, a -> sum(series, b -> sum(series, c -> sum(series, d -> sum(series, e -> sum(series, f -> sum(series, g -> sum(series, h -> sum(series, i -> i.pages)))))))))",
        )
        invalidPrograms.forEach { src ->
            assertThrows(src, SelExprException::class.java) {
                SelExpr.compile(src, schema)
            }
        }

        // Bodyless count(view), empty bucketAt, nested lambdas (outerHostVariables / lambdaMask != 0),
        // volume collision isolation in views, fallback evaluation without SeriesViewContext,
        // and Values.call direct branches for extract/extractNum/toNum.
        val rules = SelExpr.compile(
            """
            let dyn = count(series)
            score('agg'): (
                dyn +
                count(bucket) +
                (avg(bucketAt(-1), u -> u.pages) ?? -1) +
                (minOf(bucketAt(99), u -> u.pages) ?? -2) +
                (maxOf(bucketAt(99), u -> u.pages) ?? -3) +
                (median(bucketAt(99), u -> u.pages) ?? -4) +
                sum(bucketAt(99), u -> u.pages) +
                (any(bucket, u -> u.group == 'Missing') ? 10 : 0) +
                (all(bucket, u -> u.pages > 100) ? 10 : 0) +
                (any(series, a -> any(sameGroup, b -> b.pages == a.pages)) ? 1 : 0) +
                count(sameBucketGroup, u -> u.pages == pages) +
                sum(window(volume), u -> u.pages)
            )
            unitScore('u'): when_val
            """.trimIndent().replace("when_val", "avg(unit, u -> u.score)"),
            schema,
        )

        // Fallback evaluation without SeriesViewContext.
        val standalone = rules.newFrame().apply {
            mapOf("group" to "A", "number" to 1.0, "volume" to "1", "pages" to 10.0).forEach { (k, v) ->
                if (k in rules.variables) set(k, v)
            }
        }
        // dyn=1, count(bucket)=1, avg/min/max/median=-10, sum=0, any=0, all=0, nested=0, sameBucketGroup=0, window=0 -> -8
        assertEquals(-8.0, rules.score(standalone), 1e-6)
        assertNull(rules.unitScore(standalone))
        assertNull(rules.explain(standalone).unitScore)

        // With volume collision: Ch 1 exists in Vol 1 and Vol 2 -> buckets isolated!
        val rows = listOf(
            mapOf("group" to "A", "number" to 1.0, "volume" to "1", "pages" to 10.0, "partial" to false, "chapter" to "Ch 1"),
            mapOf("group" to "B", "number" to 1.0, "volume" to "2", "pages" to 15.0, "partial" to false, "chapter" to "Ch 1"),
            mapOf("group" to "A", "number" to 2.0, "volume" to "1", "pages" to 11.0, "partial" to false, "chapter" to "Ch 2"),
            mapOf("group" to "A", "number" to 2.1, "volume" to null, "pages" to null, "partial" to false, "chapter" to "Ch 2.1"),
        )
        val viewItems = rows.map { row ->
            val f = rules.newFrame()
            row.forEach { (k, v) -> if (k in rules.variables) f.set(k, v) }
            f.captureViewItem(row["number"] as? Double, row["volume"] as? String, row["group"] as? String)
        }
        val ctx = rules.createSeriesViewContext(viewItems)
        assertTrue(ctx.hasVolumeCollision)

        val frame = rules.newFrame()
        rows.forEachIndexed { idx, row ->
            frame.clear()
            row.forEach { (k, v) -> if (k in rules.variables) frame.set(k, v) }
            frame.bindSeriesView(ctx, idx)
            val s = rules.score(frame)
            viewItems[idx].setScore(s)
        }
        assertNotNull(rules.evaluateUnitScore(frame, listOf(viewItems[0]), listOf(viewItems[0], viewItems[1])))
        frame.clusterUnitItems = listOf(viewItems[0].data)
        frame.clusterSlotItems = listOf(viewItems[0].data)
        assertNotNull(rules.explain(frame).unitScore)
        frame.clusterUnitItems = null
        frame.clusterSlotItems = null
    }

    @Test
    fun `extract extractNum and toNum cover null non-match and optional capture edges`() {
        assertEquals("99", Values.call("extract", listOf("ch 99", "/ch (\\d+)/")))
        assertEquals("99", Values.call("extract", listOf("ch 99", "/\\d+/")))
        assertEquals("ch ", Values.call("extract", listOf("ch ", "/ch (\\d+)?/")))
        assertNull(Values.call("extract", listOf(null, "/(\\d+)/")))
        assertNull(Values.call("extract", listOf("ch 99", null)))
        assertNull(Values.call("extract", listOf("abc", "/(\\d+)/")))
        assertEquals(99.0, Values.call("extractNum", listOf("ch 99", "/ch (\\d+)/")))
        assertEquals(99.0, Values.call("extractNum", listOf("ch 99", "/\\d+/")))
        assertNull(Values.call("extractNum", listOf("ch ", "/ch (\\d+)?/")))
        assertNull(Values.call("extractNum", listOf(null, "/(\\d+)/")))
        assertNull(Values.call("extractNum", listOf("ch 99", null)))
        assertNull(Values.call("extractNum", listOf("abc", "/(\\d+)/")))
        assertNull(Values.call("extractNum", listOf("ch xx", "/ch (\\w+)/")))
        assertEquals(12.5, Values.call("toNum", listOf(12.5)))
        assertNull(Values.call("toNum", listOf(Double.NaN)))
        assertNull(Values.call("toNum", listOf("not-a-number")))

        val textRules = SelExpr.compile(
            """dedupKey: [extract(chapter, '/\\d+/'), extractNum(chapter, '/\\w+/')]""",
            mapOf("chapter" to VariableType.STRING),
        )
        assertEquals(listOf(null, null), textRules.dedupKey(mapOf("chapter" to null)))
        assertEquals(listOf("99", 99.0), textRules.dedupKey(mapOf("chapter" to "99")))
        assertEquals(listOf(null, null), textRules.dedupKey(mapOf("chapter" to "abc")))
    }

    @Test
    fun `views null metadata syntax errors and specialization cover edge branches`() {
        val schema = mapOf(
            "group" to VariableType.STRING,
            "number" to VariableType.NUMBER,
            "volume" to VariableType.STRING,
            "pages" to VariableType.NUMBER,
            "partial" to VariableType.BOOLEAN,
            "chapter" to VariableType.STRING,
            "type" to VariableType.STRING,
        )

        val badInputs = listOf(
            "dedupSticky(): 10",
            "dedupSticky(123): 10",
            "dedupSticky(dwell 2): 10",
            "dedupSticky(dwell = 'x'): 10",
            "dedupSticky(dwell = 1.5): 10",
            "dedupSticky(dwell = 99999999999): 10",
            "dedupSticky(dwell = 2, dwell = 3): 10",
            "dedupSticky('id' dwell = 2): 10",
            "score(dwell = 2): 10",
            "score('id', dwell = 2): 10",
            "score('id' 'bad'): 10",
            "score: extract(chapter)",
            "score: extractNum(chapter, '/([/')",
            "score: extractNum(chapter, chapter)",
            "score: toNum()",
            "score: sum(series, 123 -> 1)",
            "score: sum(series, u u.pages)",
            "score: count(series, u -> u.pages)",
            "score: sum(series, u -> u.partial)",
            "score: sum(series, pages -> 1)",
            "score: distinctCount(series, u -> u.nonexistent)",
            "when number > 0 { 1: true } else bad { 2: true }",
            "when number > 0 { 1: true } else if number < 0 { 2: true }",
        )
        badInputs.forEach { src ->
            assertThrows(src, SelExprException::class.java) {
                SelExpr.compile(src, schema)
            }
        }

        val rules = SelExpr.compile(
            """
            dedupSticky('stick', dwell = 2) "sticky reason": 100
            let sCount = count(series)
            when type == 'Manga' {
                score('v'): sCount + (any(series, u -> u.type == 'Manga') ? 5 : 0) + distinctCount(series, u -> u.volume) + count(sameGroup, u -> u.pages > 0) + count(sameBucketGroup, u -> u.pages > 0) + count(sameNumber, u -> u.pages > 0) + count(bucketAt(1), u -> u.pages > 0) + sum(window(floor(number)), u -> u.pages)
            } else {
                score('v'): 0
            }
            when type == 'Manga' {
                unitScore('u') "unit reason": avg(unit, u -> u.score) + count(slot, u -> u.pages > 0)
            }
            allow 'u': number == 999
            """.trimIndent(),
            schema,
        )
        val spec = rules.specialize(mapOf("type" to "Manga"))

        // Items include blank/null volume, blank/null group, null/NaN/-1 chapterNumber to cover all ViewContext guards.
        val rows = listOf(
            mapOf("group" to "", "number" to null, "volume" to "  ", "pages" to 10.0, "type" to "Manga"),
            mapOf("group" to null, "number" to -1.0, "volume" to null, "pages" to 12.0, "type" to "Manga"),
            mapOf("group" to "A", "number" to Double.NaN, "volume" to "1", "pages" to 14.0, "type" to "Manga"),
            mapOf("group" to "A", "number" to 0.0, "volume" to "1", "pages" to 16.0, "type" to "Manga"),
            mapOf("group" to "B", "number" to 1.0, "volume" to "", "pages" to 20.0, "type" to "Manga"),
        )
        val viewItems = rows.map { row ->
            val f = spec.newFrame()
            row.forEach { (k, v) -> if (k in spec.variables) f.set(k, v) }
            f.captureViewItem(row["number"] as? Double, row["volume"] as? String, row["group"] as? String)
        }
        val ctx = spec.createSeriesViewContext(viewItems)
        val frame = spec.newFrame()
        rows.forEachIndexed { idx, row ->
            frame.clear()
            row.forEach { (k, v) -> if (k in spec.variables) frame.set(k, v) }
            frame.bindSeriesView(ctx, idx)
            val s = spec.score(frame)
            viewItems[idx].setScore(s)
        }
        // Row 0 has null number and blank group -> sameGroup/sameBucketGroup/sameNumber/window all empty!
        assertTrue(viewItems[0].data.score.isFinite())
        assertTrue(viewItems[3].data.score.isFinite())

        // Test unitScore with allow suppression on number=999 vs active on number=1.0
        frame.clear()
        frame.set("number", 999.0)
        frame.bindSeriesView(ctx, 4)
        frame.clusterUnitItems = listOf(viewItems[4].data)
        frame.clusterSlotItems = listOf(viewItems[4].data)
        assertNull(spec.unitScore(frame))
        assertNull(spec.explain(frame).unitScore)
        assertEquals(2, spec.explain(frame).dedupStickyDwell)

        frame.set("number", 1.0)
        assertNotNull(spec.evaluateUnitScore(frame, listOf(viewItems[4]), listOf(viewItems[3], viewItems[4])))
        frame.clusterUnitItems = listOf(viewItems[4].data)
        frame.clusterSlotItems = listOf(viewItems[3].data, viewItems[4].data)
        assertNotNull(spec.explain(frame).unitScore)
        frame.clusterUnitItems = null
        frame.clusterSlotItems = null
    }

    @Test
    fun `volume collision unbound frame and unitScore null NaN branches`() {
        val schema = mapOf(
            "group" to VariableType.STRING,
            "number" to VariableType.NUMBER,
            "volume" to VariableType.STRING,
            "pages" to VariableType.NUMBER,
        )
        val extraRules = SelExpr.compile(
            """
            dedupKey: [volume, number]
            score: count(bucketAt(-1)) + count(bucketAt(sqrt(-1))) + count(bucketAt(999)) + count(window(number == 1 ? null : number)) + count(window(number + 999)) + count(series) + count(bucket) + count(sameNumber) + count(sameGroup) + count(sameBucketGroup)
            unitScore: number == 999 ? null : (number == 888 ? sqrt(-1) : avg(unit, u -> u.score))
            """.trimIndent(),
            schema,
        )

        // Standalone frame without bindSeriesView covers ViewContext == null fallbacks.
        val unboundFrame = extraRules.newFrame()
        unboundFrame.set("number", 1.0)
        unboundFrame.set("volume", "1")
        assertTrue(extraRules.score(unboundFrame).isFinite())

        val collidedRows = listOf(
            mapOf("group" to "A", "number" to 1.0, "volume" to "1", "pages" to 10.0),
            mapOf("group" to "B", "number" to 1.0, "volume" to "2", "pages" to 12.0),
        )
        val collidedItems = collidedRows.map { r ->
            val ef = extraRules.newFrame()
            r.forEach { (k, v) -> if (k in extraRules.variables) ef.set(k, v) }
            ef.captureViewItem(r["number"] as? Double, r["volume"] as? String, r["group"] as? String)
        }
        val collidedCtx = extraRules.createSeriesViewContext(collidedItems)
        assertTrue(collidedCtx.hasVolumeCollision)
        val ef = extraRules.newFrame()
        ef.set("number", 1.0)
        ef.set("volume", "1")
        ef.bindSeriesView(collidedCtx, 0)
        assertEquals(listOf("1", 1.0), extraRules.dedupKey(ef))
        assertTrue(extraRules.score(ef).isFinite())
        ef.set("number", 999.0)
        ef.clusterUnitItems = listOf(collidedItems[0].data)
        assertNull(extraRules.unitScore(ef))
        ef.set("number", 888.0)
        assertNull(extraRules.unitScore(ef))
        ef.clusterUnitItems = null
        assertNotNull(extraRules.evaluateUnitScore(ef, listOf(collidedItems[0]), listOf(collidedItems[0])))
    }
}
