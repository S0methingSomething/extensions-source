package eu.kanade.tachiyomi.extension.all.mangadotnet

import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.UpdateStrategy
import keiyoushi.lib.chapterpolicy.formatChapterLabels
import keiyoushi.lib.selexpr.Rules
import keiyoushi.lib.selexpr.SelExpr
import keiyoushi.lib.selexpr.SelExprException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.addSingletonFactory
import java.util.Locale
import kotlin.time.Clock
import kotlin.time.Instant

class ChapterRulesTest {

    companion object {
        init {
            Injekt.addSingletonFactory {
                Json {
                    ignoreUnknownKeys = true
                    explicitNulls = false
                }
            }
        }
    }

    private val defaultLocale = Locale.getDefault()

    @Before
    fun setTurkishLocale() {
        Locale.setDefault(Locale.forLanguageTag("tr-TR"))
    }

    @After
    fun restoreLocale() {
        Locale.setDefault(defaultLocale)
    }

    private class TestManga : SManga {
        override var url: String = ""
        override var title: String = ""
        override var artist: String? = null
        override var author: String? = null
        override var description: String? = null
        override var genre: String? = null
        override var status: Int = SManga.UNKNOWN
        override var thumbnail_url: String? = null
        override var initialized: Boolean = false
        override var update_strategy: UpdateStrategy = UpdateStrategy.ALWAYS_UPDATE
        override var memo: JsonObject = JsonObject(emptyMap())
    }

    private class TestChapter : SChapter {
        override var url: String = ""
        override var name: String = ""
        override var date_upload: Long = 0L
        override var chapter_number: Float = 0f
        override var scanlator: String? = null
        override var memo: JsonObject = JsonObject(emptyMap())
    }

    private fun selectChapters(
        uploads: List<MangaDotUpload>,
        deduplicate: Boolean,
        rules: Rules?,
        title: String,
        preferredScanlators: List<String>,
        labelTemplate: String = "",
        now: Instant = Clock.System.now(),
        seriesConstants: Map<String, Any?> = emptyMap(),
    ): List<SChapter> = selectFinalChapters(
        uploads = uploads,
        deduplicate = deduplicate,
        rules = rules,
        title = title,
        preferredScanlators = preferredScanlators,
        labelTemplate = labelTemplate,
        now = now,
        seriesConstants = seriesConstants,
        chapterFactory = ::TestChapter,
    )

    private fun upload(
        number: Float?,
        scanlator: String?,
        id: String,
        dateUpload: Long = 0L,
        volume: Float? = null,
        pageCount: Int? = null,
        source: String = "user",
        isVolume: Boolean = false,
        groups: List<String> = listOfNotNull(scanlator),
    ) = MangaDotUpload(
        id = id,
        source = source,
        isVolume = isVolume,
        number = number,
        volume = volume,
        displayName = if (isVolume) {
            "Volume ${(volume ?: 0f).toString().removeSuffix(".0")}"
        } else {
            "Chapter ${(number ?: 0f).toString().removeSuffix(".0")}"
        },
        groupNames = groups,
        uploadedAtMillis = dateUpload,
        pageCount = pageCount,
    )

    @Test
    fun `deduplicated chapters are returned`() {
        val other = upload(1f, "Other", "other")
        val official = upload(1f, "Official", "official")

        val result = selectChapters(
            uploads = listOf(other, official),
            deduplicate = true,
            rules = null,
            title = "Series",
            preferredScanlators = listOf("Official"),
        )

        assertEquals(1, result.size)
        assertEquals("Official", result.single().scanlator)
    }

    @Test
    fun `a uniquely highest rule score wins before scanlator priority`() {
        val official = upload(1f, "Official", "official")
        val unofficial = upload(1f, "Unofficial", "unofficial")
        val rules = SelExpr.compile(
            "score: scanlator == 'Unofficial' ? 10 : 0",
            CHAPTER_RULE_VARIABLES,
        )

        val result = selectChapters(
            uploads = listOf(official, unofficial),
            deduplicate = true,
            rules = rules,
            title = "Series",
            preferredScanlators = listOf("Official"),
        )

        assertEquals("Unofficial", result.single().scanlator)
    }

    @Test
    fun `tied top scores break ties only among top-scoring uploads`() {
        val lowOfficial = upload(1f, "Official", "official")
        val tiedB = upload(1f, "Group B", "b")
        val tiedA = upload(1f, "Group A", "a")
        val rules = SelExpr.compile(
            """
                score: scanlator == 'Official' ? -500 : 100
            """.trimIndent(),
            CHAPTER_RULE_VARIABLES,
        )

        val result = selectChapters(
            uploads = listOf(lowOfficial, tiedB, tiedA),
            deduplicate = true,
            rules = rules,
            title = "Series",
            preferredScanlators = listOf("Official", "Group A", "Group B"),
        )

        assertEquals("Group A", result.single().scanlator)
    }

    @Test
    fun `hide candidate and label rules apply even when deduplicate is false`() {
        val hidden = upload(1f, "SnowMTL", "snow")
        val filtered = upload(2f, "Bad", "bad", pageCount = 1)
        val keptOfficial = upload(1f, "Official", "official", pageCount = 20)
        val keptAlt = upload(1f, "Other", "other", pageCount = 20)
        val rules = SelExpr.compile(
            """
                candidate: pages == null or pages >= 5
                hide: scanlator == 'SnowMTL'
                label 'Official': scanlator == 'Official'
            """.trimIndent(),
            CHAPTER_RULE_VARIABLES,
        )

        val result = selectChapters(
            uploads = listOf(hidden, filtered, keptOfficial, keptAlt),
            deduplicate = false,
            rules = rules,
            title = "Series",
            preferredScanlators = emptyList(),
            labelTemplate = "[{labels}]",
        )

        assertEquals(2, result.size)
        assertEquals("Chapter 1 [Official]", result[0].name)
        assertEquals("Chapter 1", result[1].name)
    }

    @Test
    fun `null or empty genres from browse SManga never throw SelExprException`() {
        val browseManga = TestManga().apply {
            url = "42"
            title = "Fresh Browse Entry"
            genre = null
            status = SManga.UNKNOWN
        }
        val upload = upload(1f, "Official", "official")
        val rules = SelExpr.compile(
            """
                let isRomance = includes(genres, 'romance') and includes(genres, 'erotica')
                hide: isRomance and status == 'ongoing' and type == 'Manhwa'
                score: (year ?? 0) >= 2020 ? 10 : 0
                score: originalLanguage == 'ko' ? 5 : 0
                score: seriesSlug != null ? 1 : 0
            """.trimIndent(),
            CHAPTER_RULE_VARIABLES,
        )

        val result = selectChapters(
            uploads = listOf(upload),
            deduplicate = true,
            rules = rules,
            title = browseManga.title,
            preferredScanlators = emptyList(),
            seriesConstants = seriesScoringContext(browseManga),
        )

        assertEquals(1, result.size)
        assertEquals("Official", result.single().scanlator)
    }

    @Test
    fun `Manga dto scoringContext binds genres as a list alongside series metadata`() {
        val manga = Manga(
            id = 99,
            title = "Sample Series",
            genres = listOf("Romance", "Drama"),
            tags = listOf(
                TagCategory(
                    category = "Theme",
                    tags = listOf(TagItem(name = "Erotica")),
                ),
            ),
            status = "Ongoing",
            origin = "KR",
            year = 2024,
        )
        val first = upload(1f, "First", "first")
        val second = upload(1f, "Second", "second")
        val rules = SelExpr.compile(
            """
                let hit = includes(genres, 'romance') and includes(genres, 'erotica')
                score: hit and type == 'Manhwa' and originalLanguage == 'ko' and year == 2024 and status == 'ongoing' and seriesSlug == '99' ? (scanlator == 'Second' ? 50 : 0) : 0
            """.trimIndent(),
            CHAPTER_RULE_VARIABLES,
        )

        val result = selectChapters(
            uploads = listOf(first, second),
            deduplicate = true,
            rules = rules,
            title = "Sample Series",
            preferredScanlators = listOf("First"),
            seriesConstants = manga.scoringContext(showTags = true),
        )

        assertEquals("Second", result.single().scanlator)
    }

    @Test
    fun `volume metadata distinguishes volume-local fullExists from fullExistsAnyVolume`() {
        val fullVol1 = upload(10f, "Group A", "full-v1", volume = 1f)
        val partVol2 = upload(10.1f, "Group B", "part-v2", volume = 2f)
        val rules = SelExpr.compile(
            """
                score: 0
                label 'Local': fullExists
                label 'CrossVol': not fullExists and fullExistsAnyVolume
            """.trimIndent(),
            CHAPTER_RULE_VARIABLES,
        )

        val result = selectChapters(
            uploads = listOf(fullVol1, partVol2),
            deduplicate = false,
            rules = rules,
            title = "Series",
            preferredScanlators = emptyList(),
            labelTemplate = "[{labels}]",
        )

        assertEquals("Chapter 10 [Local]", result[0].name)
        assertEquals("Chapter 10.1 [CrossVol]", result[1].name)
    }

    @Test
    fun `multi-group chapters support hasGroup exact groupRank and bullet display`() {
        val collab = Chapter(
            id = 1,
            number = 1f,
            name = "Start",
            groups = listOf(Group(1, "Alpha Scans"), Group(2, "Beta Team")),
        ).toUpload()
        val falsePrefix = Chapter(
            id = 2,
            number = 1f,
            name = "Start",
            scanlator = "Alpha Scans Extended",
        ).toUpload()
        val rules = SelExpr.compile(
            """
                score: hasGroup(group, 'Alpha') and groupRank == 0 ? 10 : 0
            """.trimIndent(),
            CHAPTER_RULE_VARIABLES,
        )

        val result = selectChapters(
            uploads = listOf(falsePrefix, collab),
            deduplicate = true,
            rules = rules,
            title = "Series",
            preferredScanlators = listOf("Alpha Scans"),
        )

        assertEquals("Alpha Scans • Beta Team", result.single().scanlator)
    }

    @Test
    fun `hide rules use shared bucket facts`() {
        val full = upload(10f, "Official", "full", volume = 1f)
        val part = upload(10.1f, "Official", "part", volume = 1f)
        val rules = SelExpr.compile(
            "hide: isDecimal and fullSameGroup and fullExistsAnyVolume",
            CHAPTER_RULE_VARIABLES,
        )

        val result = selectChapters(
            uploads = listOf(full, part),
            deduplicate = true,
            rules = rules,
            title = "Series",
            preferredScanlators = listOf("Official"),
        )

        assertEquals(1, result.size)
        assertEquals("Chapter 10", result.single().name)
    }

    @Test
    fun `scanlator placeholders are applied to the deduplicated result`() {
        val official = upload(1f, "Official", "official")
        val other = upload(1f, "Other", "other")
        val withoutScanlator = upload(2f, null, "without-scanlator")

        val result = selectChapters(
            uploads = listOf(official, other, withoutScanlator),
            deduplicate = true,
            rules = null,
            title = "Series",
            preferredScanlators = listOf("Official"),
        )

        assertEquals(2, result.size)
        assertEquals("\u200B", result.last().scanlator)
    }

    @Test
    fun `fractional age distinguishes a day zero speedscan`() {
        val now = Clock.System.now()
        val unvetted = upload(3f, "Speedscan", "speedscan", now.toEpochMilliseconds() - 21_600_000L)
        val vetted = upload(3f, "Vetted", "vetted", now.toEpochMilliseconds() - 129_600_000L)
        val rules = SelExpr.compile("score: ageDays < 1 ? -10 : 10", CHAPTER_RULE_VARIABLES)

        val result = selectChapters(
            uploads = listOf(unvetted, vetted),
            deduplicate = true,
            rules = rules,
            title = "Series",
            preferredScanlators = emptyList(),
            now = now,
        )

        assertEquals("Vetted", result.single().scanlator)
    }

    @Test
    fun `typed variables reject type errors at compile time`() {
        assertThrows(SelExprException::class.java) {
            SelExpr.compile("score: group", CHAPTER_RULE_VARIABLES)
        }
        assertThrows(SelExprException::class.java) {
            SelExpr.compile("score: genres", CHAPTER_RULE_VARIABLES)
        }
        assertThrows(SelExprException::class.java) {
            SelExpr.compile("score: isAlt", CHAPTER_RULE_VARIABLES)
        }
        assertThrows(SelExprException::class.java) {
            SelExpr.compile("hide: pages", CHAPTER_RULE_VARIABLES)
        }
    }

    @Test
    fun `format chapter labels applies template and handles blanks`() {
        assertEquals(
            "[Official Partial]",
            formatChapterLabels("[{labels}]", listOf("Official", "Partial")),
        )
        assertEquals("", formatChapterLabels("[{labels}]", emptyList()))
        assertEquals("", formatChapterLabels("   ", listOf("Official")))
    }

    @Test
    fun `volumes stay unmerged when deduplicating chapters`() {
        val vol1 = Volume(id = 10, volume = 1f, scanlator = "Official").toUpload()
        val vol2 = Volume(id = 11, volume = 2f, scanlator = "Official").toUpload()

        val result = selectChapters(
            uploads = listOf(vol1, vol2),
            deduplicate = true,
            rules = null,
            title = "Series",
            preferredScanlators = emptyList(),
        )

        assertEquals(2, result.size)
        assertFalse(result[0].url == result[1].url)
        assertTrue(result[0].name == "Volume 1")
        assertTrue(result[1].name == "Volume 2")
    }

    @Test
    fun `series baselines and fractional helpers work on mangadot uploads`() {
        val rules = SelExpr.compile(
            """
            let isBareDec = isDecimal and frac(number) >= 0.1 and not hasWord(chapter, 'extra', 'omake') and not hasPrevChapter and not hasNextChapter
            hide 'bare-orphan-decimal': isBareDec
            score: (seriesChapterCount * 10) + (seriesMedianPages ?? 0) + (hasCompact(scanlator, 'yenpress') ? 500 : 0) + (hasWord(genres, 'action') ? 50 : 0)
            """.trimIndent(),
            CHAPTER_RULE_VARIABLES,
        )
        val full1 = Chapter(id = 1, number = 1f, scanlator = "Yen-Press", pageCount = 20).toUpload()
        val orphanDec = Chapter(id = 2, number = 5.10f, name = "", scanlator = "Unknown", pageCount = 4).toUpload()
        val full1Alt = Chapter(id = 3, number = 1f, scanlator = "Other", pageCount = 10).toUpload()

        val result = selectChapters(
            uploads = listOf(full1, orphanDec, full1Alt),
            deduplicate = true,
            rules = rules,
            title = "Series",
            preferredScanlators = emptyList(),
            seriesConstants = mapOf("genres" to listOf("Action")),
        )

        assertEquals(1, result.size)
        assertEquals("Yen-Press", result.single().scanlator)
    }

    @Test
    fun `manga scoring context exposes typed genres metadata and handles showTags toggle`() {
        val manga = Manga(
            id = 42,
            title = "Test Series",
            genres = listOf("Action", "Drama"),
            tags = listOf(
                TagCategory(category = "Format", tags = listOf(TagItem(name = "Long Strip"), TagItem(name = "4-Koma"))),
            ),
            status = "Completed",
            origin = "KR",
            year = 2021,
        )
        val withTags = manga.scoringContext(showTags = true)
        assertEquals(listOf("Action", "Drama", "4-Koma", "Long Strip"), withTags["genres"])
        assertEquals("Manhwa", withTags["type"])
        assertEquals("ko", withTags["originalLanguage"])
        assertEquals("completed", withTags["status"])
        assertEquals(2021, withTags["year"])
        assertEquals("42", withTags["seriesSlug"])

        val withoutTags = manga.scoringContext(showTags = false)
        assertEquals(listOf("Action", "Drama"), withoutTags["genres"])
    }

    @Test
    fun `portable toonkotsu-style multi-stage policy evaluates in both all and deduplicate modes`() {
        val portablePolicy = SelExpr.compile(
            """
            candidate: pages == null or pages > 0
            let hasGenres = not empty(genres)
            let isSplit = isDecimal and frac(number) > 0 and fullExists and between(parts, 2, 6)
            hide 'split': isSplit
            tier('official', 4000): hasCompact(group, 'vizmedia') or hasWord(scanlator, 'manga plus')
            veto('tiny-anon', 500): (group == '' or group == 'Unknown') and pages != null and pages < 5
            score('meta'): (hasGenres and hasWord(genres, 'long strip') ? 20 : 0) + len(genres) + (seriesMedianPages ?? 0)
            label 'Official': hasCompact(group, 'vizmedia') or hasWord(scanlator, 'manga plus')
            """.trimIndent(),
            CHAPTER_RULE_VARIABLES,
        )
        val vizFull = Chapter(id = 1, number = 10f, scanlator = "VIZ Media", pageCount = 20).toUpload()
        val split1 = Chapter(id = 2, number = 10.1f, scanlator = "Anon", pageCount = 10).toUpload()
        val split2 = Chapter(id = 3, number = 10.2f, scanlator = "Anon", pageCount = 10).toUpload()
        val anonFull = Chapter(id = 4, number = 10f, scanlator = "Unknown", pageCount = 4).toUpload()
        val context = mapOf("genres" to listOf("Action", "Long Strip"))

        // All-uploads mode still enforces hide/candidate/labels and preserves non-hidden uploads.
        val allMode = selectChapters(
            uploads = listOf(vizFull, split1, split2, anonFull),
            deduplicate = false,
            rules = portablePolicy,
            title = "Series",
            preferredScanlators = emptyList(),
            seriesConstants = context,
            labelTemplate = "[{labels}]",
        )
        assertEquals(2, allMode.size)
        assertTrue(allMode.any { it.scanlator == "VIZ Media" && it.name.endsWith("[Official]") })
        assertTrue(allMode.any { it.scanlator == "Unknown" })

        // Deduplicate mode picks VIZ Media over Unknown for chapter 10.
        val dedupMode = selectChapters(
            uploads = listOf(vizFull, split1, split2, anonFull),
            deduplicate = true,
            rules = portablePolicy,
            title = "Series",
            preferredScanlators = emptyList(),
            seriesConstants = context,
            labelTemplate = "[{labels}]",
        )
        assertEquals(1, dedupMode.size)
        assertEquals("VIZ Media", dedupMode.single().scanlator)
        assertTrue(dedupMode.single().name.endsWith("[Official]"))
    }
}
