package keiyoushi.lib.selexpr

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Locale

class HeavyRulesTest {

    private val defaultLocale = Locale.getDefault()

    @Before
    fun setTurkishLocale() {
        Locale.setDefault(Locale.forLanguageTag("tr-TR"))
    }

    @After
    fun restoreLocale() {
        Locale.setDefault(defaultLocale)
    }

    @Test
    fun `compiles and evaluates hundreds of rules and let bindings`() {
        val source = buildString {
            appendLine("let l0 = value")
            for (index in 1 until 300) {
                appendLine("let l$index = l${index - 1} + 1")
            }
            repeat(300) {
                appendLine("1: value >= 0")
            }
            appendLine("score: l299")
        }

        val rules = SelExpr.compile(source, variables())
        val frame = rules.newFrame().apply { set("value", 1.0) }

        assertEquals(600.0, rules.score(frame), 0.0)
        assertTrue(rules.score(frame).isFinite())
    }

    @Test
    fun `supports more than sixty four literal patterns on one field`() {
        val patterns = (0 until 100).map { "needle-$it!" }
        val direct = SelExpr.compile(
            "1: includes(group, ${patterns.joinToString { "'$it'" }})",
            variables(),
        )
        assertEquals(1.0, direct.score(mapOf("group" to "prefix needle-75! suffix")), 0.0)
        assertEquals(0.0, direct.score(mapOf("group" to "outside")), 0.0)

        val distributed = SelExpr.compile(
            patterns.joinToString("\n") { "1: includes(group, '$it')" },
            variables(),
        )
        assertEquals(1.0, distributed.score(mapOf("group" to "needle-75!")), 0.0)
        assertEquals(1.0, distributed.score(mapOf("group" to "needle-0!")), 0.0)
        assertEquals(0.0, distributed.score(mapOf("group" to "needle-100!")), 0.0)
    }

    @Test
    fun `public matcher keeps its long mask compatibility above sixty four patterns`() {
        val patterns = (0 until 65).map { "needle[$it]" }
        val matcher = AhoCorasickMatcher(patterns)

        assertEquals(1L, matcher.match("needle[0]"))
        assertEquals(0L, matcher.match("needle[64]"))
        assertTrue(matcher.matches("needle[64]"))
    }

    @Test
    fun `compiles and evaluates thousands of rules`() {
        val source = buildString {
            appendLine("let l0 = value")
            for (index in 1 until 500) {
                appendLine("let l$index = l${index - 1} + 1")
            }
            repeat(1_500) {
                appendLine("1: value >= 0")
            }
            appendLine("score: l499")
        }

        val rules = SelExpr.compile(source, variables())
        val frame = rules.newFrame().apply { set("value", 2.0) }

        assertEquals(2_001.0, rules.score(frame), 0.0)
        assertTrue(rules.score(frame).isFinite())
    }

    @Test
    fun `specializes a large program once`() {
        val source = buildString {
            appendLine("let l0 = value")
            for (index in 1 until 300) {
                appendLine("let l$index = l${index - 1} + 1")
            }
            repeat(200) {
                appendLine("1: title == 'Series'")
            }
            appendLine("score: l299")
        }
        val rules = SelExpr.compile(source, variables())
        val specialized = rules.specialize(mapOf("title" to "Series"))
        val frame = specialized.newFrame().apply { set("value", 1.0) }

        assertFalse("title" in specialized.variables)
        assertEquals(500.0, specialized.score(frame), 0.0)
    }

    @Test
    fun `reuses compiled heavy rules through the cache`() {
        val cache = CompiledRulesCache(variables())
        val firstSource = "1: value == 0"
        val first = cache.getOrCompile(firstSource)

        assertSame(first, cache.getOrCompile(firstSource))
        repeat(8) { index ->
            cache.getOrCompile("1: value == ${index + 1}")
        }

        assertNotSame(first, cache.getOrCompile(firstSource))
    }

    @Test
    fun `evaluates a large reusable frame`() {
        val source = (0 until 1_000).joinToString("\n") { "1: value >= 0" }
        val rules = SelExpr.compile(source, variables())
        val frame = rules.newFrame()

        repeat(200) { upload ->
            frame.set("value", upload.toDouble())
            assertEquals(1_000.0, rules.score(frame), 0.0)
        }
    }

    @Test
    fun `keeps matcher caches isolated by distinct fields`() {
        val fieldVariables = (0 until 100).associate { "field$it" to VariableType.STRING }
        val source = (0 until 100).joinToString("\n") { index ->
            "1: includes(field$index, 'needle$index')"
        }
        val rules = SelExpr.compile(source, fieldVariables)
        val frame = rules.newFrame()
        repeat(100) { index -> frame.set("field$index", "none") }
        frame.set("field42", "needle42")

        assertEquals(1.0, rules.score(frame), 0.0)
        assertFalse(rules.hides(frame))
    }

    @Test
    fun `rejects excessively deep let chains with a clear error`() {
        val source = buildString {
            appendLine("let l0 = value")
            for (index in 1 until 2_000) {
                appendLine("let l$index = l${index - 1} + 1")
            }
            appendLine("score: l1999")
        }

        val error = assertThrows(IllegalArgumentException::class.java) {
            SelExpr.compile(source, variables())
        }
        assertTrue(error.message!!.contains("depth"))
    }

    @Test
    fun `rejects excessively nested expressions with a clear error`() {
        val depth = 2_048
        val expression = "(".repeat(depth) + "value" + ")".repeat(depth)

        val error = assertThrows(IllegalArgumentException::class.java) {
            SelExpr.compile("score: $expression", variables())
        }
        assertTrue(error.message!!.contains("nesting depth"))
    }

    @Test(timeout = 15_000L)
    fun `evaluation memoizes fan-out let graphs`() {
        // Each binding is referenced twice; without per-node memoization the compile
        // and evaluation walks re-derive every subtree twice per level (2^26 nodes for depth 26).
        val depth = 26
        val numericSource = buildString {
            appendLine("let l0 = value")
            for (index in 1..depth) {
                appendLine("let l$index = l${index - 1} + l${index - 1}")
            }
            appendLine("score: l$depth")
        }
        val numericRules = SelExpr.compile(numericSource, variables())
        val numericFrame = numericRules.newFrame()
        numericFrame.set("value", 1.0)
        val expected = 1L shl depth

        assertEquals(expected.toDouble(), numericRules.score(numericFrame), 0.0)

        val booleanSource = buildString {
            appendLine("let l0 = title == 'hit'")
            for (index in 1..depth) {
                appendLine("let l$index = l${index - 1} and l${index - 1}")
            }
            appendLine("hide: not l$depth")
        }
        val booleanRules = SelExpr.compile(booleanSource, variables())
        val booleanFrame = booleanRules.newFrame()
        booleanFrame.set("title", "hit")

        assertFalse(booleanRules.hides(booleanFrame))
    }

    private fun variables(): Map<String, VariableType> = mapOf(
        "group" to VariableType.STRING,
        "title" to VariableType.STRING,
        "value" to VariableType.NUMBER,
    )
}
