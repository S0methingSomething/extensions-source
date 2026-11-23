package keiyoushi.lib.chapterpolicy

import keiyoushi.lib.selexpr.SelExpr
import keiyoushi.lib.selexpr.VariableType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
}
