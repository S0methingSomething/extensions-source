package keiyoushi.lib.chapterpolicy

import io.kotest.property.Arb
import io.kotest.property.arbitrary.int
import io.kotest.property.checkAll
import keiyoushi.lib.selexpr.SelExpr
import keiyoushi.lib.selexpr.VariableType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

private class PolicyItem(
    val id: String,
    val group: String,
    val number: Double,
    val partial: Boolean = false,
    val mb: Double = 1.0,
)

private val ruleVariables: Map<String, VariableType> = mapOf(
    "group" to VariableType.STRING,
    "number" to VariableType.NUMBER,
    "partial" to VariableType.BOOLEAN,
    "ageDays" to VariableType.NUMBER,
    "likes" to VariableType.NUMBER,
)

private fun adapter() = ChapterAdapter<PolicyItem>(
    id = { it.id },
    number = { it.number },
    volume = { null },
    group = { it.group },
    pages = { 20 },
    isPartial = { it.partial },
    uploadedAtMillis = { 0L },
    bindFields = { item, bind ->
        bind("group", item.group)
        bind("number", item.number)
        bind("partial", item.partial)
    },
)

private fun Random.items(): List<PolicyItem> = List(nextInt(1, 30)) { index ->
    PolicyItem(
        id = "u$index",
        group = choice("Alpha", "Beta", "Junk"),
        number = nextInt(1, 8).toDouble(),
        partial = nextBoolean(),
        mb = nextDouble(0.5, 3.0),
    )
}

private fun Random.choice(vararg values: String): String = values[nextInt(values.size)]

class PolicyPropertyTest {

    @Test
    fun `selectPicks keeps exactly one item per row and never drops rows`() {
        runBlocking {
            checkAll(200, Arb.int(1, 1_000_000)) { seed ->
                val rnd = Random(seed)
                val uploads = rnd.items()
                val scores = uploads.associateWith {
                    if (rnd.nextInt(8) == 0) Double.NaN else rnd.nextDouble(0.0, 100.0)
                }
                val picks = selectPicks(
                    uploads = uploads,
                    scores = scores,
                    partial = { it.partial },
                    isAlt = { false },
                    rowKey = { it.number },
                    sourceRank = { null },
                )

                assertTrue(picks.all { it in uploads })
                assertEquals(uploads.distinctBy { it.number }.size, picks.size)
            }
        }
    }

    @Test
    fun `score comparator orders finite scores descending and puts NaN last`() {
        runBlocking {
            checkAll(200, Arb.int(1, 1_000_000)) { seed ->
                val rnd = Random(seed)
                val left = rnd.nextDouble(-1000.0, 1000.0)
                val right = rnd.nextDouble(-1000.0, 1000.0)

                val ordering = ChapterSelection.compareScoresDescending(left, right)
                when {
                    left > right -> assertTrue("left $left should beat right $right", ordering < 0)
                    left < right -> assertTrue("right $right should beat left $left", ordering > 0)
                    else -> assertEquals(0, ordering)
                }

                assertTrue(ChapterSelection.compareScoresDescending(Double.NaN, left) > 0)
                assertTrue(ChapterSelection.compareScoresDescending(left, Double.NaN) < 0)
                assertEquals(0, ChapterSelection.compareScoresDescending(Double.NaN, Double.NaN))
            }
        }
    }

    @Test
    fun `filterCopies never removes picks and filterOnePerGroup stays within picks`() {
        runBlocking {
            checkAll(200, Arb.int(1, 1_000_000)) { seed ->
                val rnd = Random(seed)
                val uploads = rnd.items()
                val picks = uploads.filter { rnd.nextBoolean() }.toSet()
                val visible = uploads.filter { rnd.nextBoolean() }.ifEmpty { uploads }

                val copiesRemoved = filterCopies(
                    visibleUploads = visible,
                    picks = picks,
                    rowKeyNoGroup = { it.number },
                    size = { it.mb },
                    isCopyOf = { upload, kept ->
                        upload.number == kept.number && upload.mb <= 1.6 * kept.mb && upload.id != kept.id
                    },
                )
                assertTrue(
                    "picks were removed",
                    picks.filter { it in visible }.all { it in copiesRemoved },
                )
                assertTrue(copiesRemoved.all { it in visible })

                val onePerGroup = filterOnePerGroup(
                    visibleUploads = visible,
                    picks = picks,
                    rowKeyNoGroup = { it.number },
                    partial = { it.partial },
                )
                assertTrue(onePerGroup.all { it in picks && it in visible })
            }
        }
    }

    @Test
    fun `likes are fetched at most once for random item batches`() {
        val rules = SelExpr.compile(
            "hide: likes > 100\nscore: (number ?? 0) + (likes ?? 0)",
            ruleVariables,
        )
        runBlocking {
            checkAll(100, Arb.int(1, 1_000_000)) { seed ->
                val rnd = Random(seed)
                val uploads = rnd.items()
                var fetches = 0

                val report = ChapterPolicy(ruleVariables, adapter()).evaluate(
                    items = uploads,
                    rules = rules,
                    nowMillis = 0L,
                    fetchLikes = {
                        fetches++
                        uploads.associate { it.id to rnd.nextInt(0, 200) }
                    },
                )

                assertEquals(1, fetches)
                assertTrue(
                    "every item must be hidden or scored",
                    uploads.all { it in report.hidden || report.scores.containsKey(it) },
                )
            }
        }
    }
}
