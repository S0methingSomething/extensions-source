package keiyoushi.lib.selexpr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class RuleExplainTest {

    private val vars = mapOf(
        "group" to VariableType.STRING,
        "official" to VariableType.BOOLEAN,
        "partial" to VariableType.BOOLEAN,
        "pages" to VariableType.NUMBER,
        "ageDays" to VariableType.NUMBER,
    )

    private fun frameOf(
        group: String = "Flame Scans",
        official: Boolean = false,
        partial: Boolean = false,
        pages: Double? = 20.0,
        ageDays: Double? = 10.0,
    ): Map<String, Any?> = mapOf(
        "group" to group,
        "official" to official,
        "partial" to partial,
        "pages" to pages,
        "ageDays" to ageDays,
    )

    @Test
    fun `anonymous rules still evaluate and trace with null metadata`() {
        val rules = SelExpr.compile(
            """
            score: 5
            10: pages > 10
            tier(100): official
            veto(30): partial
            hide: group == 'Junk'
            """.trimIndent(),
            vars.keys,
        )

        val bindings = frameOf(group = "Junk", official = true, partial = true, pages = 20.0)
        val explanation = rules.explain(bindings)

        assertEquals(rules.score(bindings), explanation.score, 0.0)
        assertEquals(5.0 + 10.0 + 100.0 - 30.0, explanation.score, 0.0)
        assertEquals(TierTrace(null, null, 100.0), explanation.winningTier)
        assertTrue(explanation.hidden)

        val kinds = explanation.rules.map { it.kind }
        assertEquals(listOf(RuleKind.SCORE, RuleKind.FIXED, RuleKind.TIER, RuleKind.VETO, RuleKind.HIDE), kinds)
        explanation.rules.forEach { trace ->
            assertNull(trace.id)
            assertNull(trace.description)
            assertFalse(trace.suppressed)
        }
        val (score, fixed, tier, veto, hide) = explanation.rules
        assertEquals(5.0, score.contribution!!, 0.0)
        assertTrue(score.fired)
        assertEquals(10.0, fixed.weight!!, 0.0)
        assertEquals(10.0, fixed.contribution!!, 0.0)
        assertEquals(100.0, tier.contribution!!, 0.0)
        assertEquals(-30.0, veto.weight!!, 0.0)
        assertEquals(-30.0, veto.contribution!!, 0.0)
        assertTrue(hide.fired)
        assertNull(hide.contribution)
    }

    @Test
    fun `ids and descriptions flow through every rule kind`() {
        val rules = SelExpr.compile(
            """
            score('base') "starting points": 5
            tier('elite', 2500) "elite tier": official
            veto('slop', 300) "slop penalty": partial
            hide('junk') "junk filter": group == 'Junk'
            candidate('has-pages') "needs pages": pages != null
            label 'Tagged': official
            """.trimIndent(),
            vars.keys,
        )

        val explanation = rules.explain(frameOf(group = "Junk", official = true, partial = true))

        assertEquals(2500.0 + 5.0 - 300.0, explanation.score, 0.0)
        assertTrue(explanation.hidden)
        assertTrue(explanation.candidate)
        assertEquals(listOf("Tagged"), explanation.labels)
        assertEquals(TierTrace("elite", "elite tier", 2500.0), explanation.winningTier)

        val byId = explanation.rules.associateBy { it.id }
        val base = byId.getValue("base")
        assertEquals(RuleKind.SCORE, base.kind)
        assertEquals("starting points", base.description)
        assertEquals(5.0, base.contribution!!, 0.0)
        val elite = byId.getValue("elite")
        assertEquals(RuleKind.TIER, elite.kind)
        assertEquals("elite tier", elite.description)
        assertEquals(2500.0, elite.weight!!, 0.0)
        assertEquals(2500.0, elite.contribution!!, 0.0)
        val slop = byId.getValue("slop")
        assertEquals(RuleKind.VETO, slop.kind)
        assertEquals("slop penalty", slop.description)
        assertEquals(-300.0, slop.weight!!, 0.0)
        assertEquals(-300.0, slop.contribution!!, 0.0)
        val junk = byId.getValue("junk")
        assertEquals(RuleKind.HIDE, junk.kind)
        assertEquals("junk filter", junk.description)
        assertTrue(junk.fired)
        val hasPages = byId.getValue("has-pages")
        assertEquals(RuleKind.CANDIDATE, hasPages.kind)
        assertTrue(hasPages.fired)
        val labelTrace = explanation.rules.last { it.kind == RuleKind.LABEL }
        assertEquals("Tagged", labelTrace.label)
        assertNull(labelTrace.id)
        assertTrue(labelTrace.fired)
    }

    @Test
    fun `legacy bare names and weight-first ids keep working`() {
        val rules = SelExpr.compile(
            """
            tier(100) 'Elite': official
            veto(50) 'Slop': partial
            veto(40, 'penalty') "extra penalty": pages == null
            """.trimIndent(),
            vars.keys,
        )

        val explanation = rules.explain(frameOf(official = true, partial = true))
        val byId = explanation.rules.associateBy { it.id }
        assertEquals(100.0, byId.getValue("Elite").weight!!, 0.0)
        assertEquals(-50.0, byId.getValue("Slop").weight!!, 0.0)
        assertEquals("extra penalty", byId.getValue("penalty").description)
        assertEquals(-40.0, byId.getValue("penalty").weight!!, 0.0)
        // allow references both the bare and the parenthesized id form alike.
        assertEquals(100.0 - 50.0, explanation.score, 0.0)
    }

    @Test
    fun `only the heaviest fired tier contributes and ties keep the first`() {
        val rules = SelExpr.compile(
            """
            tier(100) 'Low': official
            tier(2500) 'High': pages > 5
            tier(2500) 'High Tie': group != ''
            """.trimIndent(),
            vars.keys,
        )

        val explanation = rules.explain(frameOf(official = true, pages = 20.0))
        assertEquals(TierTrace("High", null, 2500.0), explanation.winningTier)
        assertEquals(2500.0, explanation.score, 0.0)
        val byId = explanation.rules.associateBy { it.id }
        assertTrue(byId.getValue("Low").fired)
        assertEquals(0.0, byId.getValue("Low").contribution!!, 0.0)
        assertTrue(byId.getValue("High").fired)
        assertEquals(2500.0, byId.getValue("High").contribution!!, 0.0)
        // Same weight as 'High': the earlier declaration wins, the tie stays at zero.
        assertTrue(byId.getValue("High Tie").fired)
        assertEquals(0.0, byId.getValue("High Tie").contribution!!, 0.0)

        val noneFired = rules.explain(frameOf(official = false, pages = 1.0, group = ""))
        assertNull(noneFired.winningTier)
        assertEquals(0.0, noneFired.score, 0.0)
    }

    @Test
    fun `allow overrides show up as suppressed rules`() {
        val rules = SelExpr.compile(
            """
            hide 'Stale': ageDays > 90
            score 'Base': 10
            15 'Bonus': pages > 10
            label 'Old': ageDays > 90

            when official {
                allow 'Stale': true
                allow 'Base': true
                allow 'Bonus': true
                allow 'Old': true
            }
            """.trimIndent(),
            vars.keys,
        )

        // With the gate open the allows suppress every matching rule.
        val suppressed = rules.explain(frameOf(official = true, ageDays = 100.0, pages = 20.0))
        assertFalse(suppressed.hidden)
        assertEquals(emptyList<String>(), suppressed.labels)
        assertEquals(0.0, suppressed.score, 0.0)
        val byId = suppressed.rules.associateBy { it.id }
        val stale = byId.getValue("Stale")
        assertFalse(stale.fired)
        assertTrue(stale.suppressed)
        val base = byId.getValue("Base")
        assertFalse(base.fired)
        assertEquals(0.0, base.contribution!!, 0.0)
        assertTrue(base.suppressed)
        val bonus = byId.getValue("Bonus")
        assertFalse(bonus.fired)
        assertTrue(bonus.suppressed)
        val old = suppressed.rules.last { it.kind == RuleKind.LABEL }
        assertFalse(old.fired)
        assertTrue(old.suppressed)

        // With the gate closed the allow conditions are gated out and the rules apply.
        val applied = rules.explain(frameOf(official = false, ageDays = 100.0, pages = 20.0))
        assertTrue(applied.hidden)
        assertEquals(listOf("Old"), applied.labels)
        assertEquals(25.0, applied.score, 0.0)
        val appliedById = applied.rules.associateBy { it.id }
        assertTrue(appliedById.getValue("Stale").fired)
        assertFalse(appliedById.getValue("Stale").suppressed)
        assertFalse(appliedById.getValue("Base").suppressed)
    }

    @Test
    fun `when gates report gated out rules as suppressed`() {
        val rules = SelExpr.compile(
            """
            when official {
                veto(500) 'Official Only': partial
                score 'Gate Bonus': 7
            }
            score: 1
            """.trimIndent(),
            vars.keys,
        )

        val gated = rules.explain(frameOf(official = false, partial = true))
        assertEquals(1.0, gated.score, 0.0)
        val byId = gated.rules.associateBy { it.id }
        val veto = byId.getValue("Official Only")
        assertFalse(veto.fired)
        assertTrue(veto.suppressed)
        val bonus = byId.getValue("Gate Bonus")
        assertFalse(bonus.fired)
        assertEquals(0.0, bonus.contribution!!, 0.0)
        assertTrue(bonus.suppressed)

        val open = rules.explain(frameOf(official = true, partial = true))
        assertEquals(1.0 + 7.0 - 500.0, open.score, 0.0)
        assertFalse(open.rules.associateBy { it.id }.getValue("Official Only").suppressed)
    }

    @Test
    fun `explain agrees with score hides candidates and matchedLabels across frames`() {
        val rules = SelExpr.compile(
            """
            candidate('has-pages'): pages != null
            score('base') "base": 5
            score('scaled'): pages == null ? 0.5 : pages / 4
            12 'Big': pages > 15
            tier(100) 'Elite': official
            tier(40) 'Mid': partial
            veto('slop', 300) "slop": partial and pages != null and pages < 15
            hide('junk') "junk": group == 'Junk'
            label 'Official': official
            label 'Aged': ageDays > 90
            """.trimIndent(),
            vars.keys,
        )

        val groups = listOf("Flame Scans", "Junk")
        val officials = listOf(true, false)
        val partials = listOf(true, false)
        val pagesValues = listOf(5.0, 20.0, null)
        val ages = listOf(10.0, 100.0)
        var checked = 0
        for (group in groups) {
            for (official in officials) {
                for (partial in partials) {
                    for (pages in pagesValues) {
                        for (ageDays in ages) {
                            val bindings = frameOf(
                                group = group,
                                official = official,
                                partial = partial,
                                pages = pages,
                                ageDays = ageDays,
                            )
                            val explanation = rules.explain(bindings)
                            assertEquals(rules.score(bindings), explanation.score, 0.0)
                            assertEquals(rules.hides(bindings), explanation.hidden)
                            assertEquals(rules.candidates(bindings), explanation.candidate)
                            assertEquals(rules.matchedLabels(bindings), explanation.labels)
                            checked++
                        }
                    }
                }
            }
        }
        assertEquals(48, checked)

        // NaN host data must not poison the explanation either; note the frame
        // reads NaN numerics as null, so `pages == null` sees the NaN case.
        val nanBindings = frameOf(pages = Double.NaN)
        val nanExplanation = rules.explain(nanBindings)
        assertEquals(rules.score(nanBindings), nanExplanation.score, 0.0)
        val scaled = nanExplanation.rules.first { it.id == "scaled" }
        assertEquals(0.5, scaled.contribution!!, 0.0)
        assertTrue(scaled.fired)
    }

    @Test
    fun `explain works without score rules and without tiers`() {
        val hideOnly = SelExpr.compile("hide: partial", vars.keys)
        val explanation = hideOnly.explain(frameOf(partial = true))
        assertEquals(0.0, explanation.score, 0.0)
        assertTrue(explanation.hidden)
        assertNull(explanation.winningTier)
        assertEquals(1, explanation.rules.size)
        assertEquals(RuleKind.HIDE, explanation.rules.single().kind)
    }

    @Test
    fun `metadata survives specialization`() {
        val rules = SelExpr.compile(
            """
            score('base') "starting points": 5
            tier('elite', 2500) "elite tier": official
            hide('stale') "stale": ageDays > 90

            when official {
                allow 'stale': true
                allow 'base': true
            }
            """.trimIndent(),
            vars.keys,
        )

        val specialized = rules.specialize(mapOf("official" to true))
        assertFalse("official" in specialized.variables)
        val explanation = specialized.explain(frameOf(ageDays = 100.0))
        // 'official' was folded to true, so the allow now suppresses unconditionally
        // and the top-level tier fires on its folded condition.
        assertFalse(explanation.hidden)
        assertEquals(2500.0, explanation.score, 0.0)
        assertEquals(TierTrace("elite", "elite tier", 2500.0), explanation.winningTier)
        val byId = explanation.rules.associateBy { it.id }
        val base = byId.getValue("base")
        assertEquals("starting points", base.description)
        assertFalse(base.fired)
        assertEquals(0.0, base.contribution!!, 0.0)
        assertTrue(base.suppressed)
        val elite = byId.getValue("elite")
        assertEquals("elite tier", elite.description)
        assertEquals(2500.0, elite.weight!!, 0.0)
        assertTrue(elite.fired)
        assertFalse(elite.suppressed)
        assertEquals(2500.0, elite.contribution!!, 0.0)
        val stale = byId.getValue("stale")
        assertFalse(stale.fired)
        assertTrue(stale.suppressed)

        val unspecialized = rules.specialize(emptyMap())
        val open = unspecialized.explain(frameOf(official = true, ageDays = 100.0))
        assertEquals(2500.0, open.score, 0.0)
        assertFalse(open.hidden)
        assertEquals(TierTrace("elite", "elite tier", 2500.0), open.winningTier)
    }

    @Test
    fun `metadata syntax errors are descriptive`() {
        val missingId = assertThrows(Exception::class.java) {
            SelExpr.compile("score(): 5", vars.keys)
        }
        assertEquals("line 1: Expected a quoted rule id after '('", missingId.message)

        val missingClose = assertThrows(Exception::class.java) {
            SelExpr.compile("score('id' + 5)", vars.keys)
        }
        assertEquals("line 1: Expected ')' after the rule id 'id'", missingClose.message)

        val blankId = assertThrows(Exception::class.java) {
            SelExpr.compile("hide(''): partial", vars.keys)
        }
        assertEquals("line 1: Rule name must not be blank", blankId.message)

        val missingWeight = assertThrows(Exception::class.java) {
            SelExpr.compile("tier('elite'): official", vars.keys)
        }
        assertEquals("line 1: 'tier' needs a numeric weight after the rule id 'elite'", missingWeight.message)

        val missingComma = assertThrows(Exception::class.java) {
            SelExpr.compile("veto('slop' 300): partial", vars.keys)
        }
        assertEquals("line 1: 'veto' needs a numeric weight after the rule id 'slop'", missingComma.message)

        val weightFirstMissingId = assertThrows(Exception::class.java) {
            SelExpr.compile("veto(300, 5): partial", vars.keys)
        }
        assertEquals("line 1: Expected a quoted rule id after ','", weightFirstMissingId.message)
    }
}
