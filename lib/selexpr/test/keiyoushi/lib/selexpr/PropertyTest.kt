package keiyoushi.lib.selexpr

import io.kotest.property.Arb
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

private val variables: Map<String, VariableType> = mapOf(
    "group" to VariableType.STRING,
    "title" to VariableType.STRING,
    "pages" to VariableType.NUMBER,
    "size" to VariableType.NUMBER,
    "width" to VariableType.NUMBER,
    "ageDays" to VariableType.NUMBER,
    "likes" to VariableType.NUMBER,
    "partial" to VariableType.BOOLEAN,
)

private val sharedLets = """
    let w = width != null and width > 0 ? min(width, 16000) : 0
    let q = w > 0 and pages != null and pages > 0 and size != null and size > 0 ? clamp((8 * size * 1048576) / (pages * w * w + 1048576), 0, 1) : 0
    let s2 = likes != null and likes > 0 ? 4 * likes / (likes + 15) : 0
    let s3 = ageDays != null and ageDays >= 0 ? exp(-0.01 * ageDays) : 0.5
    let s4 = pages != null ? ln(1 + pages) : 0
    let b1 = group == 'Flame'
    let b2 = title != null and hasWord(title, 'archer', 'genius')
    let b3 = partial
""".trimIndent()

private val likeScoreLines = listOf(
    "score: q * 10 + s2 + s3",
    "score: s2 + 3 * s3 - s4 / 2",
    "score: s2 * s4 + (b2 ? 2.5 : 0)",
)

private val plainScoreLines = listOf(
    "score: q * 2 + (b1 ? 5 : 0)",
    "score: 8 * q",
    "score: s3 * s4 + (b2 ? 2.5 : 0)",
)

private val tierLines = listOf(
    "tier(100): b1 or b2",
    "tier(50): not b3",
    "tier(200): b1 and not b2",
)

private val vetoLines = listOf(
    "veto(1000): b3 and q < 0.1",
    "veto(500): pages != null and pages < 2",
    "veto(100): not b1 and not b2 and b3",
)

private val hideLines = listOf(
    "hide: b3 and b1",
    "hide: pages != null and pages <= 0",
    "hide: b2 and q > 0.8",
)

// Inputs are ASCII, so a plain [^a-z0-9] split mirrors the engine's token definition.
private val TOKEN_SEPARATOR = Regex("[^a-z0-9]+")

internal fun Random.choice(vararg values: Any?): Any? = values[nextInt(values.size)]

internal fun Random.pickLines(pool: List<String>, count: Int): List<String> =
    pool.shuffled(this).take(count)

private class RandomFrame(rnd: Random, bindLikes: Boolean) {
    val bindings: Map<String, Any?> = buildMap {
        put("group", rnd.choice(null, "Flame", "Random Group", "flame"))
        put("title", rnd.choice(null, "Genius Archer's Livestreaming", "some random title", "ARCHER!"))
        put("pages", rnd.choice(null, 0.0, 1.0, 5.0, 20.0))
        put("size", rnd.choice(null, 0.2, 1.2, 30.0))
        put("width", rnd.choice(null, 600.0, 800.0, 1600.0))
        put("ageDays", rnd.choice(null, 0.0, 0.5, 30.0, 400.0))
        put("partial", rnd.nextBoolean())
        if (bindLikes) put("likes", rnd.choice(null, 1.0, 10.0, 500.0))
    }
}

class PropertyTest {

    @Test
    fun `random rule programs compile and evaluate cleanly`() {
        runTest {
            checkAll(250, Arb.int(1, 1_000_000)) { seed ->
                val rnd = Random(seed)
                val usesLikes = rnd.nextBoolean()
                val source = buildString {
                    appendLine(sharedLets)
                    val scorePool = if (usesLikes) likeScoreLines else plainScoreLines
                    rnd.pickLines(scorePool, 1 + rnd.nextInt(2)).forEach(::appendLine)
                    rnd.pickLines(tierLines, rnd.nextInt(tierLines.size + 1)).forEach(::appendLine)
                    rnd.pickLines(vetoLines, rnd.nextInt(vetoLines.size + 1)).forEach(::appendLine)
                    rnd.pickLines(hideLines, rnd.nextInt(hideLines.size + 1)).forEach(::appendLine)
                }

                val rules = SelExpr.compile(source, variables)
                val frame = rules.newFrame()
                val bindings = RandomFrame(rnd, bindLikes = usesLikes).bindings
                frame.clear()
                bindings.forEach { (name, value) ->
                    if (name in rules.variables) frame.set(name, value)
                }

                // Arbitrary rule/fragment combinations must evaluate without throwing.
                rules.score(frame)
                rules.hides(frame)
            }
        }
    }

    @Test
    fun `aho corasick matcher agrees with plain substring scan`() {
        val words = listOf("flame", "lames", "archer", "scan", "asura", "hive", "kagane", "mtl")
        runTest {
            checkAll(100, Arb.int(1, 1_000_000)) { seed ->
                val rnd = Random(seed)
                val patterns = words.filter { rnd.nextBoolean() }.ifEmpty { listOf(words.first()) }
                val matcher = AhoCorasickMatcher(patterns)

                val text = buildString {
                    repeat(rnd.nextInt(0, 20)) {
                        when (rnd.nextInt(4)) {
                            0 -> append(words[rnd.nextInt(words.size)])
                            1 -> append(words[rnd.nextInt(words.size)].uppercase())
                            2 -> append(rnd.choice(' ', '-', '.', '_', '/'))
                            else -> append('a' + rnd.nextInt(26))
                        }
                    }
                }

                assertEquals(
                    "text='$text' patterns=$patterns",
                    patterns.any { text.lowercase().contains(it) },
                    matcher.matches(text),
                )
            }
        }
    }

    @Test
    fun `normalize is idempotent over hostile unicode`() {
        val chars = listOf(
            'é', 'ñ', 'İ', 'ı', 'ẞ', 'ß', 'ﬁ', 'Å',
            '\u0301', '\u200B', '\uFEFF', ' ', '-', '_', '.', 'A', 'z', '0', '\u3000',
        )
        runTest {
            checkAll(200, Arb.list(Arb.element(chars), 0..40)) { input ->
                val once = Values.normalize(input.joinToString(""))!!
                val twice = Values.normalize(once)!!

                // Standalone non-Latin combining marks are preserved by design; only
                // Latin diacritics are stripped, so idempotence is the exact contract.
                assertEquals("input: '$once'", twice, once)
                assertTrue(once.none { it.isUpperCase() })
            }
        }
    }

    @Test
    fun `hasWord matches an independent token reference on hostile inputs`() {
        val words = listOf("flame", "lames", "archer", "arch", "scan", "scans", "asura", "hive", "manga", "plus", "all", "ages", "k", "kagane", "mtl")
        val separators = listOf(" ", "  ", "-", "_", ".", "，", "·")
        runTest {
            checkAll(300, Arb.int(1, 1_000_000)) { seed ->
                val random = Random(seed)

                fun randomText(): String = (0 until random.nextInt(0, 7)).joinToString("") {
                    val word = words[random.nextInt(words.size)]
                    val decorated = if (random.nextInt(4) == 0) word.uppercase() else word
                    decorated + separators[random.nextInt(separators.size)]
                }

                // Independent formulation: contiguous token-equality via stdlib windowed.
                fun tokens(value: String): List<String> = Values.normalize(value)!!
                    .split(TOKEN_SEPARATOR)
                    .filter { it.isNotEmpty() }

                val haystack = randomText()
                val needle = (0 until random.nextInt(1, 4)).joinToString(" ") { words[random.nextInt(words.size)] }

                val haystackTokens = tokens(haystack)
                val needleTokens = tokens(needle)
                assertEquals(
                    "haystack='$haystack' needle='$needle'",
                    needleTokens.isNotEmpty() && haystackTokens.windowed(needleTokens.size).contains(needleTokens),
                    Values.hasWord(haystack, needle),
                )
                assertFalse(Values.hasWord(haystack, null))
                assertFalse(Values.hasWord(null, needle))
            }
        }
    }

    @Test
    fun `compiled hasWord rules agree with runtime hasWord on hostile text`() {
        val words = listOf("flame", "lames", "archer", "arch", "scan", "scans", "asura", "hive", "manga", "plus", "all", "ages", "k", "kagane", "mtl")
        val separators = listOf(" ", "  ", "-", "_", ".", "，", "·", "[", "]", "(", ")", "/", "'", "!", "–", "\u200B")
        runTest {
            checkAll(250, Arb.int(1, 1_000_000)) { seed ->
                val random = Random(seed)

                fun randomText(): String = (0 until random.nextInt(0, 7)).joinToString("") {
                    val word = words[random.nextInt(words.size)]
                    val decorated = if (random.nextInt(4) == 0) word.uppercase() else word
                    decorated + separators[random.nextInt(separators.size)]
                }

                val haystack = randomText()
                val needle = (0 until random.nextInt(1, 3)).joinToString(" ") { words[random.nextInt(words.size)] }

                val rules = SelExpr.compile("hide: hasWord(group, '$needle')", mapOf("group" to VariableType.STRING))
                assertTrue("literal needles must compile to the indexed matcher", rules.program.matcherCount > 0)
                val frame = rules.newFrame()
                frame.set("group", haystack)
                assertEquals(
                    "haystack='$haystack' needle='$needle'",
                    Values.hasWord(haystack, needle),
                    rules.hides(frame),
                )
            }
        }
    }
}
