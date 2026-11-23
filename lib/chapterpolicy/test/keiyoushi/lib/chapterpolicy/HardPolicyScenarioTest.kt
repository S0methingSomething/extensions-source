package keiyoushi.lib.chapterpolicy

import keiyoushi.lib.selexpr.SelExpr
import keiyoushi.lib.selexpr.VariableType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Multilayered scenarios across the policy engine and selection strategies:
 * bucket facts × likes × labels × candidates, non-transitive similarity chains,
 * NaN comparators and partial-row rules. Single-feature cases live elsewhere.
 */
class HardPolicyScenarioTest {

    private class Item(
        val id: String,
        val number: Double?,
        val group: String,
        val title: String,
        val pages: Int? = 20,
        val partial: Boolean = false,
        val uploadedAt: Long? = 0L,
    )

    private val factVariables = mapOf(
        "group" to VariableType.STRING,
        "number" to VariableType.NUMBER,
        "likes" to VariableType.NUMBER,
        "isDecimal" to VariableType.BOOLEAN,
        "parts" to VariableType.NUMBER,
        "fullExists" to VariableType.BOOLEAN,
        "fullSameGroup" to VariableType.BOOLEAN,
        "fullPages" to VariableType.NUMBER,
        "decimalPagesSum" to VariableType.NUMBER,
        "isCleanBody" to VariableType.BOOLEAN,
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
            bind("number", item.number)
        },
    )

    private fun policy(): ChapterPolicy<Item> = ChapterPolicy(factVariables, adapter())

    private fun items() = listOf(
        Item("full", 1.0, "G", "Chapter 1", pages = 20),
        Item("dec1", 1.5, "G", "Chapter 1.5"),
        Item("dec2", 1.7, "G", "Chapter 1.7"),
        Item("dec3", 1.9, "H", "Chapter 1.9"),
        Item("junk", 2.0, "G", "Chapter 2"),
    )

    private val now = 100L * 86_400_000L

    @Test
    fun `candidate gate bucket facts likes and labels compose in one evaluate`() {
        val rules = SelExpr.compile(
            """
            candidate: group != 'H'
            label 'Split': isDecimal and parts >= 2
            label 'Same Group Split': isDecimal and fullSameGroup
            hide: isDecimal and parts > 6
            score: (number ?? 0) + (likes ?? 0)
            """.trimIndent(),
            factVariables,
        )
        var fetches = 0
        val source = items()

        val result = policy().evaluate(
            source,
            rules,
            now,
            fetchLikes = {
                fetches++
                mapOf("dec1" to 3)
            },
        )

        // 'junk' has group G but number 2.0; 'dec3' is candidate-rejected (group H).
        assertEquals(listOf("full", "dec1", "dec2", "junk"), result.items.map { it.id })
        assertTrue(result.hidden.isEmpty())

        assertEquals(4.5, result.scores.getValue(source[1]), 0.0)
        assertEquals(1.7, result.scores.getValue(source[2]), 0.0)
        assertEquals(1.0, result.scores.getValue(source[0]), 0.0)
        // 'junk' is eligible (group G) and not hidden (it is not decimal), so it scores on its number alone.
        assertEquals(2.0, result.scores.getValue(source[4]), 0.0)

        // dec1/dec2 share the G bucket with the full upload; dec3 was rejected pre-index.
        assertEquals(listOf("Split", "Same Group Split"), result.labels[source[1]])
        assertEquals(listOf("Split", "Same Group Split"), result.labels[source[2]])
        // Non-hidden items without matches carry an empty label list, not null.
        assertEquals(emptyList<String>(), result.labels[source[0]])
        assertEquals(1, fetches)
    }

    @Test
    fun `hide and score rules sharing likes fetch exactly once and tolerate a null provider`() {
        val rules = SelExpr.compile(
            """
            candidate: true
            hide: likes > 1000000
            score: likes ?? 0
            """.trimIndent(),
            factVariables,
        )
        var fetches = 0
        val source = items()

        val result = policy().evaluate(source, rules, now, fetchLikes = { fetches++; null })

        assertEquals(1, fetches)
        assertNull(result.likes)
        assertEquals(5, result.scores.size)
        assertTrue(result.scores.values.all { it == 0.0 })
        assertTrue(result.hidden.isEmpty())
    }

    @Test
    fun `forceLikes with a provider binds real likes even when rules ignore them`() {
        val rules = SelExpr.compile(
            """
            candidate: true
            score: number ?? 0
            """.trimIndent(),
            factVariables,
        )

        val source = items()
        val result = policy().evaluate(
            source,
            rules,
            now,
            fetchLikes = { mapOf("dec1" to 9) },
            forceLikes = true,
        )

        assertEquals(mapOf("dec1" to 9), result.likes)
        // The score ignores likes entirely; every item scores on its number.
        assertEquals(5, result.scores.size)
        assertEquals(1.0, result.scores.getValue(source[0]), 0.0)
        assertEquals(1.9, result.scores.getValue(source[3]), 0.0)
    }

    @Test
    fun `filterCopies resolves non transitive similarity chains without dropping picks`() {
        data class CopyItem(val id: String, val number: Double, val mb: Double)

        fun isCopyOf(a: CopyItem, b: CopyItem): Boolean {
            if (a.number != b.number) return false
            val (low, high) = listOf(a.mb, b.mb).sorted()
            return high <= 1.6 * low
        }

        val visible = listOf(
            CopyItem("A", 1.0, 10.0),
            CopyItem("B", 1.0, 12.0),
            CopyItem("C", 1.0, 18.0),
        )
        val rowKey: (CopyItem) -> Double = { it.number }

        // A~B (12 <= 16), B~C (18 <= 19.2), but A!~C (18 > 16): non-transitive.
        val pickedA = filterCopies(visible, setOf(visible[0]), rowKey, { it.mb }, ::isCopyOf)
        assertEquals(setOf("A", "C"), pickedA.map { it.id }.toSet())

        val pickedB = filterCopies(visible, setOf(visible[1]), rowKey, { it.mb }, ::isCopyOf)
        // B picked: C is within 1.6× of B too (18 <= 19.2), and A is a copy of B —
        // the non-transitivity only shows in the C-picked case below.
        assertEquals(setOf("B"), pickedB.map { it.id }.toSet())

        val pickedC = filterCopies(visible, setOf(visible[2]), rowKey, { it.mb }, ::isCopyOf)
        assertEquals(setOf("A", "C"), pickedC.map { it.id }.toSet())
    }

    @Test
    fun `selectPicks applies NaN last partial first and one pick per row`() {
        data class Upload(val id: String, val number: Double, val partial: Boolean, val alt: Boolean)

        val uploads = listOf(
            Upload("a", 1.0, partial = false, alt = false),
            Upload("b", 1.0, partial = true, alt = false),
            Upload("c", 2.0, partial = false, alt = false),
            Upload("d", 1.0, partial = true, alt = true),
        )
        val scores = uploads.associateWith { Double.NaN }

        val picks = selectPicks(
            uploads,
            scores,
            partial = { it.partial },
            isAlt = { it.alt },
            rowKey = { it.number },
            sourceRank = { null },
        )

        // All-NaN scores fall back to partial asc then alt asc: a, c, b, d -> one per row.
        assertEquals(setOf("a", "c"), picks.map { it.id }.toSet())

        // A finite score always beats NaN regardless of partiality.
        val withFinite = uploads.associateWith { if (it.id == "b") 1.0 else Double.NaN }
        val repicked = selectPicks(
            uploads,
            withFinite,
            partial = { it.partial },
            isAlt = { it.alt },
            rowKey = { it.number },
            sourceRank = { null },
        )
        assertEquals(setOf("b", "c"), repicked.map { it.id }.toSet())
    }

    @Test
    fun `filterOnePerGroup keeps partials only in rows without complete picks`() {
        data class Upload(val id: String, val number: Double, val partial: Boolean)

        val visible = listOf(
            Upload("pA", 1.0, partial = true),
            Upload("cA", 1.0, partial = false),
            Upload("pB", 2.0, partial = true),
        )
        val picks = visible.toSet()

        val kept = filterOnePerGroup(visible, picks, { it.number }, { it.partial })
        assertEquals(setOf("cA", "pB"), kept.map { it.id }.toSet())
    }

    @Test
    fun `specialized series constants flow through the policy end to end`() {
        val rules = SelExpr.compile(
            """
            candidate: true
            label 'Jjk': hasWord(title, 'jujutsu kaisen')
            score: hasWord(title, 'jujutsu kaisen') ? 5 : 0
            """.trimIndent(),
            mapOf("title" to VariableType.STRING),
        )
        val source = listOf(
            Item("x", 1.0, "G", "Jujutsu Kaisen"),
            Item("y", 2.0, "G", "Other Story"),
        )

        // Local adapter binds title (guardedBinder skips undeclared vars elsewhere).
        val titleAdapter = ChapterAdapter<Item>(
            id = { it.id },
            number = { it.number },
            volume = { null },
            group = { it.group },
            pages = { it.pages },
            isPartial = { it.partial },
            uploadedAtMillis = { it.uploadedAt },
            bindFields = { item, bind ->
                bind("group", item.group)
                bind("number", item.number)
                bind("title", item.title)
            },
        )
        val unspecialized = ChapterPolicy(
            mapOf("title" to VariableType.STRING),
            titleAdapter,
        ).evaluate(source, rules, now)

        assertEquals(listOf("Jjk"), unspecialized.labels[source[0]])
        // Non-hidden items without matches carry an empty list, not null.
        assertEquals(emptyList<String>(), unspecialized.labels[source[1]])
        assertEquals(5.0, unspecialized.scores.getValue(source[0]), 0.0)
        assertEquals(0.0, unspecialized.scores.getValue(source[1]), 0.0)

        val specializedRules = rules.specialize(mapOf("title" to "Jujutsu Kaisen"))
        val specialized = policy().evaluate(source, specializedRules, now)

        assertEquals(listOf("Jjk"), specialized.labels[source[0]])
        assertEquals(listOf("Jjk"), specialized.labels[source[1]])
        assertEquals(5.0, specialized.scores.getValue(source[0]), 0.0)
        assertEquals(5.0, specialized.scores.getValue(source[1]), 0.0)
    }

    @Test
    fun `chapterAgeDays clamps future timestamps and keeps fractional precision`() {
        assertNull(chapterAgeDays(now, null))
        assertEquals(0.0, chapterAgeDays(now, now + 86_400_000L)!!, 0.0)
        assertEquals(1.5, chapterAgeDays(now, now - 86_400_000L * 3 / 2)!!, 0.0)
        assertEquals(0.0, chapterAgeDays(now, now)!!, 0.0)
    }
}
