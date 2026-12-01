package keiyoushi.lib.chapterpolicy

import keiyoushi.lib.selexpr.SelExpr
import keiyoushi.lib.selexpr.VariableType
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChapterPolicyTest {

    private class Item(
        val id: String,
        val title: String,
        val group: String,
        val number: Double?,
        val pages: Int? = 20,
        val partial: Boolean = false,
        val uploadedAt: Long? = 0L,
        val extra: String? = null,
    )

    private val variables = mapOf(
        "group" to VariableType.STRING,
        "title" to VariableType.STRING,
        "extra" to VariableType.STRING,
        "number" to VariableType.NUMBER,
        "pages" to VariableType.NUMBER,
        "partial" to VariableType.BOOLEAN,
        "ageDays" to VariableType.NUMBER,
        "likes" to VariableType.NUMBER,
    )

    private fun adapter(): ChapterAdapter<Item> = ChapterAdapter(
        id = { it.id },
        number = { it.number },
        volume = { null },
        group = { it.group },
        pages = { it.pages },
        isPartial = { it.partial },
        uploadedAtMillis = { it.uploadedAt },
        bindFields = { item, bind ->
            bind("group", item.group)
            bind("title", item.title)
            bind("extra", item.extra)
            bind("number", item.number)
            bind("pages", item.pages)
            bind("partial", item.partial)
        },
    )

    private fun policy(): ChapterPolicy<Item> = ChapterPolicy(variables, adapter())

    private fun items() = listOf(
        Item("a", "Chapter 1", "Alpha", 1.0, partial = false),
        Item("b", "Chapter 1", "Beta", 1.0, partial = true),
        Item("c", "Chapter 2", "Alpha", 2.0),
        Item("d", "Chapter 3", "Junk", 3.0),
    )

    private val now = 100L * 86_400_000L

    @Test
    fun `evaluate hides scores and labels per item`() {
        val rules = SelExpr.compile(
            """
            candidate: true
            hide: group == 'Junk'
            label 'Big': pages >= 10
            label 'Partial': partial
            score: 10 + (partial ? -5 : 0)
            """.trimIndent(),
            variables,
        )

        val source = items()
        val result = policy().evaluate(source, rules, now)

        assertEquals(setOf(source[3]), result.hidden)
        assertEquals(mapOf("a" to 10.0, "b" to 5.0, "c" to 10.0), result.scores.mapKeys { it.key.id })
        assertEquals(listOf("Big"), result.labels[source[0]])
        assertEquals(listOf("Big", "Partial"), result.labels[source[1]])
        assertFalse(result.scores.any { it.key.id == "d" })
        assertEquals(listOf("a", "b", "c", "d"), result.items.map { it.id })
        assertEquals(listOf("a", "b", "c"), result.visible.map { it.id })
    }

    @Test
    fun `candidate rules filter items before evaluation`() {
        val rules = SelExpr.compile(
            """
            candidate: group != 'Junk'
            score: 1
            """.trimIndent(),
            variables,
        )

        val result = policy().evaluate(items(), rules, now)

        assertEquals(listOf("a", "b", "c"), result.items.map { it.id })
        assertTrue(result.hidden.isEmpty())
    }

    @Test
    fun `likes are fetched once only when a rule needs them`() {
        var fetches = 0
        val likesProvider = {
            fetches++
            mapOf("a" to 7)
        }

        val noLikesRules = SelExpr.compile("candidate: true\nscore: 1", variables)
        val result = policy().evaluate(items(), noLikesRules, now, likesProvider)
        assertEquals(0, fetches)
        assertNull(result.likes)

        val likesRules = SelExpr.compile(
            """
            candidate: true
            score: likes + (likes > 5 ? 1 : 0)
            """.trimIndent(),
            variables,
        )
        val source = items()
        val liked = policy().evaluate(source, likesRules, now, likesProvider)
        assertEquals(1, fetches)
        assertEquals(mapOf("a" to 7), liked.likes)
        assertEquals(8.0, liked.scores[source[0]]!!, 0.0)
        assertEquals(0.0, liked.scores[source[2]]!!, 0.0)
    }

    @Test
    fun `forceLikes fetches likes without rules needing them`() {
        var fetches = 0
        val result = policy().evaluate(
            items(),
            SelExpr.compile("candidate: true\nscore: 1", variables),
            now,
            { fetches++; mapOf("b" to 3) },
            forceLikes = true,
        )

        assertEquals(1, fetches)
        assertEquals(mapOf("b" to 3), result.likes)
    }

    @Test
    fun `rules referencing likes force the fetch`() {
        val rules = SelExpr.compile("candidate: true\nhide: likes > 100", variables)
        assertTrue(policy().usesLikes(rules))

        var fetches = 0
        policy().evaluate(items(), rules, now, fetchLikes = { fetches++; mapOf("a" to 200) })
        assertEquals(1, fetches)
    }

    @Test
    fun `ageDays binds clamped fractional days and null when absent`() {
        val clampRules = SelExpr.compile(
            """
            candidate: true
            score: ageDays == 1.5 ? 1 : 0
            """.trimIndent(),
            variables,
        )
        // Future uploads clamp to age 0; a 1.5-day-old upload matches exactly.
        val samples = listOf(
            Item("future", "t", "g", 1.0, uploadedAt = now + 86_400_000L / 2),
            Item("past", "t", "g", 1.0, uploadedAt = now - 86_400_000L * 3 / 2),
        )
        val result = policy().evaluate(samples, clampRules, now)
        assertEquals(0.0, result.scores[samples[0]]!!, 0.0)
        assertEquals(1.0, result.scores[samples[1]]!!, 0.0)

        val absentRules = SelExpr.compile(
            """
            candidate: true
            score: ageDays == null ? 2 : 0
            """.trimIndent(),
            variables,
        )
        val noTime = listOf(Item("n", "t", "g", 1.0, uploadedAt = null))
        val absent = policy().evaluate(noTime, absentRules, now)
        assertEquals(2.0, absent.scores[noTime[0]]!!, 0.0)
        assertNull(chapterAgeDays(now, null))
        assertEquals(1.5, chapterAgeDays(now, now - 86_400_000L * 3 / 2)!!, 0.0)
    }

    @Test
    fun `bucket facts bind only when referenced`() {
        val factVariables = mapOf(
            "group" to VariableType.STRING,
            "number" to VariableType.NUMBER,
            "isDecimal" to VariableType.BOOLEAN,
            "parts" to VariableType.NUMBER,
        )
        val factsRules = SelExpr.compile(
            """
            candidate: true
            score: isDecimal ? 1 : 0
            """.trimIndent(),
            factVariables,
        )
        // 1.0 + 1.5 decimals in the same bucket ⇒ the decimal item gets isDecimal=true.
        val decimals = listOf(
            Item("full", "t", "g", 1.0),
            Item("dec", "t", "g", 1.5),
        )
        val evaluated = ChapterPolicy(factVariables, adapter()).evaluate(decimals, factsRules, now)
        assertEquals(1.0, evaluated.scores[decimals[1]]!!, 0.0)
        assertEquals(0.0, evaluated.scores[decimals[0]]!!, 0.0)
    }

    @Test
    fun `without rules only forceLikes applies and nothing is hidden`() {
        val result = policy().evaluate(items(), null, now, { mapOf("a" to 1) })
        assertTrue(result.hidden.isEmpty())
        assertTrue(result.scores.isEmpty())
        assertNull(result.likes)

        val forced = policy().evaluate(items(), null, now, { mapOf("a" to 1) }, forceLikes = true)
        assertEquals(mapOf("a" to 1), forced.likes)
    }

    @Test
    fun `format chapter labels applies the template`() {
        assertEquals("[A B]", formatChapterLabels("[{labels}]", listOf("A", "B")))
        assertEquals("", formatChapterLabels("[{labels}]", emptyList()))
        assertEquals("", formatChapterLabels("  ", listOf("A")))
    }

    @Test
    fun `series baselines and expanded bucket facts bind via STANDARD_CHAPTER_RULE_VARIABLES`() {
        val rules = SelExpr.compile(
            """
            candidate: pages == null or pages > 0
            score: seriesChapterCount * 100 + seriesMedianPages * 10 + seriesMedianWidth + seriesMedianMbPerPage * 100 + (hasNextChapter ? 1 : 0) + sameNumberGroups
            """.trimIndent(),
            STANDARD_CHAPTER_RULE_VARIABLES,
        )
        data class RichItem(
            val id: String,
            val number: Double,
            val group: String,
            val pages: Int,
            val sizeMb: Double,
            val widthPx: Int,
        )
        val items = listOf(
            RichItem("1", 1.0, "G1", 10, 5.0, 800), // 0.5 MB/p
            RichItem("2", 1.0, "G2", 20, 20.0, 1200), // 1.0 MB/p
            RichItem("3", 2.0, "G1", 30, 60.0, 1600), // 2.0 MB/p
        )
        val policy = ChapterPolicy(
            variables = STANDARD_CHAPTER_RULE_VARIABLES,
            adapter = ChapterAdapter<RichItem>(
                id = { it.id },
                number = { it.number },
                volume = { null },
                group = { it.group },
                pages = { it.pages },
                isPartial = { false },
                uploadedAtMillis = { null },
                bindFields = { item, bind ->
                    bind("pages", item.pages)
                    bind("number", item.number)
                    bind("group", item.group)
                },
                sizeMb = { it.sizeMb },
                widthPx = { it.widthPx },
            ),
        )
        val result = policy.evaluate(items, rules, now)
        // count=3 (300), medianPages=20 (200), medianWidth=1200, medianMbPerPage=1.0 (100), hasNext=1, sameNumberGroups=2 => 1803
        assertEquals(1803.0, result.scores[items[0]]!!, 1e-6)
        // item 2: hasNextChapter=false (0), sameNumberGroups=1 => 1801
        assertEquals(1801.0, result.scores[items[2]]!!, 1e-6)
    }

    @Test
    fun `series baselines exclude candidate-rejected items compute even medians and handle all-missing inputs`() {
        val rules = SelExpr.compile(
            """
            candidate: pages == null or pages > 2
            score: (seriesChapterCount * 1000) + (seriesMedianPages ?? -1) + (seriesMedianWidth ?? -1) + (seriesMedianMbPerPage ?? -1)
            """.trimIndent(),
            STANDARD_CHAPTER_RULE_VARIABLES,
        )
        data class RichItem(
            val id: String,
            val number: Double,
            val group: String,
            val pages: Int?,
            val sizeMb: Double?,
            val widthPx: Int?,
        )
        val policy = ChapterPolicy(
            variables = STANDARD_CHAPTER_RULE_VARIABLES,
            adapter = ChapterAdapter<RichItem>(
                id = { it.id },
                number = { it.number },
                volume = { null },
                group = { it.group },
                pages = { it.pages },
                isPartial = { false },
                uploadedAtMillis = { null },
                bindFields = { item, bind ->
                    bind("pages", item.pages)
                    bind("number", item.number)
                    bind("group", item.group)
                },
                sizeMb = { it.sizeMb },
                widthPx = { it.widthPx },
            ),
        )

        val promo = RichItem("promo", 1.0, "G1", 2, 0.2, 500)
        val zeroMetrics = RichItem("z", 2.0, "G1", 10, 0.0, 0)
        val validA = RichItem("a", 3.0, "G1", 20, 10.0, 1000) // 0.5 MB/p
        val validB = RichItem("b", 4.0, "G1", 30, 30.0, 1400) // 1.0 MB/p
        val validC = RichItem("c", 5.0, "G1", 40, 80.0, 1800) // 2.0 MB/p

        val evaluated = policy.evaluate(listOf(promo, zeroMetrics, validA, validB, validC), rules, now)
        // promo is dropped by candidate gate => 4 eligible items.
        // pages: [10, 20, 30, 40] -> median 25.0
        // widths: [1000, 1400, 1800] -> median 1400.0
        // mb/page: [0.5, 1.0, 2.0] -> median 1.0
        assertFalse(evaluated.scores.containsKey(promo))
        assertEquals(4000.0 + 25.0 + 1400.0 + 1.0, evaluated.scores[validA]!!, 1e-6)

        val missingOnly = listOf(RichItem("m1", 1.0, "G1", null, null, null))
        val emptyMetrics = policy.evaluate(missingOnly, rules, now)
        // count=1 (1000) + three nulls (-3) => 997.0
        assertEquals(997.0, emptyMetrics.scores[missingOnly[0]]!!, 1e-6)
    }

    @Test
    fun `groupChapters isVolume keep dedup dedupKey deduplicateByKey and evaluateAsync work together`() = runTest {
        data class Upload(
            val id: String,
            val number: Double,
            val group: String?,
            val isVolume: Boolean,
            val pages: Int,
        )

        val rules = SelExpr.compile(
            """
            candidate: pages > 0
            hide: groupChapters == 1
            keep: group == 'Official'
            dedup: not isVolume
            dedupKey: isVolume ? null : number
            score: (group == 'Official' ? 100 : 10) + (groupChapters ?? 0)
            """.trimIndent(),
            STANDARD_CHAPTER_RULE_VARIABLES,
        )
        val policy = ChapterPolicy(
            variables = STANDARD_CHAPTER_RULE_VARIABLES,
            adapter = ChapterAdapter<Upload>(
                id = { it.id },
                number = { it.number },
                volume = { null },
                group = { it.group },
                pages = { it.pages },
                isPartial = { false },
                uploadedAtMillis = { null },
                bindFields = { item, bind ->
                    bind("number", item.number)
                    bind("group", item.group)
                    bind("isVolume", item.isVolume)
                    bind("pages", item.pages)
                },
            ),
        )

        val official0 = Upload("off-0", 0.0, "Official", isVolume = false, pages = 20) // groupChapters=1 -> kept!
        val sniper0 = Upload("snp-0", 0.0, "Sniper", isVolume = false, pages = 20) // groupChapters=1 -> hidden!
        val bulkA1 = Upload("a1", 1.0, "Bulk", isVolume = false, pages = 20) // groupChapters=2 -> visible
        val bulkA2 = Upload("a2", 2.0, "Bulk", isVolume = false, pages = 20)
        val vol1 = Upload("v1", 1.0, "Official", isVolume = true, pages = 180) // isVolume=true -> dedup:false
        val ungrouped = Upload("u", 3.0, null, isVolume = false, pages = 15) // groupChapters=null
        val many = (10..80).map { Upload("m-$it", it.toDouble(), "Bulk", isVolume = false, pages = 15) }

        val input = listOf(official0, sniper0, bulkA1, bulkA2, vol1, ungrouped) + many
        val syncResult = policy.evaluate(input, rules, now)
        val asyncResult = policy.evaluateAsync(input, rules, now)

        assertEquals(syncResult.hidden, asyncResult.hidden)
        assertEquals(syncResult.scores, asyncResult.scores)
        assertEquals(syncResult.dedupKeys, asyncResult.dedupKeys)
        assertTrue(sniper0 in asyncResult.hidden)
        assertFalse(official0 in asyncResult.hidden)
        val dedupKeys = requireNotNull(asyncResult.dedupKeys)
        assertFalse(vol1 in dedupKeys)
        assertEquals(0.0, dedupKeys[official0])

        val merged = deduplicateByKey(
            items = asyncResult.visible,
            keyOf = { item -> dedupKeys[item] },
            winnerComparator = Comparator { l, r ->
                ChapterSelection.compareScoresDescending(asyncResult.scores.getValue(l), asyncResult.scores.getValue(r))
            },
        )
        assertTrue(official0 in merged)
        assertTrue(vol1 in merged)
        assertTrue(ungrouped in merged)
        assertEquals(input.size - 1, merged.size)
    }

    @Test
    fun `dedupUnit dedupSticky and bucketDecimalPagesSum work across parallel slices and deduplicateClusters`() = runTest {
        data class Upload(
            val id: String,
            val number: Double,
            val group: String,
            val pages: Int,
            val scoreOverride: Double? = null,
        )

        val rules = SelExpr.compile(
            """
            dedup: number >= 0
            dedupKey: floor(number)
            dedupUnit: frac(number) > 0 ? group : null
            dedupSticky: 100
            score: (group == 'A' ? 500 : 400) + (bucketDecimalPagesSum > 0 ? 1 : 0)
            """.trimIndent(),
            STANDARD_CHAPTER_RULE_VARIABLES,
        )
        val policy = ChapterPolicy(
            variables = STANDARD_CHAPTER_RULE_VARIABLES,
            adapter = ChapterAdapter<Upload>(
                id = { it.id },
                number = { it.number },
                volume = { null },
                group = { it.group },
                pages = { it.pages },
                isPartial = { false },
                uploadedAtMillis = { null },
                bindFields = { item, bind ->
                    bind("number", item.number)
                    bind("group", item.group)
                    bind("pages", item.pages)
                },
            ),
        )

        val bulk = (20..90).map { Upload("b-$it", it.toDouble(), "A", 20) }
        val dec1 = Upload("d1", 10.1, "A", 10)
        val dec2 = Upload("d2", 10.2, "B", 12)
        val syncResult = policy.evaluate(bulk + listOf(dec1, dec2), rules, now)
        val asyncResult = policy.evaluateAsync(bulk + listOf(dec1, dec2), rules, now)

        assertEquals(syncResult.dedupUnits, asyncResult.dedupUnits)
        assertEquals(syncResult.dedupStickyMargins, asyncResult.dedupStickyMargins)
        assertEquals("A", asyncResult.dedupUnits?.get(dec1))
        assertNull(asyncResult.dedupUnits?.get(bulk.first()))
        assertEquals(100.0, asyncResult.dedupStickyMargins?.get(dec1))
        // bucketDecimalPagesSum = 10 + 12 = 22 > 0 -> +1 on slot 10 items.
        assertEquals(501.0, asyncResult.scores.getValue(dec1), 1e-6)

        // Unit tests for deduplicateClusters: atomic split clusters + weakest-link + sticky hysteresis.
        val ch10A1 = Upload("10A1", 10.1, "A", 10, 650.0)
        val ch10A2 = Upload("10A2", 10.2, "A", 10, 650.0)
        val ch10B1 = Upload("10B1", 10.1, "B", 7, 500.0)
        val ch10B2 = Upload("10B2", 10.2, "B", 7, 500.0)
        val ch10B3 = Upload("10B3", 10.3, "B", 7, 500.0) // must also be dropped when A wins slot 10!

        val ch11C1 = Upload("11C1", 11.1, "C", 10, 900.0)
        val ch11C2 = Upload("11C2", 11.2, "C", 10, 100.0) // weakest link drags C down to 100
        val ch11D1 = Upload("11D1", 11.1, "D", 10, 400.0)
        val ch11D2 = Upload("11D2", 11.2, "D", 10, 400.0)

        val ch1A = Upload("1A", 1.0, "A", 20, 800.0)
        val ch1B = Upload("1B", 1.0, "B", 20, 500.0)
        val ch2A = Upload("2A", 2.0, "A", 20, 780.0)
        val ch2B = Upload("2B", 2.0, "B", 20, 850.0) // +70 <= 100 margin -> stick to A
        val ch3A = Upload("3A", 3.0, "A", 20, 780.0)
        val ch3B = Upload("3B", 3.0, "B", 20, 1000.0) // +220 > 100 margin -> switch to B
        val ch4A = Upload("4A", 4.0, "A", 20, 850.0) // +50 <= 100 margin -> stick to B
        val ch4B = Upload("4B", 4.0, "B", 20, 800.0)

        // Feed slots out of order to verify ascending orderKeyOf sorting for sticky hysteresis.
        val all = listOf(
            ch4A, ch4B,
            ch10A1, ch10A2, ch10B1, ch10B2, ch10B3,
            ch3A, ch3B,
            ch11C1, ch11C2, ch11D1, ch11D2,
            ch2A, ch2B,
            ch1A, ch1B,
        )
        val clustered = deduplicateClusters(
            items = all,
            keyOf = { kotlin.math.floor(it.number) },
            winnerComparator = Comparator { l, r ->
                ChapterSelection.compareScoresDescending(l.scoreOverride ?: 0.0, r.scoreOverride ?: 0.0)
            },
            unitOf = { if (it.number % 1.0 != 0.0) it.group else null },
            sticky = ClusterStickyConfig(
                scoreOf = { it.scoreOverride ?: 0.0 },
                groupOf = { it.group },
                marginOf = { 100.0 },
                orderKeyOf = { it.number },
                dwellOf = { 1 },
            ),
        )

        assertEquals(
            listOf("4B", "10A1", "10A2", "3B", "11D1", "11D2", "2A", "1A"),
            clustered.map { it.id },
        )
    }

    @Test
    fun `sticky dwell prevents 1-slot gap or spike hijack and ignores generic groups`() {
        data class Item(val id: String, val vol: Double?, val number: Double, val group: String?, val score: Double)

        val items = listOf(
            // Vol 1 Ch 1: A locks in.
            Item("1a", 1.0, 1.0, "GroupA", 800.0),
            Item("1b", 1.0, 1.0, "GroupB", 500.0),
            // Vol 1 Ch 2: GroupA missing (1-slot gap), GroupB wins Ch 2, activeGroup MUST remain GroupA.
            Item("2b", 1.0, 2.0, "GroupB", 850.0),
            // Vol 1 Ch 3: GroupA returns within margin (+80 <= 100) -> sticks to GroupA!
            Item("3a", 1.0, 3.0, "GroupA", 780.0),
            Item("3b", 1.0, 3.0, "GroupB", 860.0),
            // Vol 1 Ch 4: Unknown wins by huge margin -> ignored by normalizeClusterGroup, never locks or steals.
            Item("4u", 1.0, 4.0, "Unknown", 1200.0),
            Item("4a", 1.0, 4.0, "GroupA", 700.0),
            // Vol 1 Ch 5 & 6: GroupB wins 2 consecutive slots by > 100 -> dwell=2 switches activeGroup to GroupB!
            Item("5a", 1.0, 5.0, "GroupA", 500.0),
            Item("5b", 1.0, 5.0, "GroupB", 900.0),
            Item("6b", 1.0, 6.0, "GroupB", 900.0),
            Item("6a", 1.0, 6.0, "GroupA", 500.0),
            // Vol 1 Ch 7: GroupA ahead by +50 <= 100 -> now sticks to GroupB!
            Item("7a", 1.0, 7.0, "GroupA", 850.0),
            Item("7b", 1.0, 7.0, "GroupB", 800.0),
        )

        val result = deduplicateClusters(
            items = items,
            keyOf = { it.number },
            winnerComparator = Comparator { l, r -> ChapterSelection.compareScoresDescending(l.score, r.score) },
            sticky = ClusterStickyConfig(
                scoreOf = { it.score },
                groupOf = { it.group },
                marginOf = { 100.0 },
                orderKeyOf = { it.number },
                volumeOrderKeyOf = { it.vol },
            ),
        )

        assertEquals(
            listOf("1a", "2b", "3a", "4u", "5b", "6b", "7b"),
            result.map { it.id },
        )
    }

    @Test
    fun `views lambda aggregates unitScore and dedupSticky dwell evaluate end to end`() = runTest {
        data class Upload(
            val id: String,
            val number: Double,
            val group: String,
            val pages: Int,
            val partial: Boolean = false,
        )

        val rules = SelExpr.compile(
            """
            dedup: number >= 0
            dedupKey: floor(number)
            dedupUnit: frac(number) > 0 ? group : null
            dedupSticky(dwell = 2): 150
            score: (group == 'A' ? 600 : 500) + (any(sameGroup, u -> u.pages >= 30) ? 10 : 0)
            unitScore: minOf(unit, u -> u.score) + (sum(unit, u -> u.pages) >= 20 ? 300 : 0)
            """.trimIndent(),
            STANDARD_CHAPTER_RULE_VARIABLES,
        )
        val policy = ChapterPolicy(
            variables = STANDARD_CHAPTER_RULE_VARIABLES,
            adapter = ChapterAdapter<Upload>(
                id = { it.id },
                number = { it.number },
                volume = { null },
                group = { it.group },
                pages = { it.pages },
                isPartial = { it.partial },
                uploadedAtMillis = { null },
                bindFields = { item, bind ->
                    bind("number", item.number)
                    bind("group", item.group)
                    bind("pages", item.pages)
                },
            ),
        )

        val items = listOf(
            // Ch 1: A wins (600 vs 510 because B has a 30p chapter on Ch 2).
            Upload("1a", 1.0, "A", 20),
            Upload("1b", 1.0, "B", 20),
            // Ch 2: split A (10+10=20p -> unitScore 600+300=900) beats B (18p -> unitScore 510)!
            Upload("2a1", 2.1, "A", 10),
            Upload("2a2", 2.2, "A", 10),
            Upload("2b", 2.0, "B", 30),
        )
        val report = policy.evaluateAsync(items, rules, now)
        assertNotNull(report.unitScoreEvaluator)
        assertEquals(2, report.dedupStickyDwell?.get(items.first()))
        val merged = deduplicateClusters(
            items = report.visible,
            keyOf = { report.dedupKeys?.get(it) },
            winnerComparator = Comparator { l, r ->
                ChapterSelection.compareScoresDescending(report.scores.getValue(l), report.scores.getValue(r))
            },
            unitOf = { report.dedupUnits?.get(it) },
            sticky = ClusterStickyConfig(
                scoreOf = { report.scores.getValue(it) },
                groupOf = { it.group },
                marginOf = { report.dedupStickyMargins?.get(it) },
                orderKeyOf = { it.number },
                dwellOf = { report.dedupStickyDwell?.get(it) },
            ),
            unitScoreOf = report.unitScoreEvaluator,
        )
        assertEquals(listOf("1a", "2a1", "2a2"), merged.map { it.id })
    }
}
