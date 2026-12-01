package eu.kanade.tachiyomi.extension.en.toonkotsu

import keiyoushi.lib.selexpr.SelExpr
import keiyoushi.lib.selexpr.dedupSticky
import keiyoushi.lib.selexpr.dedupUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class DefaultChapterRulesTest {

    private data class Item(
        val group: String = "Generic",
        val slug: String = "generic",
        val source: String = "generic-source",
        val chapter: String = "Chapter 1",
        val partial: Boolean = false,
        val size: Double? = 10.0,
        val pages: Int? = 20,
        val width: Int? = 1200,
        val number: Double? = 100.0,
        val volume: Double? = 1.0,
        val ageDays: Double? = 30.0,
        val likes: Int = 0,
        val groupRank: Int? = 10,
        val seriesSlug: String = "jujutsu-kaisen",
        val title: String = "Jujutsu Kaisen",
        val genres: List<String> = emptyList(),
        val year: Int = 2020,
        val isDecimal: Boolean = false,
        val parts: Int = 0,
        val fullSameGroup: Boolean = true,
        val fullPages: Int? = 20,
        val decimalPagesSum: Int = 20,
        val isCleanBody: Boolean = true,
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
        "fullSameGroup" to item.fullSameGroup,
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

    @Test
    fun `one r0n receives its policy tier`() {
        val tierRules = SelExpr.compile(
            """
            let isOneR0n = hasWord(group, '1r0n') or hasWord(slug, '1r0n')
            tier(5): isOneR0n and volume != null
            """.trimIndent(),
            CHAPTER_RULE_VARIABLES,
        )
        val withoutTiers = SelExpr.compile(
            DEFAULT_CHAPTER_RULES.lineSequence()
                .filterNot { it.trimStart().startsWith("tier(") }
                .joinToString("\n"),
            CHAPTER_RULE_VARIABLES,
        )
        val item = Item(group = "1r0n", slug = "1r0n")

        assertEquals(5.0, tierRules.score(bindings(item)), 0.0)
        assertEquals(POLICY_TIER_GAP * 5, score(item) - withoutTiers.score(bindings(item)), 1e-9)
    }

    @Test
    fun `default rules preserve the source policy order`() {
        val oneR0n = Item(group = "1r0n", slug = "1r0n")
        val mangaPlus = Item(source = "s9ee9f26bfb")
        val comikey = Item(source = "scdf39fe37d")

        assertHigher("1r0n > MangaPlus", oneR0n, mangaPlus)
        assertHigher("MangaPlus > Comikey", mangaPlus, comikey)
        assertHigher("1r0n > Comikey", oneR0n, comikey)
    }

    @Test
    fun `default rules preserve series and demographic policy order`() {
        val tcbJjk = Item(group = "TCB Scans", slug = "tcb-scans", source = "sa7d978d2fb", number = 138.0)
        val tcbJjkEnd = tcbJjk.copy(number = 271.0)
        val tcbBeforeRange = tcbJjk.copy(number = 137.0)
        val tcbAfterRange = tcbJjk.copy(number = 272.0)
        val viz = Item(group = "Viz", slug = "viz")
        val everydayHeroes = Item(group = "#EverydayHeroes Scans", slug = "everydayheroes-scans", seriesSlug = "golden-kamuy")
        val uncut = Item(group = "Uncut 18+", slug = "uncut-18-plus")
        val allAges = Item(group = "All-Ages 18+", slug = "all-ages-18-plus")

        assertHigher("TCB JJK 138 > Viz", tcbJjk, viz)
        assertHigher("TCB JJK 271 > Viz", tcbJjkEnd, viz)
        assertTrue("TCB JJK 137 should not outrank Viz", score(tcbBeforeRange) < score(viz))
        assertTrue("TCB JJK 272 should not outrank Viz", score(tcbAfterRange) < score(viz))
        assertHigher("Everyday Heroes > Viz", everydayHeroes, viz)
        assertHigher("Uncut 18+ > All-Ages 18+", uncut, allAges)
    }

    @Test
    fun `width score is strictly monotonic and winsorized`() {
        val widths = listOf(784, 800, 999, 1000, 1067, 1199, 1200, 1201, 1400, 1725, 2133, 2800, 4800)
        widths.zipWithNext().forEach { (lower, higher) ->
            assertHigher(
                "width $higher > $lower",
                Item(width = higher, size = 500.0, pages = 20),
                Item(width = lower, size = 500.0, pages = 20),
            )
        }
        assertEquals(
            score(Item(width = 4801, size = 500.0, pages = 20)),
            score(Item(width = 6400, size = 500.0, pages = 20)),
            1e-9,
        )
    }

    @Test
    fun `missing width priors are source conditioned`() {
        val generic = Item(width = null)
        val mangaPlus = Item(width = null, source = "s9ee9f26bfb")
        val comikey = Item(width = null, source = "scdf39fe37d")
        val tcb = Item(width = null, group = "TCB Scans", slug = "tcb-scans", source = "sa7d978d2fb")
        val weebCentral = Item(width = null, source = "s9c35e1d534")
        val oneR0n = Item(width = null, group = "1r0n", slug = "1r0n")

        assertTrue("generic unknown width should lose to known 1200px", score(generic) < score(Item(width = 1200)))
        assertTrue("generic unknown width should lose to known 800px", score(generic) < score(Item(width = 800)))
        assertHigher("MangaPlus prior > generic prior", mangaPlus, generic)
        assertHigher("Comikey prior > generic prior", comikey, generic)
        assertHigher("TCB prior > generic prior", tcb, generic)
        assertHigher("WeebCentral prior > generic prior", weebCentral, generic)
        assertHigher("1r0n prior > generic prior", oneR0n, generic)
        assertHigher("MangaPlus prior > its known 1200px score", mangaPlus, Item(width = 1200, source = "s9ee9f26bfb"))
    }

    @Test
    fun `bpp density rewards higher density`() {
        assertHigher("larger file > smaller file", Item(size = 10.0), Item(size = 5.0))
        assertHigher("larger file > even larger file", Item(size = 20.0), Item(size = 10.0))
        assertHigher("fewer pages > more pages", Item(pages = 10), Item(pages = 20))
        assertHigher("larger file with fewer pages > smaller file with more pages", Item(size = 10.0, pages = 20), Item(size = 5.0, pages = 40))
        assertHigher("narrower pages > wider pages at equal size", Item(width = 800), Item(width = 1200))
        assertHigher("higher density > lower density", Item(size = 10.0, pages = 20), Item(size = 5.0, pages = 30))

        fun density(size: Double) = (8 * size * 1_000_000 + 1_000_000) / (20 * 1.42 * 1200 * 1200 + 1_000_000)
        assertEquals(
            2 * (density(10.0) - density(5.0)),
            score(Item(size = 10.0)) - score(Item(size = 5.0)),
            1e-9,
        )
    }

    @Test
    fun `choquet terms are additive without double counting one r zero n`() {
        val weeb = Item(source = "s9c35e1d534")
        val noVolume = Item(volume = null)
        val withVolume = Item(volume = 1.0)
        val dirty = Item(isCleanBody = false)

        assertHigher("quality source > generic", weeb, noVolume)
        assertHigher("volume present > volume missing", withVolume, noVolume)
        assertHigher("clean body > dirty body", Item(), dirty)
        assertHigher("clean source > dirty source", weeb, weeb.copy(isCleanBody = false))
    }

    @Test
    fun `choquet has only the source volume pair interaction`() {
        val quality = Item(source = "s9c35e1d534")
        val generic = Item()
        val qualityWithoutVolume = quality.copy(volume = null)
        val genericWithoutVolume = generic.copy(volume = null)

        assertEquals(3.0, score(quality) - score(generic), 1e-9)
        assertEquals(4.0, score(qualityWithoutVolume) - score(genericWithoutVolume), 1e-9)
        assertEquals(1.0, score(quality) - score(qualityWithoutVolume), 1e-9)
        assertEquals(2.0, score(generic) - score(genericWithoutVolume), 1e-9)
    }

    @Test
    fun `remaster is always a positive marginal`() {
        val remastered = Item(group = "Remastered", slug = "remastered")
        val oneR0n = Item(group = "1r0n", slug = "1r0n")

        assertHigher("remastered > generic", remastered, Item())
        assertHigher("1r0n > remastered", oneR0n, remastered)
        assertHigher("remastered quality source > quality source", remastered.copy(source = "s9c35e1d534"), Item(source = "s9c35e1d534"))
        val remasteredOneR0n = oneR0n.copy(group = "Remastered 1r0n", slug = "remastered-1r0n")
        assertHigher("remastered 1r0n > plain 1r0n", remasteredOneR0n, oneR0n)
    }

    @Test
    fun `group rank decay is strictly monotonic`() {
        listOf(0 to 1, 1 to 2, 2 to 8, 8 to 100, 100 to 1000).forEach { (better, worse) ->
            assertHigher("group rank $better > $worse", Item(groupRank = better), Item(groupRank = worse))
        }
        assertEquals(4.0, score(Item(groupRank = 0)) - score(Item(groupRank = 8)), 1e-9)
    }

    @Test
    fun `page conservation is positive evidence and never hides a split`() {
        val clean = Item(fullPages = 100, decimalPagesSum = 100, isCleanBody = true)
        val dirty = Item(fullPages = 100, decimalPagesSum = 100, isCleanBody = false)
        val short = Item(fullPages = 100, decimalPagesSum = 74, isCleanBody = false)
        val long = Item(fullPages = 100, decimalPagesSum = 126, isCleanBody = false)

        assertHigher("clean body > dirty body", clean, dirty)
        assertHigher("conservation boundary > short split", Item(fullPages = 100, decimalPagesSum = 75, isCleanBody = true), short)
        assertHigher("conservation boundary > long split", Item(fullPages = 100, decimalPagesSum = 125, isCleanBody = true), long)
        assertHigher("known full pages > unknown full pages", clean, Item(fullPages = null, decimalPagesSum = 100, isCleanBody = true))
        assertHigher("failed conservation > failed conservation", clean, Item(number = 100.1, fullPages = 100, decimalPagesSum = 200, isCleanBody = false))
    }

    @Test
    fun `partial uploads always lose to complete uploads`() {
        assertTrue("partial should lose", score(Item(partial = true)) < score(Item(partial = false)))
        assertTrue("1r0n partial should lose", score(Item(partial = true, group = "1r0n", slug = "1r0n")) < score(Item()))
        assertTrue("partial should lose across policy tiers", score(Item(partial = true, source = "s9ee9f26bfb")) < score(Item(source = "scdf39fe37d")))
    }

    @Test
    fun `likes score is strictly monotonic and bounded`() {
        assertHigher("more likes > fewer likes", Item(likes = 20), Item(likes = 5))
        assertTrue("zero likes < 15 likes", score(Item(likes = 0)) < score(Item(likes = 15)))
        assertEquals(4.0, score(Item(likes = 15)) - score(Item(likes = 0)), 1e-9)
    }

    @Test
    fun `policy tiers are isolated from quality bonuses`() {
        val weakViz = Item(group = "Viz", slug = "viz", width = 800, size = 100.0, groupRank = 1000, likes = 0)
        val strongGeneric = Item(width = 2800, size = 1.0, groupRank = 0, likes = 1000)
        val weakGeneric = Item(width = 800, size = 100.0, groupRank = 1000, likes = 0)
        val strongViz = Item(group = "Viz", slug = "viz", width = 2800, size = 1.0, groupRank = 0, likes = 1000)
        val tcb = Item(group = "TCB Scans", slug = "tcb-scans", source = "sa7d978d2fb", number = 200.0, width = 800, size = 100.0, groupRank = 1000, likes = 0)

        assertHigher("Viz tier > generic", weakViz, strongGeneric)
        assertTrue("generic should not outrank Viz tier", score(weakGeneric) < score(strongViz))
        assertHigher("TCB tier > Viz tier", tcb, strongViz)
        assertTrue("partial should lose across tiers", score(Item(partial = true, group = "1r0n", slug = "1r0n", source = "s9ee9f26bfb")) < score(Item()))
    }

    @Test
    fun `policy tier gap exceeds the complete non tier score spread`() {
        assertEquals(60.0, MAX_NON_TIER_BONUS, 0.0)
        assertEquals(-18.0, MIN_NON_TIER_PENALTY, 0.0)
        assertTrue(
            "the policy tier gap must isolate tiers from quality bonuses and penalties",
            POLICY_TIER_GAP > MAX_NON_TIER_BONUS - MIN_NON_TIER_PENALTY,
        )
    }

    @Test
    fun `default scores distinguish policy tiers and equal tier candidates`() {
        val tcbJjk = Item(
            group = "TCB Scans",
            slug = "tcb-scans",
            source = "sa7d978d2fb",
            number = 200.0,
        )
        val viz = Item(group = "Viz", slug = "viz")
        val official = Item(group = "Official", slug = "official", groupRank = 0)
        val nearbyOfficial = official.copy(groupRank = 1)

        val tcbScore = score(tcbJjk)
        val vizScore = score(viz)
        val officialScore = score(official)
        val nearbyScore = score(nearbyOfficial)

        assertTrue(
            "a lower policy tier cannot catch the best candidate's score",
            tcbScore - vizScore > POLICY_TIER_GAP,
        )
        assertTrue(
            "equal-tier candidates with different group ranks stay within the tier gap",
            officialScore - nearbyScore < POLICY_TIER_GAP && nearbyScore - officialScore < POLICY_TIER_GAP,
        )
    }

    @Test
    fun `chapter 100 1 omake survives failed page conservation`() {
        val omake = Item(
            group = "1r0n",
            slug = "1r0n",
            source = "s9ee9f26bfb",
            pages = 100,
            number = 100.1,
            volume = 1.0,
            groupRank = 0,
            isDecimal = true,
            parts = 1,
            fullPages = 100,
            decimalPagesSum = 200,
            isCleanBody = false,
        )

        assertFalse("a failed conservation check must not hide a single-part omake", rules.hides(bindings(omake)))
    }

    @Test
    fun `structural split guard hides malformed multipart splits`() {
        val malformed = Item(
            isDecimal = true,
            parts = 2,
            fullPages = 100,
            decimalPagesSum = 200,
            isCleanBody = false,
        )
        val conserved = malformed.copy(decimalPagesSum = 100, isCleanBody = true)

        assertTrue("a malformed multipart split should be hidden", rules.hides(bindings(malformed)))
        assertFalse("a conserved multipart split should remain visible", rules.hides(bindings(conserved)))
    }

    @Test
    fun `golden pairwise invariants cover policy quality and metadata`() {
        val oneR0n = Item(group = "1r0n", slug = "1r0n")
        val mangaPlus = Item(source = "s9ee9f26bfb")
        val comikey = Item(source = "scdf39fe37d")
        val tcb = Item(group = "TCB Scans", slug = "tcb-scans", source = "sa7d978d2fb")
        val tcbJjk = tcb.copy(number = 138.0)
        val tcbJjkEnd = tcb.copy(number = 271.0)
        val everydayHeroes = Item(group = "#EverydayHeroes Scans", slug = "everydayheroes-scans", seriesSlug = "golden-kamuy")
        val viz = Item(group = "Viz", slug = "viz")
        val uncut = Item(group = "Uncut 18+", slug = "uncut-18-plus")
        val allAges = Item(group = "All-Ages 18+", slug = "all-ages-18-plus")
        val quality = Item(source = "s9c35e1d534")

        val goldenPairs = listOf(
            Triple("1r0n beats MangaPlus", oneR0n, mangaPlus),
            Triple("MangaPlus beats Comikey", mangaPlus, comikey),
            Triple("Comikey beats Viz", comikey, viz),
            Triple("MangaPlus beats Viz", mangaPlus, viz),
            Triple("TCB JJK 138 beats Viz", tcbJjk, viz),
            Triple("TCB JJK 271 beats Viz", tcbJjkEnd, viz),
            Triple("TCB JJK 138 beats TCB before the range", tcbJjk, tcb.copy(number = 137.0)),
            Triple("TCB JJK 271 beats TCB after the range", tcbJjkEnd, tcb.copy(number = 272.0)),
            Triple("Everyday Heroes beats Viz", everydayHeroes, viz),
            Triple("Uncut beats all-ages", uncut, allAges),
            Triple("All-ages beats Viz", allAges, viz),
            Triple("1r0n beats TCB JJK", oneR0n, tcbJjk),
            Triple("TCB JJK beats MangaPlus", tcbJjk, mangaPlus),
            Triple("Uncut beats 1r0n", uncut, oneR0n),
            Triple("Viz beats a generic source", viz, Item()),
            Triple("remastering adds a quality-source marginal", Item(source = "s9c35e1d534", group = "Remastered"), quality),
            Triple("a quality source beats a generic source", quality, Item()),
            Triple("a volume beats no volume", Item(volume = 1.0), Item(volume = null)),
            Triple("a quality source with volume beats the same source without volume", quality.copy(volume = 1.0), quality.copy(volume = null)),
            Triple("a clean body beats a dirty body", Item(isCleanBody = true), Item(isCleanBody = false)),
            Triple("a clean quality source beats a dirty quality source", quality.copy(isCleanBody = true), quality.copy(isCleanBody = false)),
            Triple("width 784 beats 783", Item(width = 784, size = 500.0, pages = 20), Item(width = 783, size = 500.0, pages = 20)),
            Triple("width 799 beats 784", Item(width = 799, size = 500.0, pages = 20), Item(width = 784, size = 500.0, pages = 20)),
            Triple("width 800 beats 799", Item(width = 800, size = 500.0, pages = 20), Item(width = 799, size = 500.0, pages = 20)),
            Triple("width 999 beats 800", Item(width = 999, size = 500.0, pages = 20), Item(width = 800, size = 500.0, pages = 20)),
            Triple("width 1000 beats 999", Item(width = 1000, size = 500.0, pages = 20), Item(width = 999, size = 500.0, pages = 20)),
            Triple("width 1001 beats 1000", Item(width = 1001, size = 500.0, pages = 20), Item(width = 1000, size = 500.0, pages = 20)),
            Triple("width 1199 beats 1001", Item(width = 1199, size = 500.0, pages = 20), Item(width = 1001, size = 500.0, pages = 20)),
            Triple("width 1200 beats 1199", Item(width = 1200, size = 500.0, pages = 20), Item(width = 1199, size = 500.0, pages = 20)),
            Triple("width 1201 beats 1200", Item(width = 1201, size = 500.0, pages = 20), Item(width = 1200, size = 500.0, pages = 20)),
            Triple("width 1400 beats 1200", Item(width = 1400, size = 500.0, pages = 20), Item(width = 1200, size = 500.0, pages = 20)),
            Triple("width 1725 beats 1400", Item(width = 1725, size = 500.0, pages = 20), Item(width = 1400, size = 500.0, pages = 20)),
            Triple("width 2133 beats 1725", Item(width = 2133, size = 500.0, pages = 20), Item(width = 1725, size = 500.0, pages = 20)),
            Triple("width 2800 beats 2133", Item(width = 2800, size = 500.0, pages = 20), Item(width = 2133, size = 500.0, pages = 20)),
            Triple("width 4800 beats 2800", Item(width = 4800, size = 500.0, pages = 20), Item(width = 2800, size = 500.0, pages = 20)),
            Triple("width 4801 beats 4800", Item(width = 4801, size = 500.0, pages = 20), Item(width = 4800, size = 500.0, pages = 20)),
            Triple("known 400px beats generic unknown width", Item(width = 400), Item(width = null)),
            Triple("known 800px beats generic unknown width", Item(width = 800), Item(width = null)),
            Triple("known 1200px beats generic unknown width", Item(width = 1200), Item(width = null)),
            Triple("known 2800px beats generic unknown width", Item(width = 2800), Item(width = null)),
            Triple("MangaPlus unknown width beats generic unknown width", mangaPlus.copy(width = null), Item(width = null)),
            Triple("Comikey unknown width beats generic unknown width", comikey.copy(width = null), Item(width = null)),
            Triple("TCB unknown width beats generic unknown width", tcb.copy(width = null), Item(width = null)),
            Triple("WeebCentral unknown width beats generic unknown width", quality.copy(width = null), Item(width = null)),
            Triple("Viz unknown width beats generic unknown width", viz.copy(width = null), Item(width = null)),
            Triple("1r0n unknown width beats generic unknown width", oneR0n.copy(width = null), Item(width = null)),
            Triple("MangaPlus unknown width beats MangaPlus 1200px", mangaPlus.copy(width = null), mangaPlus),
            Triple("size 10 beats size 5", Item(size = 10.0), Item(size = 5.0)),
            Triple("size 20 beats size 10", Item(size = 20.0), Item(size = 10.0)),
            Triple("10 pages beats 20 pages", Item(pages = 10), Item(pages = 20)),
            Triple("20 pages beats 40 pages", Item(pages = 20), Item(pages = 40)),
            Triple("40 pages beats 80 pages", Item(pages = 40), Item(pages = 80)),
            Triple("width 900 beats width 1000 for BPP", Item(size = 5.0, pages = 40, width = 900), Item(size = 5.0, pages = 40, width = 1000)),
            Triple("width 1000 beats width 1200 for BPP", Item(size = 5.0, pages = 40, width = 1000), Item(size = 5.0, pages = 40, width = 1200)),
            Triple("width 1200 beats width 1400 for BPP", Item(size = 5.0, pages = 40, width = 1200), Item(size = 5.0, pages = 40, width = 1400)),
            Triple("width 1400 beats width 2000 for BPP", Item(size = 5.0, pages = 40, width = 1400), Item(size = 5.0, pages = 40, width = 2000)),
            Triple("ten megabytes over 20 pages beats five over 40", Item(size = 10.0, pages = 20), Item(size = 5.0, pages = 40)),
            Triple("ten megabytes over 30 pages beats five over 20", Item(size = 10.0, pages = 30), Item(size = 5.0, pages = 20)),
            Triple("75 percent conservation beats a failed split", Item(fullPages = 100, decimalPagesSum = 75, isCleanBody = true), Item(fullPages = 100, decimalPagesSum = 74, isCleanBody = false)),
            Triple("125 percent conservation beats a failed split", Item(fullPages = 100, decimalPagesSum = 125, isCleanBody = true), Item(fullPages = 100, decimalPagesSum = 126, isCleanBody = false)),
            Triple("known full pages beat unknown full pages", Item(fullPages = 100, decimalPagesSum = 100, isCleanBody = true), Item(fullPages = null, decimalPagesSum = 100, isCleanBody = true)),
            Triple("group rank 0 beats rank 1", Item(groupRank = 0), Item(groupRank = 1)),
            Triple("group rank 1 beats rank 2", Item(groupRank = 1), Item(groupRank = 2)),
            Triple("group rank 2 beats rank 8", Item(groupRank = 2), Item(groupRank = 8)),
            Triple("group rank 8 beats rank 100", Item(groupRank = 8), Item(groupRank = 100)),
            Triple("group rank 100 beats rank 1000", Item(groupRank = 100), Item(groupRank = 1000)),
            Triple("15 likes beat zero likes", Item(likes = 15), Item(likes = 0)),
            Triple("20 likes beat 5 likes", Item(likes = 20), Item(likes = 5)),
            Triple("100 likes beat 20 likes", Item(likes = 100), Item(likes = 20)),
            Triple("1000 likes beat 100 likes", Item(likes = 1_000), Item(likes = 100)),
            Triple("a complete upload beats a partial upload", Item(partial = false), Item(partial = true)),
        )

        assertTrue("expected at least 50 golden pairwise invariants", goldenPairs.size >= 50)
        goldenPairs.forEach { (name, higher, lower) -> assertHigher(name, higher, lower) }
    }

    @Test
    fun `one thousand random property pairs have no ranking inversions`() {
        val random = Random(0x5E1E7)
        repeat(1_000) { iteration ->
            val base = Item(
                size = random.nextDouble(1.0, 8.0),
                pages = random.nextInt(15, 40),
                width = random.nextInt(400, 6_001),
                likes = random.nextInt(0, 10_000),
                groupRank = random.nextInt(0, 1_000),
            )
            val (higher, lower) = when (random.nextInt(5)) {
                0 -> {
                    val lowerWidth = random.nextInt(400, 6_000)
                    val higherWidth = random.nextInt(lowerWidth + 1, 6_001)
                    val saturated = base.copy(size = 1_000.0, pages = 20)
                    saturated.copy(width = higherWidth) to saturated.copy(width = lowerWidth)
                }
                1 -> {
                    val lowerSize = random.nextDouble(0.1, 8.0)
                    val higherSize = lowerSize + random.nextDouble(0.1, 3.0)
                    base.copy(size = higherSize) to base.copy(size = lowerSize)
                }
                2 -> {
                    val lowerPages = random.nextInt(15, 40)
                    base.copy(pages = lowerPages) to base.copy(pages = lowerPages + random.nextInt(1, 30))
                }
                3 -> {
                    val lowerLikes = random.nextInt(0, 10_000)
                    base.copy(likes = lowerLikes + random.nextInt(1, 10_000)) to base.copy(likes = lowerLikes)
                }
                else -> {
                    val higherRank = random.nextInt(0, 1_000)
                    val lowerRank = higherRank + random.nextInt(1, 1_000)
                    base.copy(groupRank = higherRank) to base.copy(groupRank = lowerRank)
                }
            }
            val higherScore = score(higher)
            val lowerScore = score(lower)
            assertTrue("iteration $iteration produced a non-finite score", higherScore.isFinite() && lowerScore.isFinite())
            assertTrue(
                "iteration $iteration reversed a property ordering: higher=$higher/$higherScore lower=$lower/$lowerScore",
                higherScore >= lowerScore,
            )
        }
    }

    @Test
    fun `toonkotsu schema supports scanlator aliases and policy-neutral helpers`() {
        val customRules = SelExpr.compile(
            """
            candidate: pages == null or pages > 0
            let hasGenres = not empty(genres)
            let isBareDec = isDecimal and frac(number) > 0 and not hasWord(chapter, 'extra', 'omake') and not hasPrevChapter and not hasNextChapter
            hide 'bare-decimal': isBareDec
            score: (hasGenres and hasWord(genres, 'long strip') ? 100 : 0) + (hasCompact(scanlator, 'yenpress') ? 500 : 0) + (preferredScanlators != null and (scanlator in preferredScanlators) ? 50 : 0) + (seriesMedianMbPerPage ?? 0) * 10 + sameNumberGroups
            label 'Compact': hasCompact(scanlator, 'yenpress')
            """.trimIndent(),
            CHAPTER_RULE_VARIABLES,
        )

        val frame = customRules.newFrame()
        frame.set("scanlator", "Yen-Press")
        frame.set("preferredScanlators", listOf("Yen-Press"))
        frame.set("genres", listOf("Action", "Long-Strip"))
        frame.set("chapter", "Chapter 5.10")
        frame.set("pages", 20)
        frame.set("number", 5.10)
        frame.set("isDecimal", true)
        frame.set("hasPrevChapter", false)
        frame.set("hasNextChapter", false)
        frame.set("seriesMedianMbPerPage", 1.5)
        frame.set("sameNumberGroups", 2)

        assertTrue(customRules.hides(frame))
        assertEquals(667.0, customRules.score(frame), 1e-6)
        assertEquals(listOf("Compact"), customRules.matchedLabels(frame))
    }

    @Test
    fun `toonkotsu schema supports isVolume groupChapters keep dedup and dedupKey`() {
        val rules = SelExpr.compile(
            """
            hide: groupChapters == 1
            keep: group == 'Official'
            dedup: not isVolume
            dedupKey: volume != null ? volume + ':' + number : number
            """.trimIndent(),
            CHAPTER_RULE_VARIABLES,
        )

        val frame = rules.newFrame()
        frame.set("group", "Official")
        frame.set("groupChapters", 1)
        frame.set("isVolume", false)
        frame.set("volume", 2.0)
        frame.set("number", 0.0)

        assertFalse(rules.hides(frame))
        assertTrue(rules.dedups(frame))
        assertEquals("2.0:0.0", rules.dedupKey(frame))
    }

    @Test
    fun `toonkotsu schema supports dedupUnit dedupSticky and bucketDecimalPagesSum`() {
        val rules = SelExpr.compile(
            """
            dedup: not isVolume
            dedupKey: floor(number)
            dedupUnit: isDecimal ? group : null
            dedupSticky: 100
            score: bucketDecimalPagesSum
            """.trimIndent(),
            CHAPTER_RULE_VARIABLES,
        )

        val frame = rules.newFrame()
        frame.set("group", "Group A")
        frame.set("isVolume", false)
        frame.set("isDecimal", true)
        frame.set("number", 10.1)
        frame.set("bucketDecimalPagesSum", 24)

        assertEquals("Group A", rules.dedupUnit(frame))
        assertEquals(100.0, rules.dedupSticky(frame))
        assertEquals(24.0, rules.score(frame), 1e-6)
        assertEquals("Group A", rules.explain(frame).dedupUnit)
        assertEquals(100.0, rules.explain(frame).dedupSticky)
    }

    @Test
    fun `toonkotsu schema supports new bucket facts views unitScore and when else chains`() {
        val rules = SelExpr.compile(
            """
            when type == 'Manhwa' {
                score('type'): 100
            } else {
                score('type'): 10
            }
            dedup: not isVolume
            dedupKey: floor(number)
            dedupUnit: isDecimal ? group : null
            dedupSticky(dwell = 3): 150
            score('facts'): (isBucketCleanBody ? 20 : 0) + (hasVolumeCollision ? 5 : 0) + (sameGroupIntegerPages ?? 0) + count(sameGroup, u -> not u.partial)
            unitScore: minOf(unit, u -> u.score) + (extractNum(chapter, '/part\\s*(\\d+)/i') ?? 0)
            """.trimIndent(),
            CHAPTER_RULE_VARIABLES,
        )

        assertTrue(rules.usesViews)
        assertTrue(rules.hasUnitScoreRules)
        assertTrue(rules.policyDependsOn("hasVolumeCollision"))
    }
}
