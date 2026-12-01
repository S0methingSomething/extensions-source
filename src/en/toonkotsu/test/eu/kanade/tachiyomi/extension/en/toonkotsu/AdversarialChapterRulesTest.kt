package eu.kanade.tachiyomi.extension.en.toonkotsu

import keiyoushi.lib.chapterpolicy.filterCopies
import keiyoushi.lib.chapterpolicy.filterOnePerGroup
import keiyoushi.lib.chapterpolicy.selectPicks
import keiyoushi.lib.selexpr.BucketIndex
import keiyoushi.lib.selexpr.SelExpr
import keiyoushi.lib.selexpr.SelExprException
import keiyoushi.lib.selexpr.VariableType
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Locale
import kotlin.random.Random

class AdversarialChapterRulesTest {

    private val defaultLocale = Locale.getDefault()

    @Before
    fun setTurkishLocale() {
        Locale.setDefault(Locale.forLanguageTag("tr-TR"))
    }

    @After
    fun restoreLocale() {
        Locale.setDefault(defaultLocale)
    }

    private data class Item(
        val group: String? = "Generic",
        val slug: String? = "generic",
        val source: String? = "generic-source",
        val chapter: String? = "Chapter 1",
        val partial: Boolean = false,
        val size: Double? = 10.0,
        val pages: Int? = 20,
        val width: Int? = 1200,
        val number: Double? = 100.0,
        val volume: Double? = 1.0,
        val ageDays: Double? = 30.0,
        val likes: Int = 0,
        val groupRank: Int? = 10,
        val seriesSlug: String? = "jujutsu-kaisen",
        val title: String? = "Jujutsu Kaisen",
        val genres: List<String> = emptyList(),
        val year: Int? = 2020,
        val isDecimal: Boolean = false,
        val parts: Int = 0,
        val fullExists: Boolean = false,
        val fullSameGroup: Boolean = false,
        val fullExistsAnyVolume: Boolean = false,
        val fullPages: Int? = null,
        val decimalPagesSum: Int = 0,
        val isCleanBody: Boolean = false,
    )

    private val rules = SelExpr.compile(DEFAULT_CHAPTER_RULES, CHAPTER_RULE_VARIABLES)

    private fun bindings(item: Item): Map<String, Any?> = mapOf(
        "group" to item.group,
        "slug" to item.slug,
        "source" to item.source,
        "chapter" to item.chapter,
        "partial" to item.partial,
        "size" to item.size,
        "pages" to item.pages,
        "width" to item.width,
        "number" to item.number,
        "volume" to item.volume,
        "ageDays" to item.ageDays,
        "likes" to item.likes,
        "groupRank" to item.groupRank,
        "seriesSlug" to item.seriesSlug,
        "title" to item.title,
        "genres" to item.genres,
        "year" to item.year,
        "isDecimal" to item.isDecimal,
        "parts" to item.parts,
        "fullExists" to item.fullExists,
        "fullSameGroup" to item.fullSameGroup,
        "fullExistsAnyVolume" to item.fullExistsAnyVolume,
        "fullPages" to item.fullPages,
        "decimalPagesSum" to item.decimalPagesSum,
        "isCleanBody" to item.isCleanBody,
    )

    private fun score(item: Item): Double = rules.score(bindings(item))

    private fun assertHigher(name: String, higher: Item, lower: Item) {
        val higherScore = score(higher)
        val lowerScore = score(lower)
        assertTrue("$name: $higherScore should be greater than $lowerScore", higherScore > lowerScore)
    }

    private fun chapter(
        id: Long,
        group: String? = "Official",
        slug: String? = null,
        source: String? = null,
        chapter: String = "Chapter 1",
        volume: String? = "1",
        number: Double? = 1.0,
        pages: Int? = 20,
        width: Int? = 1200,
        size: Double? = 10.0,
        file: String? = null,
        partial: Boolean = false,
    ) = ChapterDto(
        id = id,
        number = number,
        volume = volume,
        label = chapter,
        group = group?.let { GroupDto(it, slug) },
        partial = partial,
        src = source,
        pages = pages,
        width = width,
        format = file,
        sizeMb = size,
    )

    @Test
    fun `split collision is group local and stubs are rejected before indexing`() {
        val full = chapter(1, group = "Official", source = "kagane", number = 117.0, pages = 17, size = 28.0)
        val splitOne = chapter(2, group = "Manga UP!", source = "mangadex", number = 117.1, pages = 8, size = 6.0)
        val splitTwo = chapter(3, group = "Manga UP!", source = "mangadex", number = 117.2, pages = 9, size = 6.5)
        val snowOne = chapter(4, group = "SnowMTL", source = "other", volume = null, number = 117.1, pages = 4, size = 1.2)
        val snowTwo = chapter(5, group = "SnowMTL", source = "other", volume = null, number = 117.2, pages = 5, size = 1.3)
        val extra = chapter(
            6,
            group = "a/nonymous",
            source = "mangadex",
            chapter = "Twitter Extra - Ears",
            number = 117.2,
            pages = 2,
            size = 0.25,
        )
        val omake = chapter(
            7,
            group = "Kirei Cake",
            source = "mangadex",
            chapter = "Volume 12 Omake",
            number = 117.5,
            pages = 6,
            size = 7.0,
        )
        val stub = chapter(8, group = null, source = "other", volume = null, number = 117.0, pages = 1, size = 0.15)

        fun candidate(upload: ChapterDto): Boolean = rules.candidates(
            mapOf(
                "pages" to upload.pageCount,
                "size" to upload.sizeMb,
                "chapter" to upload.chapterLabel,
            ),
        )

        assertFalse("a one-page tiny upload is not a candidate", candidate(stub))
        assertTrue("an explicitly labelled extra is a candidate", candidate(extra))
        assertTrue("an omake is a candidate", candidate(omake))

        val indexedUploads = listOf(full, splitOne, splitTwo, snowOne, snowTwo, extra, omake)
            .filter(::candidate)
        val index = BucketIndex(
            items = indexedUploads,
            number = { it.number },
            volume = { it.numericVolume?.toString() },
            group = { it.groupName },
            pages = { it.pageCount },
            partial = { it.partial },
        )

        fun hidden(upload: ChapterDto): Boolean {
            val facts = index.facts(upload)
            return rules.hides(
                bindings(
                    Item(
                        group = upload.groupName,
                        slug = upload.groupSlug,
                        source = upload.sourceCode,
                        chapter = upload.chapterLabel,
                        partial = upload.partial,
                        size = upload.sizeMb,
                        pages = upload.pageCount,
                        width = upload.pixelWidth,
                        number = upload.number,
                        volume = upload.numericVolume,
                        isDecimal = facts.isDecimal,
                        parts = facts.parts,
                        fullExists = facts.fullExists,
                        fullSameGroup = facts.fullSameGroup,
                        fullExistsAnyVolume = facts.fullExistsAnyVolume,
                        fullPages = facts.fullPages,
                        decimalPagesSum = facts.decimalPagesSum,
                        isCleanBody = facts.isCleanBody,
                    ),
                ),
            )
        }

        assertFalse("the complete upload should remain", hidden(full))
        assertTrue("a split duplicating the complete upload should be hidden", hidden(splitOne))
        assertTrue("both halves of a duplicate split should be hidden", hidden(splitTwo))
        assertTrue("SnowMTL uploads should be hidden", hidden(snowOne) && hidden(snowTwo))
        assertFalse("an explicitly labelled extra should remain", hidden(extra))
        assertFalse("a real omake should remain", hidden(omake))

        val withoutAValidFull = listOf(stub, splitOne, splitTwo).filter(::candidate)
        val noFullIndex = BucketIndex(
            items = withoutAValidFull,
            number = { it.number },
            volume = { it.numericVolume?.toString() },
            group = { it.groupName },
            pages = { it.pageCount },
            partial = { it.partial },
        )
        val splitFacts = noFullIndex.facts(splitOne)
        assertEquals(null, splitFacts.fullPages)
        assertFalse(
            "without a valid full, decimal parts are not a duplicate split",
            rules.hides(
                bindings(
                    Item(
                        group = splitOne.groupName,
                        source = splitOne.sourceCode,
                        pages = splitOne.pageCount,
                        number = splitOne.number,
                        volume = splitOne.numericVolume,
                        isDecimal = splitFacts.isDecimal,
                        parts = splitFacts.parts,
                        fullPages = splitFacts.fullPages,
                        decimalPagesSum = splitFacts.decimalPagesSum,
                        isCleanBody = splitFacts.isCleanBody,
                    ),
                ),
            ),
        )
    }

    @Test
    fun `volume local fulls exclude partial chapters and unrelated volumes`() {
        val firstVolume = chapter(10, group = "A", volume = "1", number = 1.002, pages = 20)
        val secondVolume = chapter(11, group = "B", volume = "2", number = 1.002, pages = 22)
        val decimal = chapter(12, group = "C", volume = "2", number = 1.2, pages = 8)
        val partialFull = chapter(13, group = "D", volume = "2", number = 1.0, pages = 18, partial = true)
        val index = BucketIndex(
            items = listOf(firstVolume, secondVolume, decimal, partialFull),
            number = { it.number },
            volume = { it.numericVolume?.toString() },
            group = { it.groupName },
            pages = { it.pageCount },
            partial = { it.partial },
        )

        assertFalse("a decimal chapter in another volume is not a local full", index.facts(decimal).fullExists)
        assertEquals(null, index.facts(decimal).fullPages)
        assertFalse("a partial full does not satisfy the full chapter", index.facts(partialFull).fullExists)
        assertEquals(null, index.facts(partialFull).fullPages)
    }

    @Test
    fun `rules reading likes declare the dependency that triggers the fetch`() {
        val ratio = SelExpr.compile("score: (8 * likes) / (likes + 15)", setOf("likes"))
        assertTrue(ratio.scoreDependsOn("likes"))

        val hide = SelExpr.compile(
            "hide: (likes ?? 0) == 0 and ageDays > 30 and group == null",
            setOf("likes", "ageDays", "group"),
        )
        assertTrue("an uncertain hide must request likes", hide.hideDependsOn("likes"))
    }

    @Test
    fun `choquet source group redundancy is damped but remains monotonic`() {
        val redundant = Item(group = "1r0n", slug = "1r0n", source = "src1r0n", volume = 3.0)
        val official = redundant.copy(group = "Official", slug = "official")
        val generic = Item(group = "Generic", slug = "generic", source = "mangadex", volume = 3.0)
        val kirei = generic.copy(group = "Kirei Cake", slug = "kirei-cake")

        assertHigher("a 1r0n source is better than a generic source", redundant, generic)
        assertHigher("an official group removes source redundancy", official, redundant)
        assertHigher("Kirei Cake improves the generic source", kirei, generic)
        assertHigher("a complete volume improves Kirei Cake", kirei, kirei.copy(volume = null))
    }

    @Test
    fun `older mature one r zero n keeps a positive age marginal`() {
        val older = Item(
            group = "1r0n",
            slug = "1r0n",
            volume = 3.0,
            year = 2009,
            ageDays = 400.0,
            width = 1400,
        )
        val newer = older.copy(year = 2021, ageDays = 0.0)

        assertHigher("the older completed series keeps a positive age marginal", older, newer)
    }

    @Test
    fun `width is winsorized without dropping high resolutions`() {
        val saturated = Item(size = 500.0, pages = 20)
        assertTrue(score(saturated.copy(width = 999)) < score(saturated.copy(width = 1000)))
        assertTrue(score(saturated.copy(width = 4800)) < score(saturated.copy(width = 4801)))
        assertEquals(
            score(saturated.copy(width = 4801)),
            score(saturated.copy(width = 6400)),
            1e-9,
        )
    }

    @Test
    fun `bpp rewards scale efficient pages`() {
        assertHigher(
            "800px pages with the same file and page count beat 2000px pages",
            Item(size = 3.5, pages = 20, width = 800),
            Item(size = 3.5, pages = 20, width = 2000),
        )
    }

    @Test
    fun `known quality priors beat generic unknown width but not decent known scans`() {
        val nullKagane = Item(group = "Kagane", slug = "kagane", source = "official", width = null)
        val generic780 = Item(group = "Generic", slug = "generic", width = 780)
        val generic1200 = Item(group = "Generic", slug = "generic", width = 1200)
        val nullGeneric = Item(group = "Generic", slug = "generic", width = null)
        val known900 = Item(group = "Generic", slug = "generic", width = 900)

        assertHigher("null-width Kagane beats generic 780px", nullKagane, generic780)
        assertHigher("null-width Kagane beats clean generic 1200px", nullKagane, generic1200)
        assertHigher("known generic 900px beats fully null generic", known900, nullGeneric)
    }

    @Test
    fun `zero and negative metadata never produces a non finite score`() {
        val hostile = Item(size = 0.0, pages = 0, width = 0, ageDays = -5.0, likes = 0)
        val result = score(hostile)

        assertTrue("hostile metadata produced $result", result.isFinite())
    }

    @Test
    fun `policy and metadata overrides follow the adversarial ordering`() {
        val kodansha = Item(group = "Kodansha", slug = "kodansha", width = 820, likes = 0, year = 2017)
        val asura = Item(
            group = "Asura Scans",
            slug = "asura-scans",
            width = 1600,
            size = 1.0,
            pages = 40,
            likes = 1000,
            volume = 1.0,
        )
        assertHigher("Kodansha beats a maxed Asura upload", kodansha, asura)

        val tierS = Item(group = "Viz", slug = "viz", source = "kagane", width = 1600, likes = 500, partial = true)
        val backup = Item(group = "Mixed Backup", slug = "mixed-backup", width = 1100, pages = 18)
        assertHigher("a partial tier-S upload loses to a clean backup", backup, tierS)

        val temple = Item(
            group = "Temple Scans",
            slug = "temple-scans",
            source = "r19-uncensored",
            genres = listOf("Romance", "Erotica"),
        )
        val lezhin = Item(group = "Lezhin", slug = "lezhin", genres = listOf("Romance", "Erotica"))
        assertHigher("the matching Temple release beats an all-ages Lezhin release", temple, lezhin)

        val jjk235 = Item(seriesSlug = "jujutsu-kaisen", number = 235.0, group = "TCB Scans", source = "sa7d978d2fb")
        val kagane235 = jjk235.copy(group = "Kagane", slug = "kagane", source = "kagane")
        val viz235 = jjk235.copy(group = "Viz", slug = "viz", source = "viz")
        assertHigher("TCB wins JJK 235", jjk235, kagane235)
        assertHigher("TCB wins JJK 235 against Viz", jjk235, viz235)

        val kagane236 = jjk235.copy(number = 236.0, group = "Kagane", slug = "kagane", source = "kagane")
        val viz236 = jjk235.copy(number = 236.0, group = "Viz", slug = "viz", source = "viz")
        val tcb236 = jjk235.copy(number = 236.0)
        assertHigher("Kagane wins JJK 236", kagane236, tcb236)
        assertHigher("Viz wins JJK 236", viz236, tcb236)

        val moduloKagane = Item(seriesSlug = "jujutsu-kaisen-modulo", number = 200.0, group = "Kagane", source = "kagane")
        val moduloTcb = moduloKagane.copy(group = "TCB Scans", source = "sa7d978d2fb")
        assertHigher("Kagane wins JJK Modulo 200", moduloKagane, moduloTcb)

        val evilGenius = Item(title = "Berserk", seriesSlug = "berserk", group = "Evil Genius", slug = "evil-genius")
        val darkHorse = evilGenius.copy(group = "Dark Horse", slug = "dark-horse")
        assertHigher("Evil Genius wins Berserk", evilGenius, darkHorse)

        val gluttonyDarkHorse = Item(title = "Berserk of Gluttony", seriesSlug = "berserk-of-gluttony", group = "Dark Horse", slug = "dark-horse")
        val gluttonyEvil = gluttonyDarkHorse.copy(group = "Evil Genius", slug = "evil-genius")
        assertHigher("Dark Horse wins Berserk of Gluttony", gluttonyDarkHorse, gluttonyEvil)
    }

    @Test
    fun `multiple tiers select the highest tier and veto remains active`() {
        val tiered = SelExpr.compile(
            """
            tier(4): group == 'Official'
            tier(3): group == 'Square Enix'
            veto(-1): pages == 1
            """.trimIndent(),
            setOf("group", "pages"),
        )

        assertEquals(4.0, tiered.score(mapOf("group" to "Official", "pages" to 20)), 0.0)
        assertEquals(3.0, tiered.score(mapOf("group" to "Square Enix", "pages" to 20)), 0.0)
        assertEquals(3.0, tiered.score(mapOf("group" to "Official", "pages" to 1)), 0.0)
        assertTrue("veto(-1) must remain a negative contribution", tiered.score(mapOf("group" to "Official", "pages" to 1)) < 4.0)
    }

    @Test
    fun `preferred group ranks remain monotonic through the tail`() {
        val ranks = listOf(0, 1, 10, 45, 46, 59)
        ranks.zipWithNext().forEach { (better, worse) ->
            assertHigher("group rank $better beats $worse", Item(groupRank = better), Item(groupRank = worse))
        }
        assertHigher("a matched tail rank beats an unmatched group", Item(groupRank = 59), Item(groupRank = null))
    }

    @Test
    fun `one per chapter uses score partial group rank and likes in order`() {
        val candidates = listOf(
            chapter(1, group = "kagane", partial = true),
            chapter(2, group = "other"),
            chapter(3, group = "kagane"),
            chapter(4, group = "kagane"),
        )
        val likes = mapOf("1" to 999, "2" to 500, "3" to 10, "4" to 250)
        val comparator = chapterRuleWinnerComparator(
            score = { 1400.0 },
            preferredGroups = listOf("kagane"),
            likes = likes,
        )

        assertEquals(4L, candidates.minWith(comparator).id)
    }

    @Test
    fun `one per group removes a partial row only when a complete row exists`() {
        val groupA = chapter(1, group = "Group A", number = 51.0, partial = true)
        val groupB = chapter(2, group = "Group B", number = 51.0)
        val groupC = chapter(3, group = "Group C", number = 52.0, partial = true)
        val uploads = listOf(groupA, groupB, groupC)
        val picks = selectPicks(
            uploads = uploads,
            scores = null,
            partial = { it.partial },
            isAlt = { it.parentId != null },
            rowKey = { it.row(byVolume = false) },
            sourceRank = { null },
        )
        val result = filterOnePerGroup(uploads, picks, { it.row(byVolume = false, byGroup = false) }, { it.partial })

        assertFalse("a partial row loses to another group's complete row", result.contains(groupA))
        assertTrue("a partial-only row remains so its chapter does not disappear", result.contains(groupC))
    }

    @Test
    fun `all uploads keeps the larger copy and removes its smaller duplicate`() {
        val larger = chapter(1, group = "WeebCentral", source = "weebcentral", size = 18.0)
        val smaller = chapter(2, group = "WeebCentral", source = "mangadex", size = 16.0)
        assertTrue("the smaller upload is a copy of the larger one", larger.isCopyOf(smaller))

        val picks = setOf(larger)
        val result = filterCopies(
            listOf(larger, smaller),
            picks,
            { it.row(byVolume = false, byGroup = false) },
            { it.sizeMb },
            { upload, kept -> upload.isCopyOf(kept) },
        )
        assertTrue("the larger copy remains", result.contains(larger))
        assertFalse("the smaller duplicate is removed", result.contains(smaller))
    }

    @Test
    fun `fresh and reused frames and specialization are equivalent under hostile inputs`() {
        val random = Random(20_261_121)
        val seriesContexts = listOf(
            mapOf("title" to "Golden Kamuy", "seriesSlug" to "golden-kamuy", "genres" to listOf("Action"), "year" to 2009),
            mapOf("title" to "Random", "seriesSlug" to null, "genres" to emptyList<String>(), "year" to 2024),
            mapOf("title" to "日本語", "seriesSlug" to "日本語", "genres" to listOf("4-koma"), "year" to null),
        )

        repeat(500) { iteration ->
            val upload = mapOf<String, Any?>(
                "group" to listOf(null, "Kagane", "ＳｎｏｗＭＴＬ", "Kirei Cake").random(random),
                "slug" to listOf(null, "kagane", "generic").random(random),
                "source" to listOf(null, "kagane", "mangadex").random(random),
                "chapter" to listOf("Chapter 1", "Twitter Extra - Ears", "Volume 1 Omake").random(random),
                "partial" to random.nextBoolean(),
                "size" to listOf(null, 0.0, random.nextDouble(0.1, 30.0)).random(random),
                "pages" to listOf(null, 0, random.nextInt(1, 50)).random(random),
                "width" to listOf(null, 0, 4801, random.nextInt(1, 6000)).random(random),
                "number" to random.nextInt(1, 300).toDouble(),
                "volume" to listOf(null, 1.0, 2.0).random(random),
                "ageDays" to random.nextDouble(-10.0, 1000.0),
                "likes" to random.nextInt(0, 5000),
                "groupRank" to listOf(null, random.nextInt(0, 100)).random(random),
                "isDecimal" to false,
                "parts" to 0,
                "fullPages" to null,
                "decimalPagesSum" to 0,
                "isCleanBody" to false,
            )
            val series = seriesContexts[iteration % seriesContexts.size]
            val specialized = rules.specialize(series)
            val specializedScore = specialized.score(upload)
            val unspecializedScore = rules.score(series + upload)
            assertEquals("iteration $iteration specialized score differs", unspecializedScore, specializedScore, 0.0)
            assertTrue("iteration $iteration produced a non-finite score", specializedScore.isFinite())

            val fresh = rules.newFrame()
            series.forEach { (key, value) -> if (key in rules.variables) fresh.set(key, value) }
            upload.forEach { (key, value) -> if (key in rules.variables) fresh.set(key, value) }
            val reused = rules.newFrame()
            reused.set("group", "stale")
            reused.clear()
            series.forEach { (key, value) -> if (key in rules.variables) reused.set(key, value) }
            upload.forEach { (key, value) -> if (key in rules.variables) reused.set(key, value) }
            assertEquals("iteration $iteration reused frame score differs", rules.score(fresh), rules.score(reused), 0.0)
            assertEquals("iteration $iteration reused frame hides differ", rules.hides(fresh), rules.hides(reused))
        }
    }

    @Test
    fun `ordinary comments are inert and numeric expressions require score syntax`() {
        val commented = SelExpr.compile(
            "/* keep hidden notes here */ 100: official",
            setOf("official"),
        )
        assertEquals(100.0, commented.score(mapOf("official" to true)), 0.0)
        assertFalse(commented.hides(mapOf("official" to true)))

        val error = assertThrows(SelExprException::class.java) {
            SelExpr.compile("/* typo */ pages", mapOf("pages" to VariableType.NUMBER))
        }
        assertTrue("numeric bare expressions must require score: ${error.message ?: "<no message>"}", error.message?.contains("score:") == true)
    }
}
