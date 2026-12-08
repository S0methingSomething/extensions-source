package eu.kanade.tachiyomi.extension.all.mangadotnet

import keiyoushi.lib.chapterpolicy.formatChapterLabels
import keiyoushi.lib.chapterpolicy.PolicyLinks
import keiyoushi.lib.selexpr.CompiledRulesCache
import keiyoushi.lib.selexpr.Rules
import keiyoushi.lib.selexpr.SelExpr
import keiyoushi.lib.selexpr.SelExprException
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.utils.parseAs
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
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

    private fun selectChapters(
        uploads: List<MangaDotUpload>,
        rules: Rules?,
        title: String,
        preferredScanlators: List<String>,
        labelTemplate: String = "",
        now: Instant = Clock.System.now(),
        seriesConstants: Map<String, Any?> = emptyMap(),
    ): List<SChapter> = selectFinalChapters(
        uploads = uploads,
        rules = rules,
        title = title,
        preferredScanlators = preferredScanlators,
        labelTemplate = labelTemplate,
        now = now,
        seriesConstants = seriesConstants,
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
    fun `linked fragments use MangaDot source fields without merging volumes`() = runTest {
        val cache = CompiledRulesCache(CHAPTER_RULE_VARIABLES)
        val linked = PolicyLinks(cache).refresh(
            "https://example.com/constants.sel\nhttps://example.com/selection.sel",
            { url ->
                if (url.endsWith("constants.sel")) {
                    "let chosenSource = 'user'"
                } else {
                    """
                        dedup: !isVolume
                        score: source == chosenSource ? 10 : 0
                        label 'Chosen': source == chosenSource
                    """.trimIndent()
                }
            },
            {},
        )
        val result = selectChapters(
            uploads = listOf(
                upload(1f, "Official", "mirror", source = "mirror"),
                upload(1f, "Other", "user", source = "user"),
                upload(null, "Official", "volume", volume = 1f, isVolume = true),
            ),
            rules = cache.getOrCompile(linked.source),
            title = "Series",
            preferredScanlators = listOf("Official"),
            labelTemplate = "[{labels}]",
        )
        assertEquals(2, result.size)
        assertEquals("Other", result.first().scanlator)
        assertTrue(result.first().name.contains("[Chosen]"))
        assertTrue(result.last().url.parseAs<ChapterUrl>().isVolume)
    }

    @Test
    fun `blank default does not deduplicate chapters or volumes`() {
        val uploads = listOf(
            upload(1f, "Official", "official"),
            upload(1f, "Other", "other"),
            upload(null, "Official", "volume", volume = 1f, isVolume = true),
        )
        val result = selectChapters(uploads, null, "Series", listOf("Official"))
        assertEquals(3, result.size)
        assertEquals(listOf("Official", "Other", "Official"), result.map { it.scanlator })
    }

    @Test
    fun `deduplicated chapters are returned when dedup rule is present`() {
        val other = upload(1f, "Other", "other")
        val official = upload(1f, "Official", "official")
        val rules = SelExpr.compile("dedup: !isVolume", CHAPTER_RULE_VARIABLES)

        val result = selectChapters(
            uploads = listOf(other, official),
            rules = rules,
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
            """
                dedup: !isVolume
                score: scanlator == 'Unofficial' ? 10 : 0
            """.trimIndent(),
            CHAPTER_RULE_VARIABLES,
        )

        val result = selectChapters(
            uploads = listOf(official, unofficial),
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
                dedup: !isVolume
                score: scanlator == 'Official' ? -500 : 100
            """.trimIndent(),
            CHAPTER_RULE_VARIABLES,
        )

        val result = selectChapters(
            uploads = listOf(lowOfficial, tiedB, tiedA),
            rules = rules,
            title = "Series",
            preferredScanlators = listOf("Official", "Group A", "Group B"),
        )

        assertEquals("Group A", result.single().scanlator)
    }

    @Test
    fun `hide candidate and label rules apply without dedup`() {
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
        val browseManga = SManga("", "").apply {
            url = "42"
            title = "Fresh Browse Entry"
            genre = null
            status = SManga.Status.UNKNOWN
        }
        val upload = upload(1f, "Official", "official")
        val rules = SelExpr.compile(
            """
                dedup: !isVolume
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
                dedup: !isVolume
                let hit = includes(genres, 'romance') and includes(genres, 'erotica')
                score: hit and type == 'Manhwa' and originalLanguage == 'ko' and year == 2024 and status == 'ongoing' and seriesSlug == '99' ? (scanlator == 'Second' ? 50 : 0) : 0
            """.trimIndent(),
            CHAPTER_RULE_VARIABLES,
        )

        val result = selectChapters(
            uploads = listOf(first, second),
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
                dedup: !isVolume
                score: hasGroup(group, 'Alpha') and groupRank == 0 ? 10 : 0
            """.trimIndent(),
            CHAPTER_RULE_VARIABLES,
        )

        val result = selectChapters(
            uploads = listOf(falsePrefix, collab),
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
            """
                dedup: !isVolume
                hide: isDecimal and fullSameGroup and fullExistsAnyVolume
            """.trimIndent(),
            CHAPTER_RULE_VARIABLES,
        )

        val result = selectChapters(
            uploads = listOf(full, part),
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
        val rules = SelExpr.compile("dedup: !isVolume", CHAPTER_RULE_VARIABLES)

        val result = selectChapters(
            uploads = listOf(official, other, withoutScanlator),
            rules = rules,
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
        val rules = SelExpr.compile(
            """
                dedup: !isVolume
                score: ageDays < 1 ? -10 : 10
            """.trimIndent(),
            CHAPTER_RULE_VARIABLES,
        )

        val result = selectChapters(
            uploads = listOf(unvetted, vetted),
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
        val vol2 = Volume(id = 11, volume = 1f, scanlator = "Official").toUpload()
        val rules = SelExpr.compile("dedup: true", CHAPTER_RULE_VARIABLES)

        val result = selectChapters(
            uploads = listOf(vol1, vol2),
            rules = rules,
            title = "Series",
            preferredScanlators = emptyList(),
        )

        assertEquals(2, result.size)
        assertFalse(result[0].url == result[1].url)
        assertTrue(result[0].name == "Volume 1")
        assertTrue(result[1].name == "Volume 1")

        // Explicit dedupKey merges volumes when requested by the policy.
        val mergeVolRules = SelExpr.compile(
            """
            dedup: isVolume
            dedupKey: volume
            """.trimIndent(),
            CHAPTER_RULE_VARIABLES,
        )
        val mergedVols = selectChapters(
            uploads = listOf(vol1, vol2),
            rules = mergeVolRules,
            title = "Series",
            preferredScanlators = emptyList(),
        )
        assertEquals(1, mergedVols.size)
    }

    @Test
    fun `series baselines and fractional helpers work on mangadot uploads`() {
        val rules = SelExpr.compile(
            """
            dedup: !isVolume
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
    fun `portable toonkotsu-style multi-stage policy evaluates with and without dedup`() {
        val basePolicy = """
            candidate: pages == null or pages > 0
            let hasGenres = not empty(genres)
            let isSplit = isDecimal and frac(number) > 0 and fullExists and between(parts, 2, 6)
            hide 'split': isSplit
            tier('official', 4000): hasCompact(group, 'vizmedia') or hasWord(scanlator, 'manga plus')
            veto('tiny-anon', 500): (group == '' or group == 'Unknown') and pages != null and pages < 5
            score('meta'): (hasGenres and hasWord(genres, 'long strip') ? 20 : 0) + len(genres) + (seriesMedianPages ?? 0)
            label 'Official': hasCompact(group, 'vizmedia') or hasWord(scanlator, 'manga plus')
        """.trimIndent()
        val allUploadsPolicy = SelExpr.compile(basePolicy, CHAPTER_RULE_VARIABLES)
        val dedupPolicy = SelExpr.compile("$basePolicy\ndedup: !isVolume", CHAPTER_RULE_VARIABLES)

        val vizFull = Chapter(id = 1, number = 10f, scanlator = "VIZ Media", pageCount = 20).toUpload()
        val split1 = Chapter(id = 2, number = 10.1f, scanlator = "Anon", pageCount = 10).toUpload()
        val split2 = Chapter(id = 3, number = 10.2f, scanlator = "Anon", pageCount = 10).toUpload()
        val anonFull = Chapter(id = 4, number = 10f, scanlator = "Unknown", pageCount = 4).toUpload()
        val context = mapOf("genres" to listOf("Action", "Long Strip"))

        // Without dedup:, hide/candidate/labels still apply while preserving non-hidden uploads.
        val allMode = selectChapters(
            uploads = listOf(vizFull, split1, split2, anonFull),
            rules = allUploadsPolicy,
            title = "Series",
            preferredScanlators = emptyList(),
            seriesConstants = context,
            labelTemplate = "[{labels}]",
        )
        assertEquals(2, allMode.size)
        assertTrue(allMode.any { it.scanlator == "VIZ Media" && it.name.endsWith("[Official]") })
        assertTrue(allMode.any { it.scanlator == "Unknown" })

        // With dedup: !isVolume, VIZ Media wins over Unknown for chapter 10.
        val dedupMode = selectChapters(
            uploads = listOf(vizFull, split1, split2, anonFull),
            rules = dedupPolicy,
            title = "Series",
            preferredScanlators = emptyList(),
            seriesConstants = context,
            labelTemplate = "[{labels}]",
        )
        assertEquals(1, dedupMode.size)
        assertEquals("VIZ Media", dedupMode.single().scanlator)
        assertTrue(dedupMode.single().name.endsWith("[Official]"))
    }

    @Test
    fun `chapter zero and zero-point-five deduplicate properly and support keep groupChapters and async evaluation`() = runTest {
        val rules = SelExpr.compile(
            """
            hide 'one-shot-sniper': groupChapters == 1
            keep: scanlator == 'Official'
            dedup: !isVolume
            dedupKey: volume != null ? volume + ':' + number : number
            score: (scanlator == 'Official' ? 50 : 10) + (groupChapters ?? 0)
            """.trimIndent(),
            CHAPTER_RULE_VARIABLES,
        )

        val ch0Official = upload(0f, "Official", "off-0", pageCount = 15) // groupChapters=1 -> keep overrides hide
        val ch0Other = upload(0f, "Bulk", "bulk-0a", pageCount = 15)
        val ch0Bulk2 = upload(0f, "Bulk", "bulk-0b", volume = 1f, pageCount = 15)
        val ch0p5Sniper = upload(0.5f, "Sniper", "snp-05", pageCount = 8) // groupChapters=1 -> hidden!
        val ch0p5Bulk = upload(0.5f, "Bulk", "bulk-05", pageCount = 8) // groupChapters=3 -> visible

        val input = listOf(ch0Official, ch0Other, ch0Bulk2, ch0p5Sniper, ch0p5Bulk)
        val syncResult = selectChapters(
            uploads = input,
            rules = rules,
            title = "Series",
            preferredScanlators = emptyList(),
        )
        val asyncResult = selectFinalChaptersAsync(
            uploads = input,
            rules = rules,
            title = "Series",
            preferredScanlators = emptyList(),
        )

        assertEquals(syncResult.map { it.url }, asyncResult.map { it.url })
        // ch0Official and ch0Other have volume=null (key=0.0) -> ch0Official wins.
        // ch0Bulk2 has volume=1 -> key="1.0:0.0" -> stays separate!
        // ch0p5Sniper is hidden; ch0p5Bulk survives.
        assertEquals(3, asyncResult.size)
        assertEquals("Official", asyncResult[0].scanlator)
        assertEquals(0f, asyncResult[0].chapterNumber, 0f)
        assertEquals("Bulk", asyncResult[1].scanlator)
        assertEquals("Bulk", asyncResult[2].scanlator)
        assertEquals(0.5f, asyncResult[2].chapterNumber, 0f)
    }

    @Test
    fun `atomic split clusters uncollided volume merge and sticky group hysteresis work end to end`() = runTest {
        val rules = SelExpr.compile(
            """
            dedup: !isVolume and number >= 0
            dedupKey: floor(number)
            dedupUnit: frac(number) > 0 ? group : null
            dedupSticky(dwell = 1): 100
            score: (group == 'Official' ? 950 : 0) + (group == 'GroupA' ? 800 : 0) + (group == 'GroupB' ? 750 : 0) + (group == 'GroupB' and bucketDecimalPagesSum > 0 ? 200 : 0)
            """.trimIndent(),
            CHAPTER_RULE_VARIABLES,
        )

        val ch1VolOfficial = upload(1f, "Official", "1-off", volume = 3f, pageCount = 20)
        val ch1NullGroupB = upload(1f, "GroupB", "1-b", volume = null, pageCount = 20)
        val ch2A1 = upload(2.1f, "GroupA", "2-a1", pageCount = 10) // 800
        val ch2A2 = upload(2.2f, "GroupA", "2-a2", pageCount = 10)
        val ch2B1 = upload(2.1f, "GroupB", "2-b1", pageCount = 7) // 750 + 200 = 950
        val ch2B2 = upload(2.2f, "GroupB", "2-b2", pageCount = 7)
        val ch2B3 = upload(2.3f, "GroupB", "2-b3", pageCount = 7)
        val ch3A = upload(3f, "GroupA", "3-a", pageCount = 20) // 800
        val ch3B = upload(3f, "GroupB", "3-b", pageCount = 20) // 750 -> gap 50 <= 100 -> sticks to GroupB!
        val ch4A = upload(4f, "GroupA", "4-a", pageCount = 20) // only A -> active becomes GroupA (800)
        val ch5Official = upload(5f, "Official", "5-off", pageCount = 20) // 950 -> gap 150 > 100 -> switches to Official
        val ch5A = upload(5f, "GroupA", "5-a", pageCount = 20) // 800

        val result = selectFinalChaptersAsync(
            uploads = listOf(ch1VolOfficial, ch1NullGroupB, ch2A1, ch2A2, ch2B1, ch2B2, ch2B3, ch3A, ch3B, ch4A, ch5Official, ch5A),
            rules = rules,
            title = "Series",
            preferredScanlators = emptyList(),
        )

        val ids = result.map { it.url.parseAs<ChapterUrl>().id }
        assertEquals(listOf("1-off", "2-b1", "2-b2", "2-b3", "3-b", "4-a", "5-off"), ids)
    }

    @Test
    fun `option 2 views unitScore sticky dwell and volume collision work end to end on mangadot`() = runTest {
        val rules = SelExpr.compile(
            """
            dedup: !isVolume and number >= 0
            dedupKey: floor(number)
            dedupUnit: frac(number) > 0 ? group : null
            dedupSticky(dwell = 2): 100
            score: (group == 'GroupA' ? 600 : 500) + (isBucketCleanBody ? 20 : 0) + (any(series, u -> u.pages >= 30) ? 5 : 0)
            unitScore: minOf(unit, u -> u.score) + (sum(unit, u -> u.pages) >= 20 ? 250 : 0)
            """.trimIndent(),
            CHAPTER_RULE_VARIABLES,
        )

        // Ch 1: GroupA locks in (605 vs 505).
        // Ch 2: GroupA missing (1-slot gap), GroupB wins Ch 2 -> dwell=2 keeps activeGroup=GroupA!
        // Ch 3: GroupA split (10+10=20p -> unitScore 625+250=875) vs GroupB full (20p -> 525) -> GroupA wins!
        // Ch 4: GroupA (605) vs GroupB (605? no 505, let's give GroupA 605 vs GroupB 505) -> GroupA keeps lead!
        val uploads = listOf(
            upload(1f, "GroupA", "1-a", pageCount = 20),
            upload(1f, "GroupB", "1-b", pageCount = 20),
            upload(2f, "GroupB", "2-b", pageCount = 30),
            upload(3.1f, "GroupA", "3-a1", pageCount = 10),
            upload(3.2f, "GroupA", "3-a2", pageCount = 10),
            upload(3f, "GroupB", "3-b", pageCount = 20),
        )

        val result = selectFinalChaptersAsync(
            uploads = uploads,
            rules = rules,
            title = "Series",
            preferredScanlators = emptyList(),
        )

        val ids = result.map { it.url.parseAs<ChapterUrl>().id }
        assertEquals(listOf("1-a", "2-b", "3-a1", "3-a2"), ids)
    }
}
