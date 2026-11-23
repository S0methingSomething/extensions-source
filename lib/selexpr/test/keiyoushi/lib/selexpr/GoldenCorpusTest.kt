package keiyoushi.lib.selexpr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Golden corpus: pairwise ranking and hide expectations for a representative chapter policy.
 *
 * Extending the corpus is intentionally mechanical:
 *  1. Add a [fixture] with the changed chapter data to [rankedPairs] (better first),
 *     [mustHide], or [mustNotHide].
 *  2. Run the test; a failure prints the full [Explanation] breakdown for both sides,
 *     so a regression can be read straight off the per-rule contributions.
 */
class GoldenCorpusTest {

    private val variables = mapOf(
        "group" to VariableType.STRING,
        "title" to VariableType.STRING,
        "official" to VariableType.BOOLEAN,
        "partial" to VariableType.BOOLEAN,
        "pages" to VariableType.NUMBER,
        "size" to VariableType.NUMBER,
        "width" to VariableType.NUMBER,
        "ageDays" to VariableType.NUMBER,
        "likes" to VariableType.NUMBER,
    )

    private val rules = SelExpr.compile(GOLDEN_RULES, variables)

    private data class Fixture(val name: String, val bindings: Map<String, Any?>)

    private data class UploadFixture(
        val name: String,
        val group: String = "Flame Scans",
        val title: String = "Chapter 5",
        val official: Boolean = false,
        val partial: Boolean = false,
        val pages: Double? = 20.0,
        val size: Double = 1.0,
        val width: Double = 1600.0,
        val ageDays: Double = 5.0,
        val likes: Double = 0.0,
    )

    /** Better fixture must strictly outrank the worse one. */
    private val rankedPairs = listOf(
        UploadFixture("official fresh upload", official = true, ageDays = 1.0, likes = 40.0) to
            UploadFixture("unofficial stale upload", group = "Some Random Group", ageDays = 200.0),
        UploadFixture("full upload") to UploadFixture("partial upload", partial = true),
        UploadFixture("high quality upload", width = 2400.0, size = 2.0) to
            UploadFixture("low quality upload", width = 700.0, size = 0.3),
        UploadFixture("liked upload", likes = 100.0) to UploadFixture("unliked upload"),
        UploadFixture("known group upload") to UploadFixture("junk group upload", group = "Slop Aggregator"),
        UploadFixture("official runt (runt veto allowed away)", official = true, pages = 6.0) to
            UploadFixture("unofficial runt", pages = 6.0),
    )

    private val mustHide = listOf(
        UploadFixture("empty upload", pages = null),
        UploadFixture("junk upload with ai title", group = "Slop Aggregator", title = "Chapter 5 AI Generated"),
    )

    private val mustNotHide = listOf(
        UploadFixture("vetoed junk upload stays visible", group = "Slop Aggregator"),
        UploadFixture("partial upload stays visible", partial = true),
        UploadFixture("official runt stays visible", official = true, pages = 6.0),
        UploadFixture("stale upload stays visible", ageDays = 200.0),
    )

    private fun UploadFixture.toFixture() = Fixture(
        name = name,
        bindings = mapOf(
            "group" to group,
            "title" to title,
            "official" to official,
            "partial" to partial,
            "pages" to pages,
            "size" to size,
            "width" to width,
            "ageDays" to ageDays,
            "likes" to likes,
        ),
    )

    @Test
    fun `clearly better chapters outrank clearly worse ones`() {
        rankedPairs.forEach { (betterInput, worseInput) ->
            val better = betterInput.toFixture()
            val worse = worseInput.toFixture()
            val betterScore = rules.score(better.bindings)
            val worseScore = rules.score(worse.bindings)
            if (betterScore <= worseScore) {
                fail(
                    buildString {
                        appendLine("'${better.name}' ($betterScore) must outrank '${worse.name}' ($worseScore)")
                        appendLine("=== better ===")
                        appendLine(breakdown(better))
                        appendLine("=== worse ===")
                        appendLine(breakdown(worse))
                    },
                )
            }
        }
    }

    @Test
    fun `must hide fixtures are hidden`() {
        mustHide.map { it.toFixture() }.forEach { fixture ->
            if (!rules.hides(fixture.bindings)) {
                fail("'${fixture.name}' must be hidden\n${breakdown(fixture)}")
            }
        }
    }

    @Test
    fun `must not hide fixtures stay visible with labels`() {
        mustNotHide.map { it.toFixture() }.forEach { fixture ->
            if (rules.hides(fixture.bindings)) {
                fail("'${fixture.name}' must stay visible\n${breakdown(fixture)}")
            }
        }
        val junk = mustNotHide.first { it.name == "vetoed junk upload stays visible" }.toFixture()
        assertEquals(listOf("Junk group"), rules.matchedLabels(junk.bindings))
        val stale = mustNotHide.first { it.name == "stale upload stays visible" }.toFixture()
        assertEquals(listOf("Stale"), rules.matchedLabels(stale.bindings))
        assertTrue(rules.hides(mustHide.first { it.name == "empty upload" }.toFixture().bindings))
    }

    /** Rule explanation rendered for failure messages. */
    private fun breakdown(fixture: Fixture): String = buildString {
        appendLine("fixture=${fixture.name}")
        val explanation = rules.explain(fixture.bindings)
        val tier = explanation.winningTier?.let { "${it.id ?: "tier"}(${it.weight})" } ?: "none"
        appendLine("score=${explanation.score} hidden=${explanation.hidden} winningTier=$tier")
        explanation.rules.forEach { trace ->
            val id = trace.id ?: "global"
            appendLine(
                "  ${trace.kind} id=$id contribution=${trace.contribution ?: 0.0} " +
                    "fired=${trace.fired} suppressed=${trace.suppressed}",
            )
        }
    }

    private companion object {
        /**
         * A representative chapter ranking policy touching the whole SelExpr surface:
         * candidates, lets, named and weighted scores, tiers, described vetoes, labels,
         * when gates, allow overrides, and the hasGroup/hasWord matchers.
         */
        val GOLDEN_RULES = """
            // Golden corpus policy.
            candidate: pages == null or pages > 0

            let likesScore = (likes ?? 0) / (likes + 15) * 8
            let quality = clamp(width ?? 1600, 700, 2400) / 100
            let bulk = (size ?? 1) * 20
            let freshness = 12 - clamp(ageDays ?? 30, 0, 10)

            score 'Quality': quality + bulk
            score 'Freshness': freshness
            score: likesScore
            15 'Official bonus': official

            tier(500, 'Official tier'): official
            tier(250, 'Mangadex tier'): includes(group, 'Mangadex')

            veto(400) 'Partial': partial
            veto(200, 'Runt') "tiny runt uploads": pages != null and pages < 8

            hide 'Empty': pages == null

            label 'Official': official
            label 'Stale': ageDays != null and ageDays > 120

            when hasGroup(group, 'slop aggregator') or includes(group, 'mtl') {
                veto(300) 'Junk tier': true
                hide 'Junk': hasWord(title, 'ai generated')
                label 'Junk group': true
            }

            when official {
                allow 'Runt': true
            }
        """.trimIndent()
    }
}
