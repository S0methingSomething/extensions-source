package keiyoushi.lib.selexpr

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Locale
import kotlin.random.Random

class AdversarialSelExprTest {

    private val defaultLocale = Locale.getDefault()

    private val variables = setOf(
        "group",
        "source",
        "official",
        "partial",
        "bad",
        "pages",
        "size",
        "likes",
        "ageDays",
        "preferredGroup",
        "preferredSource",
        "title",
        "year",
    )

    private val bucketVariables = setOf(
        "isDecimal",
        "parts",
        "fullExists",
        "fullSameGroup",
        "fullExistsAnyVolume",
        "fullPages",
        "decimalPagesSum",
        "isCleanBody",
    )

    @Before
    fun setTurkishLocale() {
        Locale.setDefault(Locale.forLanguageTag("tr-TR"))
    }

    @After
    fun restoreLocale() {
        Locale.setDefault(defaultLocale)
    }

    @Test
    fun `normalization strips Latin marks but preserves Japanese dakuten`() {
        assertTrue(normalizes("Traümerei", "traumerei"))
        assertTrue(normalizes("Danke fürs Lesen", "danke furs lesen"))
        assertFalse(normalizes("Danke fürs Lesen", "danke empire"))
        assertTrue(normalizes("Danke-Empire", "danke empire"))

        // NFC recomposition: a decomposed voiced mark normalizes to the canonical
        // composed katakana.
        assertTrue(normalizes("カ\u3099", "ガ"))
        assertFalse(normalizes("ガ", "カ"))
        assertNotEquals("カ", Values.normalize("ガ"))
    }

    @Test
    fun `normalization uses root casing and understands separator variants`() {
        assertTrue(normalizes("İMMORTAL UPDATES", "immortal updates"))
        assertTrue(normalizes("K\u00A0Manga", "k manga"))
        assertTrue(normalizes("K\u200BManga", "k manga"))
        assertTrue(normalizes("Ｋ－Ｍanga", "k manga"))
        assertTrue(normalizes("Ｋ　Ｍanga", "k manga"))
    }

    @Test
    fun `hasWord uses token boundaries and matches fullwidth separators`() {
        val rules = SelExpr.compile("hasWord(group, 'k manga')", variables)
        val empire = SelExpr.compile("hasWord(group, 'danke empire')", variables)

        assertEquals(0.0, rules.score(mapOf("group" to "Dark Manga")), 0.0)
        assertEquals(0.0, rules.score(mapOf("group" to "MangaK")), 0.0)
        assertEquals(0.0, rules.score(mapOf("group" to "K-MangaX")), 0.0)
        assertEquals(1.0, rules.score(mapOf("group" to "K-Manga")), 0.0)
        assertEquals(1.0, rules.score(mapOf("group" to "K\u00A0Manga")), 0.0)
        assertEquals(1.0, rules.score(mapOf("group" to "K\u200BManga")), 0.0)
        assertEquals(1.0, rules.score(mapOf("group" to "Ｋ－Ｍanga")), 0.0)

        assertEquals(0.0, empire.score(mapOf("group" to "Danke fürs Lesen")), 0.0)
        assertEquals(1.0, empire.score(mapOf("group" to "Danke-Empire")), 0.0)
    }

    @Test
    fun `hasWord never reads past the haystack on partial token overlaps`() {
        // 'Dark K' against 'k manga' indexed past a 2-token haystack (index: 2, size: 2)
        val kManga = SelExpr.compile("hasWord(group, 'k manga')", variables)
        assertEquals(0.0, kManga.score(mapOf("group" to "Dark K")), 0.0)
        assertEquals(1.0, kManga.score(mapOf("group" to "Z K Manga")), 0.0)

        val mangaPlus = SelExpr.compile("hasWord(group, 'manga plus')", variables)
        assertEquals(0.0, mangaPlus.score(mapOf("group" to "Plus Manga")), 0.0)

        val allAges = SelExpr.compile("hasWord(group, 'all ages')", variables)
        assertEquals(0.0, allAges.score(mapOf("group" to "For All")), 0.0)
    }

    @Test
    fun `guarded ratio and logarithm never evaluate invalid denominators`() {
        val rules = SelExpr.compile(
            """
            let safeRatio = (pages != null and pages > 0) ? (size ?? 0) / pages : -1
            score: (pages != null and pages > 0 and ln(pages) > 0) ? safeRatio * 10 : 0
            """.trimIndent(),
            variables,
        )

        assertEquals(0.0, rules.score(mapOf("pages" to null, "size" to 100.0)), 0.0)
        assertEquals(0.0, rules.score(mapOf("pages" to 0, "size" to 100.0)), 0.0)
        assertEquals(0.0, rules.score(mapOf("pages" to 1, "size" to 100.0)), 0.0)
        assertEquals(50.0, rules.score(mapOf("pages" to 2, "size" to 10.0)), 0.0)
    }

    @Test
    fun `reused frames invalidate memoized values before the next evaluation`() {
        val rules = SelExpr.compile(
            """
            score: pages * 2
            hide: partial
            score: likes
            """.trimIndent(),
            variables,
        )
        val reused = rules.newFrame()
        reused.set("pages", 2.0)
        reused.set("partial", false)
        reused.set("likes", 1.0)
        rules.eval(reused)

        reused.set("pages", 4.0)
        reused.set("partial", true)
        reused.set("likes", 3.0)
        val reusedResult = rules.eval(reused)

        val fresh = rules.newFrame()
        fresh.set("pages", 4.0)
        fresh.set("partial", true)
        fresh.set("likes", 3.0)
        val freshResult = rules.eval(fresh)

        assertEquals(freshResult.score.toRawBits(), reusedResult.score.toRawBits())
        assertEquals(freshResult.hides, reusedResult.hides)
    }

    @Test
    fun `specialization matches unspecialized evaluation for ten series and two hundred hostile uploads`() {
        val rules = SelExpr.compile(
            """
            let preferred = group == preferredGroup
            let officialBonus = official ? 10 : 0
            candidate: pages != null and pages > 0
            score: officialBonus + (pages != null and pages > 0 ? pages : 0)
            score: preferred ? 5 : 0
            tier(4): source == preferredSource
            tier(3): official
            veto(-1): partial and pages == null
            hide: partial and pages == null
            """.trimIndent(),
            variables,
        )
        val seriesContexts = List(10) { index ->
            mapOf(
                "title" to "Series $index",
                "year" to 2000 + index,
                "preferredGroup" to if (index % 2 == 0) "Kagane" else "Generic",
                "preferredSource" to if (index % 3 == 0) "kagane" else "mangadex",
            )
        }
        val random = Random(20_261_121)

        repeat(200) { iteration ->
            val upload = mapOf(
                "group" to listOf(null, "Kagane", "ＳｎｏｗＭＴＬ", "Kirei Cake").random(random),
                "source" to listOf(null, "kagane", "mangadex").random(random),
                "official" to random.nextBoolean(),
                "partial" to random.nextBoolean(),
                "pages" to listOf(null, 0, random.nextInt(1, 50)).random(random),
                "size" to listOf(null, 0.0, random.nextDouble(0.1, 30.0)).random(random),
                "likes" to random.nextInt(0, 5000),
                "ageDays" to random.nextDouble(-10.0, 1000.0),
            )
            val series = seriesContexts[iteration % seriesContexts.size]
            val specializedRules = rules.specialize(series)
            val specialized = specializedRules.eval(upload)
            val unspecialized = rules.eval(series + upload)

            assertEquals(
                "iteration $iteration specialized score differs",
                unspecialized.score.toRawBits(),
                specialized.score.toRawBits(),
            )
            assertEquals("iteration $iteration specialized hide differs", unspecialized.hides, specialized.hides)
            assertEquals(
                "iteration $iteration specialized candidate differs",
                rules.candidates(series + upload),
                specializedRules.candidates(upload),
            )
            assertTrue("iteration $iteration produced a non-finite score", specialized.score.isFinite())
        }
    }

    @Test
    fun `candidate variables expose only raw candidate dependencies`() {
        val rules = SelExpr.compile(
            """
            candidate: pages != null and pages > 0
            candidate: size == null or size >= 0
            score: likes
            """.trimIndent(),
            variables,
        )

        assertEquals(setOf("pages", "size"), rules.candidateVariables)
        assertEquals(setOf("likes", "pages", "size"), rules.variables)
    }

    @Test
    fun `candidate rules filter raw metadata without becoming hide or score rules`() {
        val rules = SelExpr.compile(
            """
            candidate: pages != null and pages > 0
            candidate: size == null or size >= 0
            hide: partial
            score: pages
            """.trimIndent(),
            variables,
        )
        val frame = rules.newFrame()
        frame.set("pages", 10.0)
        frame.set("size", 20.0)
        frame.set("partial", false)

        assertTrue(rules.candidates(frame))
        assertFalse("candidate rules must not hide items", rules.hides(frame))
        assertEquals(10.0, rules.score(frame), 0.0)

        frame.set("pages", 0.0)
        assertFalse(rules.candidates(frame))
        assertFalse(rules.hides(frame))
        assertEquals(0.0, rules.score(frame), 0.0)

        frame.set("partial", true)
        assertFalse(rules.candidates(frame))
        assertTrue("ordinary hide rules must remain independent", rules.hides(frame))
        assertEquals(0.0, rules.score(frame), 0.0)
    }

    @Test
    fun `candidate rules reject bucket derived dependencies at compile time`() {
        for (variable in bucketVariables) {
            val error = assertThrows(Exception::class.java) {
                SelExpr.compile("candidate: $variable == null", variables + bucketVariables)
            }
            assertTrue(error.message!!.contains("candidate"))
            assertTrue(error.message!!.contains(variable))
        }

        val boundError = assertThrows(Exception::class.java) {
            SelExpr.compile(
                "let pagesFromIndex = fullPages\ncandidate: pagesFromIndex == null",
                variables + bucketVariables,
            )
        }
        assertTrue(boundError.message!!.contains("fullPages"))

        val typeError = assertThrows(Exception::class.java) {
            SelExpr.compile("candidate: 10", variables)
        }
        assertTrue(typeError.message!!.contains("Boolean"))
    }

    @Test
    fun `highest matching tier wins while veto and ordinary score remain active`() {
        val rules = SelExpr.compile(
            """
            tier(4): official
            tier(3): partial
            veto(-1): bad
            score: pages
            """.trimIndent(),
            variables,
        )
        val bindings = mapOf("official" to true, "partial" to true, "bad" to true, "pages" to 2.0)

        assertEquals(5.0, rules.score(bindings), 0.0)
    }

    @Test
    fun `tier rules can depend on lexical bindings`() {
        val rules = SelExpr.compile(
            """
            let oneR0n = hasWord(group, '1r0n')
            tier(5): oneR0n and volume != null
            """.trimIndent(),
            mapOf("group" to VariableType.STRING, "volume" to VariableType.NUMBER),
        )

        assertEquals(5.0, rules.score(mapOf("group" to "1r0n", "volume" to 1.0)), 0.0)
        assertEquals(0.0, rules.score(mapOf("group" to "Official", "volume" to 1.0)), 0.0)
    }

    @Test
    fun `legacy hide comments fail with a hint while ordinary comments stay inert`() {
        val error = assertThrows(Exception::class.java) {
            SelExpr.compile("/* hide */ partial", variables)
        }
        assertTrue(error.message!!.contains("hide:"))

        val ordinary = SelExpr.compile("/* ordinary note */ 100: official", variables)
        assertEquals(100.0, ordinary.score(mapOf("official" to true)), 0.0)
        assertFalse(ordinary.hides(mapOf("official" to true)))

        val numericError = assertThrows(Exception::class.java) {
            SelExpr.compile("pages / 10", variables)
        }
        assertTrue(numericError.message!!.contains("score:"))

        val ambiguousBareVariable = assertThrows(Exception::class.java) {
            SelExpr.compile("pages", mapOf("pages" to VariableType.NUMBER))
        }
        assertTrue(ambiguousBareVariable.message!!.contains("score:"))
    }

    @Test
    fun `known boolean expressions resolve to a fixed score`() {
        val rules = SelExpr.compile(
            """
            let good = pages > 10 ? 1 : 0
            score: good
            """.trimIndent(),
            mapOf("pages" to VariableType.NUMBER),
        )
        val frame = rules.newFrame().apply { set("pages", 20.0) }

        assertEquals(1.0, rules.score(frame), 0.0)
    }

    @Test
    fun `known derived numeric equality resolves to a fixed score`() {
        val rules = SelExpr.compile(
            """
            let width = 1200
            let effectiveWidth = width > 0 ? width : 0
            score: effectiveWidth == 0 ? -12 : 2
            """.trimIndent(),
            emptyMap(),
        )

        assertEquals(2.0, rules.score(emptyMap()), 0.0)
    }

    @Test
    fun `known literal matching calls resolve to a fixed score`() {
        val rules = SelExpr.compile(
            """
            let isTcb = includes(group, 'TCB')
            let hasKManga = hasWord(group, 'k manga')
            score: (isTcb ? 1 : 0) + (hasKManga ? 1 : 0)
            """.trimIndent(),
            mapOf("group" to VariableType.STRING),
        )

        val matching = rules.newFrame().apply { set("group", "TCB K-Manga") }
        assertEquals(2.0, rules.score(matching), 0.0)

        val notMatching = rules.newFrame().apply { set("group", "Dark Manga") }
        assertEquals(0.0, rules.score(notMatching), 0.0)
    }

    @Test
    fun `known boolean alternatives resolve to a fixed score`() {
        val rules = SelExpr.compile(
            """
            let known = pages > 10 or size > 10
            score: known ? 1 : 0
            """.trimIndent(),
            mapOf("pages" to VariableType.NUMBER, "size" to VariableType.NUMBER),
        )
        val frame = rules.newFrame().apply { set("pages", 20.0) }

        assertEquals(1.0, rules.score(frame), 0.0)
    }

    private fun normalizes(value: String, expected: String): Boolean {
        val rules = SelExpr.compile("norm(group) == '$expected'", variables)
        return rules.score(mapOf("group" to value)) == 1.0
    }
}
