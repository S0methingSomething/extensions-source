package keiyoushi.lib.selexpr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class RuleStructureTest {

    private val vars = mapOf(
        "group" to VariableType.STRING,
        "title" to VariableType.STRING,
        "official" to VariableType.BOOLEAN,
        "partial" to VariableType.BOOLEAN,
        "number" to VariableType.NUMBER,
        "pages" to VariableType.NUMBER,
        "tags" to VariableType.LIST,
    )

    @Test
    fun `statements wrap lines while parens and brackets stay open`() {
        val rules = SelExpr.compile(
            """
            let elite = [
                'Flame Scans',
                'Asura Scans',
            ]

            hide: (partial and
                pages != null and
                pages <= 0)

            score: 1
            """.trimIndent(),
            vars.keys,
        )

        assertFalse(rules.hides(mapOf("group" to "Flame Scans", "partial" to false, "pages" to 10.0)))
        assertTrue(rules.hides(mapOf("group" to "Hive", "partial" to true, "pages" to 0.0)))
        // A null page count has no order, so the hide stays silent.
        assertFalse(rules.hides(mapOf("group" to "Hive", "partial" to true, "pages" to null)))
        assertFalse(rules.hides(mapOf("group" to "Hive", "partial" to true, "pages" to 3.0)))
        assertEquals(1.0, rules.score(mapOf("group" to "Hive", "partial" to false, "pages" to 3.0)), 0.0)
    }

    @Test
    fun `call arguments and array literals may span lines`() {
        val rules = SelExpr.compile(
            """
            hide: includes(
                group,
                'Flame',
                'Asura',
            )

            hide: hasGroup(
                group,
                'Hive',
            )
            """.trimIndent(),
            vars.keys,
        )

        assertTrue(rules.program.matcherCount > 0)
        assertTrue(rules.hides(mapOf("group" to "Flame Scans")))
        assertTrue(rules.hides(mapOf("group" to "Hive Fansubs")))
        assertFalse(rules.hides(mapOf("group" to "Viz")))
    }

    @Test
    fun `let-bound lists feed the compiled matchers`() {
        val rules = SelExpr.compile(
            """
            let elite = ['flame', 'hive']
            hide: hasGroup(group, elite)
            hide: hasWord(title, elite)
            """.trimIndent(),
            vars.keys,
        )

        assertTrue(rules.program.matcherCount > 0)
        val hasGroupCall = rules.program.factory.callNodes().single { it.name == "hasGroup" }
        assertEquals(setOf("flame", "hive"), hasGroupCall.groupNeedles)

        assertTrue(rules.hides(mapOf("group" to "Flame Scans", "title" to "Chapter 5")))
        assertTrue(rules.hides(mapOf("group" to "Hive Fansubs", "title" to "x")))
        assertTrue(rules.hides(mapOf("group" to "Viz", "title" to "The Flame Wielder")))
        assertFalse(rules.hides(mapOf("group" to "Flamez Scans", "title" to "Inflame")))
    }

    @Test
    fun `inline literal lists compile into the matchers`() {
        val rules = SelExpr.compile(
            """
            hide: includes(group, ['Flame', 'Asura'])
            hide: hasGroup(group, ['flame'], 'hive')
            """.trimIndent(),
            vars.keys,
        )

        assertTrue(rules.program.matcherCount > 0)
        val hasGroupCall = rules.program.factory.callNodes().single { it.name == "hasGroup" }
        assertEquals(setOf("flame", "hive"), hasGroupCall.groupNeedles)

        assertTrue(rules.hides(mapOf("group" to "Asura Scans")))
        assertTrue(rules.hides(mapOf("group" to "Flame & Hive")))
        assertFalse(rules.hides(mapOf("group" to "Viz")))
    }

    @Test
    fun `runtime list variables match without compile-time plans`() {
        val rules = SelExpr.compile(
            """
            hide: includes(group, tags)
            hide: hasWord(title, tags)
            """.trimIndent(),
            vars,
        )

        assertEquals(0, rules.program.matcherCount)
        assertTrue(rules.hides(mapOf("group" to "Asura Scans", "title" to "x", "tags" to listOf("flame", "asura"))))
        assertTrue(rules.hides(mapOf("group" to "Viz", "title" to "K Manga", "tags" to listOf("k manga"))))
        // includes() is substring-based, so a "viz" tag does match "Viz" — use an unrelated tag for the negative.
        assertFalse(rules.hides(mapOf("group" to "Viz", "title" to "x", "tags" to listOf("hive"))))
    }

    @Test
    fun `when blocks gate every nested rule`() {
        val rules = SelExpr.compile(
            """
            score: 1
            when official {
                score: 5
                when number == 235 {
                    tier(100): official
                    hide: partial
                }
            }
            """.trimIndent(),
            vars.keys,
        )

        assertEquals(106.0, rules.score(mapOf("official" to true, "number" to 235.0, "partial" to true)), 0.0)
        assertTrue(rules.hides(mapOf("official" to true, "number" to 235.0, "partial" to true)))
        assertEquals(6.0, rules.score(mapOf("official" to true, "number" to 200.0, "partial" to true)), 0.0)
        assertFalse(rules.hides(mapOf("official" to true, "number" to 200.0, "partial" to true)))
        assertEquals(1.0, rules.score(mapOf("official" to false, "number" to 235.0, "partial" to true)), 0.0)
        assertFalse(rules.hides(mapOf("official" to false, "number" to 235.0, "partial" to true)))
    }

    @Test
    fun `when gates apply to weighted and bare rules`() {
        val rules = SelExpr.compile(
            """
            when official {
                25: pages > 10
                pages == null
            }
            score: 1
            """.trimIndent(),
            vars.keys,
        )

        assertEquals(26.0, rules.score(mapOf("official" to true, "pages" to 20.0)), 0.0)
        assertEquals(2.0, rules.score(mapOf("official" to true, "pages" to null)), 0.0)
        assertEquals(1.0, rules.score(mapOf("official" to false, "pages" to 20.0)), 0.0)
    }

    @Test
    fun `allow suppresses named rules without touching global expressions`() {
        val rules = SelExpr.compile(
            """
            hide 'Partial': partial
            label 'Partial': partial
            veto(5) 'Partial': partial
            score: 10

            when official {
                allow 'Partial': true
            }
            """.trimIndent(),
            vars.keys,
        )

        assertTrue(rules.hides(mapOf("official" to false, "partial" to true)))
        assertEquals(listOf("Partial"), rules.matchedLabels(mapOf("official" to false, "partial" to true)))
        assertEquals(5.0, rules.score(mapOf("official" to false, "partial" to true)), 0.0)

        assertFalse(rules.hides(mapOf("official" to true, "partial" to true)))
        assertEquals(emptyList<String>(), rules.matchedLabels(mapOf("official" to true, "partial" to true)))
        assertEquals(10.0, rules.score(mapOf("official" to true, "partial" to true)), 0.0)
        assertEquals(10.0, rules.score(mapOf("official" to true, "partial" to false)), 0.0)
    }

    @Test
    fun `top level allow suppresses exact scores and tiers`() {
        val rules = SelExpr.compile(
            """
            score 'Base': 5
            score 'Bonus': official ? 20 : 0
            tier(100) 'Official': official
            allow 'Base': partial
            allow 'Bonus': partial
            allow 'Official': partial
            """.trimIndent(),
            vars.keys,
        )

        assertEquals(125.0, rules.score(mapOf("official" to true, "partial" to false)), 0.0)
        assertEquals(0.0, rules.score(mapOf("official" to true, "partial" to true)), 0.0)
        assertEquals(0.0, rules.score(mapOf("official" to false, "partial" to true)), 0.0)
    }

    @Test
    fun `allow may reference rules declared later`() {
        val rules = SelExpr.compile(
            """
            when official {
                allow 'Stale': true
            }
            hide 'Stale': pages == 0
            """.trimIndent(),
            vars.keys,
        )

        assertTrue(rules.hides(mapOf("official" to false, "pages" to 0.0)))
        assertFalse(rules.hides(mapOf("official" to true, "pages" to 0.0)))
    }

    @Test
    fun `allow to an unknown rule fails with the allow line number`() {
        val error = assertThrows(Exception::class.java) {
            SelExpr.compile(
                """
                score: 1

                allow 'Nope': true
                """.trimIndent(),
                vars.keys,
            )
        }
        assertEquals("line 3: allow references unknown rule 'Nope'", error.message)
    }

    @Test
    fun `syntax errors report the statement start line`() {
        val error = assertThrows(Exception::class.java) {
            SelExpr.compile(
                """
                score: 1

                hide: (partial and
                    unknownVariable)
                """.trimIndent(),
                vars.keys,
            )
        }
        assertEquals("line 3: Unknown variable 'unknownVariable' or forward let binding", error.message)

        val unclosed = assertThrows(Exception::class.java) {
            SelExpr.compile(
                """
                score: 1
                hide: (partial
                """.trimIndent(),
                vars.keys,
            )
        }
        assertEquals("line 2: Expected ')'", unclosed.message)
    }

    @Test
    fun `errors inside when bodies keep absolute line numbers`() {
        val error = assertThrows(Exception::class.java) {
            SelExpr.compile(
                """
                when official {
                    score: 1
                    hide: (partial and
                        bogus)
                }
                """.trimIndent(),
                vars.keys,
            )
        }
        assertEquals("line 3: Unknown variable 'bogus' or forward let binding", error.message)
    }

    @Test
    fun `when conditions must be boolean and may span lines`() {
        val rules = SelExpr.compile(
            """
            when (official and
                pages > 10) {
                score: 5
            }
            """.trimIndent(),
            vars.keys,
        )
        assertEquals(5.0, rules.score(mapOf("official" to true, "pages" to 20.0)), 0.0)
        assertEquals(0.0, rules.score(mapOf("official" to true, "pages" to 5.0)), 0.0)

        // A bare variable has an unknown type when variables are untyped; arithmetic forces a numeric type.
        val error = assertThrows(Exception::class.java) {
            SelExpr.compile(
                """
                when pages + 1 {
                    score: 1
                }
                """.trimIndent(),
                vars.keys,
            )
        }
        assertTrue(error.message!!.contains("Expected a Boolean expression"))
    }

    @Test
    fun `let bindings inside when blocks stay visible after the block`() {
        val rules = SelExpr.compile(
            """
            when official {
                let bonus = 5
                score: bonus
            }
            score: bonus
            """.trimIndent(),
            vars.keys,
        )
        assertEquals(10.0, rules.score(mapOf("official" to true)), 0.0)
        assertEquals(5.0, rules.score(mapOf("official" to false)), 0.0)
    }

    @Test
    fun `when gates and allow exceptions survive specialization`() {
        val rules = SelExpr.compile(
            """
            hide 'Partial': partial
            when official {
                allow 'Partial': number == 235
            }
            """.trimIndent(),
            vars.keys,
        )
        val specialized = rules.specialize(mapOf("official" to true))

        assertTrue(specialized.hides(mapOf("partial" to true, "number" to 200.0)))
        assertFalse(specialized.hides(mapOf("partial" to true, "number" to 235.0)))
        assertFalse("official" in specialized.variables)
    }

    @Test
    fun `braces inside strings do not open when bodies`() {
        val rules = SelExpr.compile(
            """
            label 'Set {1}': official
            score: 1
            """.trimIndent(),
            vars.keys,
        )
        assertEquals(listOf("Set {1}"), rules.matchedLabels(mapOf("official" to true)))
    }

    @Test
    fun `a variable named when still parses as a bare rule`() {
        val rules = SelExpr.compile(
            "when == 5\n",
            setOf("when"),
        )
        assertEquals(1.0, rules.score(mapOf("when" to 5.0)), 0.0)
        assertEquals(0.0, rules.score(mapOf("when" to 4.0)), 0.0)
    }
}
