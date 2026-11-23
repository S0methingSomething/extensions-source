package keiyoushi.lib.selexpr

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import java.util.Locale

/**
 * Multilayered adversarial scenarios: several engine features interacting in one
 * program (let chains × bounds × tiers × vetoes × matchers × frames × specialize).
 * Simple single-feature cases live in the other suites.
 */
class HardScenarioTest {

    private val defaultLocale = Locale.getDefault()

    @Before
    fun setTurkishLocale() {
        Locale.setDefault(Locale.forLanguageTag("tr-TR"))
    }

    @After
    fun restoreLocale() {
        Locale.setDefault(defaultLocale)
    }

    private val hostileVariables = mapOf(
        "group" to VariableType.STRING,
        "official" to VariableType.BOOLEAN,
        "partial" to VariableType.BOOLEAN,
        "isSlop" to VariableType.BOOLEAN,
        "likes" to VariableType.NUMBER,
        "width" to VariableType.NUMBER,
    )

    @Test
    fun `literal matcher plans spill across segments and survive mask cache eviction`() {
        val needles = (0 until 150).joinToString { "'n$it'" }
        val rules = SelExpr.compile(
            """
            let hits = includes(group, $needles)
            score: hits ? 1 : 0
            score: includes(group, 'n7', 'n77', 'other') ? 0.5 : 0
            """.trimIndent(),
            mapOf("group" to VariableType.STRING),
        )
        val frame = rules.newFrame()

        // 200 distinct texts force the per-matcher LRU (64 entries) to evict repeatedly.
        repeat(200) { i ->
            frame.set("group", "w$i")
            assertEquals("text w$i must not match", 0.0, rules.score(frame), 0.0)
        }

        frame.set("group", "q n77")
        assertEquals(1.5, rules.score(frame), 0.0)
        frame.set("group", "Q N77")
        assertEquals(1.5, rules.score(frame), 0.0)
        frame.set("group", "prefix n7 suffix")
        assertEquals(1.5, rules.score(frame), 0.0)
        frame.set("group", "the other one")
        assertEquals(0.5, rules.score(frame), 0.0)
        // Substring semantics: n777 contains both n7 and n77.
        frame.set("group", "n777")
        assertEquals(1.5, rules.score(frame), 0.0)
        frame.set("group", "w199")
        assertEquals(0.0, rules.score(frame), 0.0)
    }

    @Test
    fun `regex matches agrees between precompiled and computed patterns`() {
        val rules = SelExpr.compile(
            """
            score: matches(chapter, '/^v[0-9]+/i') ? 1 : 0
            score: matches(chapter, '/^b/m') ? 1 : 0
            score: matches(chapter, '/[+][+]/') ? 1 : 0
            score: matches(chapter, '/[.]5[0-9]*[1-9]/') ? 0.5 : 0
            """.trimIndent(),
            mapOf("chapter" to VariableType.STRING),
        )

        val cases = mapOf(
            "v10" to 1.0,
            "V3 FINAL" to 1.0,
            "av1" to 0.0,
            "a\nb" to 1.0,
            "C++ SF" to 1.0,
            "1.5" to 0.0,
            "1.51" to 0.5,
            "15" to 0.0,
            "1.50" to 0.0,
        )
        for ((chapter, expected) in cases) {
            assertEquals("chapter '$chapter'", expected, rules.score(mapOf("chapter" to chapter)), 0.0)
        }

        val error = assertThrows(Exception::class.java) {
            SelExpr.compile(
                """
                let pattern = '/[.]5/'
                score: matches(chapter, pattern) ? 1 : 0
                """.trimIndent(),
                mapOf("chapter" to VariableType.STRING),
            )
        }
        assertTrue(error.message!!.contains("matches() needs a quoted literal pattern"))
    }

    @Test
    fun `coalesce chains and division guards keep NaN out of scores`() {
        val rules = SelExpr.compile(
            """
            let safeInv = x != null and x != 0 ? 1 / x : 0
            score: safeInv + (ln(-1) ?? 5 ?? 7) + (5 / 0) + ((ln(-1)) > 1 ? 100 : 0) + ((ln(-1)) == (ln(-1)) ? 100 : 0) + ((ln(-1)) != (ln(-1)) ? 100 : 0)
            """.trimIndent(),
            mapOf("x" to VariableType.NUMBER),
        )

        // ln(-1) yields null (not NaN): 0.25 + 5 (null coalesced) + 0 (5/0 -> 0) + 0 (null>1) + 100 (null==null) + 0 (null!=null)
        assertEquals(105.25, rules.score(mapOf("x" to 4.0)), 0.0)
        // x=0: 1/0 -> 0 by the division guard.
        assertEquals(105.0, rules.score(mapOf("x" to 0.0)), 0.0)
        assertEquals(105.0, rules.score(mapOf("x" to null)), 0.0)
    }

    @Test
    fun `membership handles lists strings nulls and case folding`() {
        val rules = SelExpr.compile(
            """
            score: ('b' in ['a', 'B'] ? 1 : 0) + ('b' in 'abc' ? 1 : 0) + ('x' in null ? 1 : 0) + ('A' in preferredList ? 1 : 0)
            """.trimIndent(),
            mapOf("preferredList" to VariableType.STRING),
        )

        assertEquals(3.0, rules.score(mapOf("preferredList" to listOf("a"))), 0.0)
        assertEquals(2.0, rules.score(mapOf("preferredList" to listOf("zeta"))), 0.0)
        assertEquals(2.0, rules.score(mapOf("preferredList" to null)), 0.0)
    }

    @Test
    fun `unicode separators under turkish locale cannot break hasWord or norm`() {
        val rules = SelExpr.compile(
            """
            let n = norm(group)
            score: (n == 'k manga' ? 1 : 0) + (hasWord(group, 'k manga') ? 1 : 0) + (includes(group, 'ＳＮＯＷ') ? 1 : 0)
            """.trimIndent(),
            mapOf("group" to VariableType.STRING),
        )

        assertEquals(2.0, rules.score(mapOf("group" to "Ｋ－Ｍanga")), 0.0)
        assertEquals(2.0, rules.score(mapOf("group" to "K\u00A0Manga")), 0.0)
        assertEquals(2.0, rules.score(mapOf("group" to "K\u200BMANGA")), 0.0)
        // Token semantics: 'k manga' must not appear inside 'mangak'.
        assertEquals(1.0, rules.score(mapOf("group" to "KManga Ｓｎｏｗ")), 0.0)
        assertEquals(0.0, rules.score(mapOf("group" to "Dark Manga")), 0.0)
    }

    @Test
    fun `specialized labels likes and candidates compose with series constants`() {
        val rules = SelExpr.compile(
            """
            candidate: pages != null and pages > 0
            label 'Liked': likes != null and likes > 100
            label 'Official': official
            score: (official ? 10 : 0) + (likes ?? 0)
            """.trimIndent(),
            hostileVariables + mapOf("pages" to VariableType.NUMBER),
        )

        assertTrue(rules.scoreDependsOn("likes"))
        assertTrue(rules.labelDependsOn("likes"))
        assertEquals(setOf("pages", "likes", "official"), rules.variables)

        val specialized = rules.specialize(mapOf("official" to true))
        assertFalse("official" in specialized.variables)
        assertEquals(listOf("Liked", "Official"), specialized.labels)
        assertTrue(specialized.labelDependsOn("likes"))

        assertEquals(listOf("Liked", "Official"), specialized.matchedLabels(mapOf("likes" to 200.0, "pages" to 10.0)))
        // 'Official' folded to constant true by specialize, so it matches even without likes.
        assertEquals(listOf("Official"), specialized.matchedLabels(mapOf("likes" to null, "pages" to 10.0)))
        assertEquals(210.0, specialized.score(mapOf("likes" to 200.0, "pages" to 10.0)), 0.0)

        // Unspecialized keeps the label conditional on the official variable.
        assertEquals(listOf("Liked"), rules.matchedLabels(mapOf("official" to false, "likes" to 200.0, "pages" to 10.0)))
        assertEquals(listOf("Liked", "Official"), rules.matchedLabels(mapOf("official" to true, "likes" to 200.0, "pages" to 10.0)))
    }

    @Test
    fun `repeated rebinds of lazy branches match fresh frames bit for bit`() {
        val rules = SelExpr.compile(
            """
            let mode = level > 10 ? 'high' : 'low'
            score: (mode == 'high' ? level / 2 : level) + (includes(group, 'needle') ? 1 : 0) + (level ?? -1)
            """.trimIndent(),
            mapOf("level" to VariableType.NUMBER, "group" to VariableType.STRING),
        )
        val reused = rules.newFrame()
        val scenarios = listOf(
            20.0 to "needle",
            4.0 to "needle",
            null to "other",
            40.0 to "other",
            Double.NaN to "needle",
            15.0 to "NEEDLE",
        )

        for ((level, group) in scenarios) {
            reused.set("level", level)
            reused.set("group", group)
            val reusedResult = rules.eval(reused)

            val fresh = rules.newFrame()
            fresh.set("level", level)
            fresh.set("group", group)
            val freshResult = rules.eval(fresh)

            assertEquals(
                "level=${level ?: "null"} group=$group score diverged",
                freshResult.score.toRawBits(),
                reusedResult.score.toRawBits(),
            )
            assertEquals(freshResult.hides, reusedResult.hides)
        }
    }
}
