package eu.kanade.tachiyomi.extension.all.mangadotnet

import eu.kanade.tachiyomi.source.model.SChapter
import keiyoushi.lib.chapterpolicy.formatChapterLabels
import keiyoushi.lib.selexpr.SelExpr
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Locale
import kotlin.time.Clock
import kotlin.time.Instant

class ChapterRulesTest {

    private val defaultLocale = Locale.getDefault()

    @Before
    fun setTurkishLocale() {
        Locale.setDefault(Locale.forLanguageTag("tr-TR"))
    }

    @After
    fun restoreLocale() {
        Locale.setDefault(defaultLocale)
    }

    private class TestChapter : SChapter {
        override var url: String = ""
        override var name: String = ""
        override var chapter_number: Float = 0f
        override var scanlator: String? = null
        override var date_upload: Long = 0L
        override var memo: JsonObject = JsonObject(emptyMap())
    }

    private fun chapter(
        number: Float,
        scanlator: String?,
        id: String,
        dateUpload: Long = 0L,
    ) = TestChapter().apply {
        url = """{"id":"$id","source":"user","isVolume":false}"""
        name = "Chapter $number"
        chapter_number = number
        this.scanlator = scanlator
        date_upload = dateUpload
    }

    @Test
    fun `deduplicated chapters are returned`() {
        val other = chapter(1f, "Other", "other")
        val official = chapter(1f, "Official", "official")

        val result = selectFinalChapters(
            chapters = listOf(other, official),
            deduplicate = true,
            rules = null,
            title = "Series",
            preferredScanlators = listOf("Official"),
        )

        assertEquals(1, result.size)
        assertSame(official, result.single())
    }

    @Test
    fun `a uniquely highest rule score wins before scanlator priority`() {
        val official = chapter(1f, "Official", "official")
        val unofficial = chapter(1f, "Unofficial", "unofficial")
        val rules = SelExpr.compile(
            "score: scanlator == 'Unofficial' ? 10 : 0",
            RULE_VARIABLES,
        )

        val result = selectFinalChapters(
            chapters = listOf(official, unofficial),
            deduplicate = true,
            rules = rules,
            title = "Series",
            preferredScanlators = listOf("Official"),
        )

        assertSame(unofficial, result.single())
    }

    @Test
    fun `rule score ties fall back to preferred scanlator`() {
        val official = chapter(1f, "Official", "official")
        val other = chapter(1f, "Other", "other")
        val rules = SelExpr.compile("score: number", RULE_VARIABLES)

        val result = selectFinalChapters(
            chapters = listOf(other, official),
            deduplicate = true,
            rules = rules,
            title = "Series",
            preferredScanlators = listOf("Official"),
        )

        assertSame(official, result.single())
    }

    @Test
    fun `hide rules remove candidates before deduplication`() {
        val official = chapter(1f, "Official", "official")
        val other = chapter(1f, "Other", "other")
        val rules = SelExpr.compile("hide: scanlator == 'Official'", RULE_VARIABLES)

        val result = selectFinalChapters(
            chapters = listOf(official, other),
            deduplicate = true,
            rules = rules,
            title = "Series",
            preferredScanlators = listOf("Official"),
        )

        assertSame(other, result.single())
    }

    @Test
    fun `hide rules use shared bucket facts`() {
        val full = chapter(10f, "Official", "full")
        val part = chapter(10.1f, "Official", "part")
        val rules = SelExpr.compile(
            "hide: isDecimal and fullSameGroup and fullExistsAnyVolume",
            RULE_VARIABLES,
        )

        val result = selectFinalChapters(
            chapters = listOf(full, part),
            deduplicate = true,
            rules = rules,
            title = "Series",
            preferredScanlators = listOf("Official"),
        )

        assertSame(full, result.single())
    }

    @Test
    fun `series constants are specialized once per selection`() {
        val official = chapter(1f, "Official", "official")
        val unofficial = chapter(1f, "Unofficial", "unofficial")
        val rules = SelExpr.compile(
            "score: title == 'Target' and scanlator in preferredScanlators ? 10 : 0",
            RULE_VARIABLES,
        )

        val result = selectFinalChapters(
            chapters = listOf(official, unofficial),
            deduplicate = true,
            rules = rules,
            title = "Target",
            preferredScanlators = listOf("Unofficial"),
        )

        assertSame(unofficial, result.single())
    }

    @Test
    fun `scanlator placeholders are applied to the deduplicated result`() {
        val official = chapter(1f, "Official", "official")
        val other = chapter(1f, "Other", "other")
        val withoutScanlator = chapter(2f, null, "without-scanlator")

        val result = selectFinalChapters(
            chapters = listOf(official, other, withoutScanlator),
            deduplicate = true,
            rules = null,
            title = "Series",
            preferredScanlators = listOf("Official"),
        )

        assertEquals(2, result.size)
        assertEquals("\u200B", result.last().scanlator)
    }

    @Test
    fun `hidden snow mtl is removed and the highest score wins`() {
        val snow = chapter(1f, "SnowMTL", "snow")
        val official = chapter(1f, "Official", "official")
        val random = chapter(1f, "Random", "random")
        val rules = SelExpr.compile(
            """
                hide: scanlator == 'SnowMTL'
                score: scanlator == 'Official' ? 2000 : (scanlator == 'Random' ? 100 : 0)
            """.trimIndent(),
            RULE_VARIABLES,
        )

        val result = selectFinalChapters(
            chapters = listOf(snow, official, random),
            deduplicate = true,
            rules = rules,
            title = "Series",
            preferredScanlators = emptyList(),
        )

        assertSame(official, result.single())
    }

    @Test
    fun `equal scores use the preferred scanlator`() {
        val groupA = chapter(2f, "Group A", "group-a")
        val groupB = chapter(2f, "Group B", "group-b")
        val rules = SelExpr.compile("score: 500", RULE_VARIABLES)

        val result = selectFinalChapters(
            chapters = listOf(groupB, groupA),
            deduplicate = true,
            rules = rules,
            title = "Series",
            preferredScanlators = listOf("Group A"),
        )

        assertSame(groupA, result.single())
    }

    @Test
    fun `fractional age distinguishes a day zero speedscan`() {
        val now = Clock.System.now()
        val unvetted = chapter(3f, "Speedscan", "speedscan", now.toEpochMilliseconds() - 21_600_000L)
        val vetted = chapter(3f, "Vetted", "vetted", now.toEpochMilliseconds() - 129_600_000L)
        val rules = SelExpr.compile("score: ageDays < 1 ? -10 : 10", RULE_VARIABLES)

        val result = selectFinalChapters(
            chapters = listOf(unvetted, vetted),
            deduplicate = true,
            rules = rules,
            title = "Series",
            preferredScanlators = emptyList(),
            now = now,
        )

        assertSame(vetted, result.single())
    }

    @Test
    fun `ordinary comments are inert`() {
        val rules = SelExpr.compile(
            """
                // This is an ordinary comment.
                /* This is another ordinary comment. */
                score: number
            """.trimIndent(),
            RULE_VARIABLES,
        )

        assertTrue("number" in rules.variables)
    }

    @Test
    fun `label templates decorate the kept chapters`() {
        val now = Instant.parse("2024-01-01T00:00:00Z")
        val rules = SelExpr.compile(
            """
                label 'Official': scanlator == 'Official'
                label 'Stale': ageDays != null and ageDays > 30
                score: 1
            """.trimIndent(),
            RULE_VARIABLES,
        )
        val fresh = chapter(1f, "Official", "official", dateUpload = now.toEpochMilliseconds() - 60_000L)
        val stale = chapter(2f, "Other", "other", dateUpload = now.toEpochMilliseconds() - 90L * 86_400_000L)

        val result = selectFinalChapters(
            chapters = listOf(fresh, stale),
            deduplicate = true,
            rules = rules,
            title = "Series",
            preferredScanlators = emptyList(),
            labelTemplate = "[{labels}]",
            now = now,
        )

        assertEquals("Chapter 1.0 [Official]", fresh.name)
        assertEquals("Chapter 2.0 [Stale]", stale.name)
        assertEquals(2, result.size)
    }

    @Test
    fun `blank or empty label templates leave titles untouched`() {
        val now = Instant.parse("2024-01-01T00:00:00Z")
        val rules = SelExpr.compile("label 'Official': scanlator == 'Official'\nscore: 1", RULE_VARIABLES)
        val fresh = chapter(1f, "Official", "official", dateUpload = now.toEpochMilliseconds())

        selectFinalChapters(
            chapters = listOf(fresh),
            deduplicate = true,
            rules = rules,
            title = "Series",
            preferredScanlators = emptyList(),
            labelTemplate = "  ",
            now = now,
        )

        assertEquals("Chapter 1.0", fresh.name)
    }

    @Test
    fun `format chapter labels applies the template with all matched labels`() {
        assertEquals(
            "[Official Partial]",
            formatChapterLabels("[{labels}]", listOf("Official", "Partial")),
        )
        assertEquals("", formatChapterLabels("[{labels}]", emptyList()))
        assertEquals("", formatChapterLabels("   ", listOf("Official")))
    }

    @Test
    fun `group pages and partial aliases are bound for rules`() {
        val slow = chapter(1f, "Slow Scans", "slow")
        val fast = chapter(1f, "Fast", "fast")
        val rules = SelExpr.compile(
            "hide: partial\n" +
                "score: group == 'Slow Scans' ? 5 : 0\n" +
                "score: pages == null ? 0 : 2",
            RULE_VARIABLES,
        )

        val result = selectFinalChapters(
            chapters = listOf(fast, slow),
            deduplicate = true,
            rules = rules,
            title = "Series",
            // Fast outranks Slow in the fallback priority, so only the
            // group-alias score can make Slow win — proving the alias is bound.
            preferredScanlators = listOf("Fast"),
        )

        assertSame(slow, result.single())
    }

    @Test
    fun `chapter name groupRank and series constants bind for rules`() {
        val priority = chapter(1f, "Priority Scans", "prio")
        val other = chapter(1f, "Other Scans", "other")
        val rules = SelExpr.compile(
            "score: groupRank == 0 ? 5 : 0\n" +
                "score: chapter != null and includes(chapter, 'Chapter 1') ? 1 : 0\n" +
                "score: status == 'ongoing' ? 2 : 0\n" +
                "score: genres != null and includes(genres, 'Action') ? 1 : 0",
            RULE_VARIABLES,
        )

        val result = selectFinalChapters(
            chapters = listOf(other, priority),
            deduplicate = true,
            rules = rules,
            title = "Series",
            preferredScanlators = listOf("Priority Scans"),
            seriesConstants = mapOf(
                "status" to "ongoing",
                "genres" to "Action, Adventure",
            ),
        )

        // groupRank 0 (priority list) + chapter name + status + genres all fire
        // for the Priority Scans upload only.
        assertSame(priority, result.single())
    }

    @Test
    fun `ported toonkotsu stubs stay null instead of throwing`() {
        val upload = chapter(1f, "Some Scans", "some")
        val rules = SelExpr.compile(
            "candidate: true\n" +
                "score: (size ?? 0) + (width ?? 0) + (likes ?? 0) + (volume ?? 0)\n" +
                "hide: isAlt\n" +
                "label 'Alt': isAlt\n" +
                "score: slug == null ? 1 : 0",
            RULE_VARIABLES,
        )

        val result = selectFinalChapters(
            chapters = listOf(upload),
            deduplicate = true,
            rules = rules,
            title = "Series",
            preferredScanlators = listOf("Some Scans"),
        )

        assertEquals(1, result.size)
        assertTrue(result.contains(upload))
    }
}
