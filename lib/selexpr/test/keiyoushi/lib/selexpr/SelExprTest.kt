package keiyoushi.lib.selexpr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    }
}
