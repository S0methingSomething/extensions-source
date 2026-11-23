package keiyoushi.lib.selexpr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Contract tests for runtime-only branches the rule-level suites cannot reach:
 * builtin argument edge cases, every compiler/lexer error message, bucket-fact
 * boundaries, and the compiled-rules cache lifecycle.
 */
class EngineContractTest {

    // Reified so the cast is runtime-checked instead of an unchecked generic cast.
    private inline fun <reified T : Any> call(name: String, arguments: List<Any?>): T? = Values.call(name, arguments) as? T

    @Test
    fun `min max and abs handle missing null and string arguments`() {
        assertEquals(null, call<Double>("min", emptyList()))
        assertEquals(null, call<Double>("max", listOf(1.0, null)))
        assertEquals(5.0, call<Double>("max", listOf("5", 2))!!, 0.0)
        assertEquals(2.0, call<Double>("min", listOf(3L, 2f))!!, 0.0)
        assertEquals(null, call<Double>("abs", emptyList()))
        assertEquals(3.0, call<Double>("abs", listOf("-3"))!!, 0.0)
        assertThrows(Exception::class.java) { Values.call("abs", listOf("abc")) }
    }

    @Test
    fun `clamp returns null when any bound is missing`() {
        assertEquals(null, call<Double>("clamp", listOf(null, 1.0, 2.0)))
        assertEquals(null, call<Double>("clamp", listOf(5.0, null, 2.0)))
        assertEquals(null, call<Double>("clamp", listOf(5.0, 1.0, null)))
        assertEquals(2.0, call<Double>("clamp", listOf(5.0, 1.0, 2.0))!!, 0.0)
    }

    @Test
    fun `matches rejects non string values and patterns`() {
        assertEquals(false, call<Boolean>("matches", listOf(5, "/a/")))
        assertEquals(false, call<Boolean>("matches", listOf("a", 5)))
        assertEquals(false, call<Boolean>("matches", listOf(null, "/a/")))
        assertEquals(false, call<Boolean>("matches", listOf("abc")))
    }

    @Test
    fun `math builtins return null for NaN arguments`() {
        assertEquals(null, call<Double>("exp", listOf(Double.NaN)))
        assertEquals(null, call<Double>("ln", listOf(Double.NaN)))
        assertEquals(null, call<Double>("sigmoid", listOf(Double.NaN, 0.0, 1.0)))
        assertEquals(null, call<Double>("sqrt", listOf(Double.NaN)))
        assertEquals(null, call<Double>("pow", listOf(Double.NaN, 2.0)))
        assertEquals(null, call<Double>("tanh", listOf(Double.NaN)))
        assertEquals(null, call<Double>("log1p", listOf(Double.NaN)))
        assertEquals(null, call<Double>("log10", listOf(Double.NaN)))
        assertEquals(null, call<Double>("softplus", listOf(Double.NaN)))
        assertEquals(null, call<Double>("exp", listOf(null)))
    }

    @Test
    fun `coalesce skips NaN numbers and all null argument lists`() {
        assertEquals(5.0, call<Double>("coalesce", listOf(Double.NaN, 5.0))!!, 0.0)
        assertEquals(null, call<Double>("coalesce", listOf(null, null)))
    }

    @Test
    fun `norm rejects non string inputs`() {
        assertEquals(null, call<String>("norm", listOf(5)))
        assertEquals(null, call<String>("norm", emptyList()))
    }

    @Test
    fun `hasWord and hasGroup reject null haystacks and wordless needles`() {
        assertEquals(false, call<Boolean>("hasWord", listOf(null, "flame")))
        assertEquals(false, call<Boolean>("hasWord", listOf("Flame Scans", 5)))
        assertEquals(false, call<Boolean>("hasGroup", listOf(null, "flame")))
        assertEquals(false, call<Boolean>("hasGroup", listOf("Flame Scans", "!!!")))
    }

    @Test
    fun `includes handles non string haystacks lists and needles`() {
        assertEquals(false, call<Boolean>("includes", listOf(5, "x")))
        assertEquals(false, call<Boolean>("includes", listOf("abc", 5)))
        assertEquals(true, call<Boolean>("includes", listOf(listOf("Alpha Chapter", 5), "alpha")))
        assertEquals(false, call<Boolean>("includes", listOf(listOf(5), "x")))
    }

    @Test
    fun `value helpers classify nulls NaN and collections`() {
        assertTrue(Values.isTruthy(listOf(1)))
        assertFalse(Values.isTruthy(emptyList<Int>()))
        assertFalse(Values.isTruthy(0.0))
        assertFalse(Values.isTruthy(Double.NaN))
        assertFalse(Values.valuesEqual(true, 1.0))
        assertFalse(Values.valuesEqual("a", "A"))
        assertEquals(null, Values.compareOrdered("NaN", 1.0))
        assertTrue(Values.compareOrdered("2", 1.0)!! > 0)
        assertFalse(Values.contains(null, "a"))
        assertFalse(Values.contains(5, "a"))
        assertTrue(Values.contains(listOf(1, 2), 2))
        assertTrue(Values.contains(listOf("A"), "a"))
        assertFalse(Values.contains(listOf("A"), 1))
    }

    @Test
    fun `asNumber converts every numeric shape and rejects the rest`() {
        assertEquals(5.0, Values.asNumber(5L), 0.0)
        assertEquals(3.0, Values.asNumber(3), 0.0)
        assertEquals(2.5, Values.asNumber(2.5f), 0.0)
        assertEquals(1.0, Values.asNumber(true), 0.0)
        assertEquals(0.0, Values.asNumber(false), 0.0)
        val notANumber = assertThrows(Exception::class.java) { Values.asNumber("abc") }
        assertTrue(notANumber.message!!.contains("'abc' is not a number"))
        assertThrows(Exception::class.java) { Values.asNumber(listOf(1)) }
    }

    @Test
    fun `compileRegex accepts plain patterns and flag combinations`() {
        assertTrue(compileRegex("abc").containsMatchIn("xabcx"))
        assertTrue(compileRegex("a/b").containsMatchIn("a/b"))
        assertTrue(compileRegex("/./s").containsMatchIn("\n"))
        assertTrue(compileRegex("/^b/m").containsMatchIn("a\nb"))
        assertTrue(compileRegex("/a b/x").containsMatchIn("ab"))
        val badFlags = assertThrows(Exception::class.java) { compileRegex("/a/q") }
        assertTrue(badFlags.message!!.contains("Invalid regex flags 'q'"))
        val badPattern = assertThrows(Exception::class.java) { compileRegex("/a[/") }
        assertTrue(badPattern.message!!.contains("Invalid regex"))
    }

    @Test
    fun `canonical groups strip suffixes only when identity remains`() {
        assertEquals(null, Values.canonicalGroup(null))
        assertEquals("comics", Values.canonicalGroup("Comics"))
        assertEquals("toons", Values.canonicalGroup("Toons"))
        assertEquals("flames", Values.canonicalGroup("Flame's Scans"))
        assertEquals(setOf("flameasura", "flame", "asura"), Values.canonicalGroupVariants("Flame & Asura"))
        assertTrue(Values.hasGroupMatches("Asura & Flame Scans", setOf("flame", "asura")))
        assertFalse(Values.hasGroupMatches("Blue Scans", setOf("flame")))
    }

    @Test
    fun `word corpus turns punctuation into token boundaries`() {
        assertEquals(null, Values.wordCorpus(null))
        assertEquals("asura scans", Values.wordCorpus("[Asura] Scans!"))
        assertEquals("", Values.wordCorpus("!!!"))
    }

    @Test
    fun `compiler errors carry statement line numbers`() {
        val cases = listOf(
            "when group == 'a' { score: 1 } junk" to "Unexpected tokens after the 'when' block",
            "allow 5: true" to "Expected a quoted rule name after 'allow'",
            "allow 'x' true" to "Expected ':' after the rule name 'x'",
            "let x" to "Expected 'let <name> = <expression>'",
            "let 5 = 1" to "Expected a name after 'let'",
            "let abs = 1" to "Cannot shadow the built-in 'abs'",
            "let x 5 5" to "Expected '=' after 'let x'",
            "tier" to "Expected 'tier(<number>): <expression>'",
            "tier 5 x: 1" to "Expected '(' after 'tier'",
            "tier(-5): 1" to "'tier' needs a non-negative number",
            "tier(5 5): 1" to "Expected ')' after 'tier' amount",
            "tier(1e999): 1" to "'tier' needs a finite number",
            "tier(5) 5: 1" to "Expected ':' after 'tier' amount",
            "score: 1 2" to "Unexpected trailing tokens",
            "score: 1 +" to "Unexpected end of expression",
            "score: * 5" to "Unexpected token '*'",
            "score: includes()" to "includes() needs a haystack and at least one needle",
            "score: includes(group)" to "includes() needs a haystack and at least one needle",
            "score: matches(group)" to "matches() needs a value and a '/pattern/flags' string",
            "score: min()" to "min() needs at least one argument",
            "score: hasWord()" to "hasWord() needs a haystack and at least one needle",
            "score: hasWord(group)" to "hasWord() needs a haystack and at least one needle",
            "score: coalesce()" to "coalesce() needs at least one argument",
            "score: 1e" to "Invalid number '1e'",
            "hide: group == 'abc" to "Unclosed string literal",
            "score: 1 @ 2" to "Unexpected character '@'",
            "10 '': 1" to "Rule name must not be blank",
            "-10 '': 1" to "Rule name must not be blank",
        )
        cases.forEach { (source, expected) ->
            val error = assertThrows(Exception::class.java) { SelExpr.compile(source, setOf("group")) }
            val message = error.message ?: "<no message>"
            assertTrue("'$source' -> $message", message.contains(expected))
        }
    }

    @Test
    fun `typed variables reject wrong directive and expression types`() {
        val numeric = assertThrows(Exception::class.java) {
            SelExpr.compile("pages + 1", mapOf("pages" to VariableType.NUMBER))
        }
        assertTrue(numeric.message!!.contains("Numeric expressions require the 'score:' directive"))

        val booleanScore = assertThrows(Exception::class.java) {
            SelExpr.compile("score: official", mapOf("official" to VariableType.BOOLEAN))
        }
        assertTrue(booleanScore.message!!.contains("Expected a numeric expression, but found a Boolean expression"))

        val stringScore = assertThrows(Exception::class.java) {
            SelExpr.compile("score: group", mapOf("group" to VariableType.STRING))
        }
        assertTrue(stringScore.message!!.contains("Expected a numeric expression"))
    }

    @Test
    fun `bindings may not shadow host variables and empty programs are rejected`() {
        val duplicate = assertThrows(Exception::class.java) {
            SelExpr.compile("let group = 1", setOf("group"))
        }
        assertTrue(duplicate.message!!.contains("Binding 'group' is already defined"))

        // A let-only program is legal (bindings count), but a source without
        // any statement at all is not.
        val empty = assertThrows(Exception::class.java) {
            SelExpr.compile("// nothing but a comment", setOf("group"))
        }
        assertTrue(empty.message!!.contains("No rules found"))
    }

    @Test
    fun `lexer supports escapes exponents and separators in numbers`() {
        val rules = SelExpr.compile(
            // Backslashes stay literal in a raw string, so the rule source
            // still carries SelExpr's own escapes (\' and \n).
            """
            hide: title == 'a\'b'
            score: title == 'a\nb' ? 2 : 0
            score: 1.5e2 + 1_000 /* inline */ + 1
            """.trimIndent(),
            setOf("title"),
        )
        assertEquals(1153.0, rules.score(mapOf("title" to "a\nb")), 0.0)
        assertTrue(rules.hides(mapOf("title" to "a'b")))
        assertFalse(rules.hides(mapOf("title" to "ab")))
    }

    @Test
    fun `literal operands fold at compile time`() {
        val orFolded = SelExpr.compile("hide: false or group == 'a'", setOf("group"))
        assertTrue(orFolded.hides(mapOf("group" to "a")))
        assertFalse(orFolded.hides(mapOf("group" to "b")))

        val andFolded = SelExpr.compile("hide: true and group == 'a'", setOf("group"))
        assertTrue(andFolded.hides(mapOf("group" to "a")))
        assertFalse(andFolded.hides(mapOf("group" to "b")))

        val ternaryFolded = SelExpr.compile("score: (1 == 1) ? 5 : 0", setOf("group"))
        assertEquals(5.0, ternaryFolded.score(mapOf("group" to "a")), 0.0)

        val elseFolded = SelExpr.compile("score: (1 == 2) ? 5 : 0", setOf("group"))
        assertEquals(0.0, elseFolded.score(mapOf("group" to "a")), 0.0)
    }

    @Test
    fun `frames tolerate binding different value types to one slot`() {
        val rules = SelExpr.compile("score: v == 'x' ? 1 : 2", setOf("v"))
        val frame = rules.newFrame()
        frame.set("v", "x")
        assertEquals(1.0, rules.score(frame), 0.0)
        frame.set("v", 5.0)
        assertEquals(2.0, rules.score(frame), 0.0)
    }

    @Test
    fun `candidates hides and labels accept binding maps`() {
        val rules = SelExpr.compile(
            """
            candidate: group == 'a'
            hide 'Stale': partial
            label 'Tagged': official
            score: 1
            """.trimIndent(),
            setOf("group", "partial", "official"),
        )
        assertTrue(rules.candidates(mapOf("group" to "a")))
        assertFalse(rules.candidates(mapOf("group" to "b")))
        assertTrue(rules.hides(mapOf("partial" to true)))
        assertEquals(listOf("Tagged"), rules.matchedLabels(mapOf("official" to true)))
    }

    @Test
    fun `compiled rules cache returns the same instance until cleared`() {
        val cache = CompiledRulesCache(setOf("x"))
        val first = cache.getOrCompile("score: x ?? 1")
        assertSame(first, cache.getOrCompile("score: x ?? 1"))
        cache.clear()
        assertNotSame(first, cache.getOrCompile("score: x ?? 1"))
        assertThrows(IllegalArgumentException::class.java) { CompiledRulesCache(setOf("x"), maxSize = 0) }
    }

    private data class Ch(
        val n: Double?,
        val vol: String?,
        val group: String?,
        val pages: Int?,
        val partial: Boolean = false,
    )

    private fun index(vararg items: Ch) = BucketIndex(
        items = items.toList(),
        number = { it.n },
        volume = { it.vol },
        group = { it.group },
        pages = { it.pages },
        partial = { it.partial },
    )

    @Test
    fun `decimal buckets keep the max pages per distinct decimal`() {
        val full = Ch(5.0, "1", "G", 100)
        val dec1 = Ch(5.5, "1", "G", 40)
        val dec2 = Ch(5.5, "1", "G", 50)
        val dec3 = Ch(5.6, "1", "G", 30)
        val bucket = index(full, dec1, dec2, dec3)
        val facts = bucket.facts(dec1)
        assertTrue(facts.isDecimal)
        assertEquals(2, facts.parts)
        assertEquals(80, facts.decimalPagesSum)
        assertEquals(100, facts.fullPages)
        assertTrue(facts.fullExists)
        assertTrue(facts.fullSameGroup)
        assertTrue(facts.isCleanBody)
    }

    @Test
    fun `clean body check holds exactly at the 75 and 125 percent bounds`() {
        val atLower = Ch(5.5, "1", "G", 75)
        val lower = index(Ch(5.0, "1", "G", 100), atLower)
        assertTrue(lower.facts(atLower).isCleanBody)

        val under = Ch(5.5, "1", "G", 74)
        assertFalse(index(Ch(5.0, "1", "G", 100), under).facts(under).isCleanBody)

        val atUpper = Ch(5.5, "1", "G", 125)
        assertTrue(index(Ch(5.0, "1", "G", 100), atUpper).facts(atUpper).isCleanBody)

        val over = Ch(5.5, "1", "G", 126)
        assertFalse(index(Ch(5.0, "1", "G", 100), over).facts(over).isCleanBody)
    }

    @Test
    fun `full pages is the local maximum and exists only per volume`() {
        val localFull = Ch(5.0, "1", "G", 120)
        val otherVolume = Ch(5.5, "2", "G", 30)
        val bucket = index(
            Ch(5.0, "1", "G", 100),
            localFull,
            otherVolume,
        )
        val fullFacts = bucket.facts(localFull)
        assertEquals(120, fullFacts.fullPages)
        assertTrue(fullFacts.fullExists)

        val otherFacts = bucket.facts(otherVolume)
        assertTrue(otherFacts.fullExistsAnyVolume)
        assertFalse(otherFacts.fullExists)
        assertEquals(null, otherFacts.fullPages)
        assertFalse(otherFacts.fullSameGroup)
    }

    @Test
    fun `page sums are group local and unindexed items get empty facts`() {
        val g1 = Ch(5.5, "1", "G1", 40)
        val g2 = Ch(5.5, "1", "G2", 50)
        val bucket = index(g1, g2)
        assertEquals(40, bucket.facts(g1).decimalPagesSum)
        assertEquals(50, bucket.facts(g2).decimalPagesSum)

        val empty = bucket.facts(Ch(9.5, "1", "G1", 10))
        assertFalse(empty.isDecimal)
        assertEquals(0, empty.parts)
        assertFalse(empty.fullExists)
        assertFalse(empty.fullExistsAnyVolume)
        assertEquals(null, empty.fullPages)
        assertEquals(0, empty.decimalPagesSum)
    }

    @Test
    fun `partial uploads are not fulls and broken numbers are skipped`() {
        val decimal = Ch(5.5, "1", "G", 40)
        val bucket = index(
            Ch(5.0, "1", "G", null, partial = true),
            decimal,
            Ch(0.5, "1", "G", 10),
            Ch(null, "1", "G", 10),
        )
        val facts = bucket.facts(decimal)
        assertFalse(facts.fullExists)
        assertEquals(null, facts.fullPages)
        assertFalse(facts.isCleanBody)
        assertEquals(40, facts.decimalPagesSum)
    }

    @Test
    fun `matcher fields traverse every haystack node shape`() {
        val cases = listOf(
            "score: includes('Flame Scans', 'flame') ? 1 : 0" to 1.0,
            "score: includes([group], 'flame') ? 1 : 0" to 1.0,
            "score: includes(group != 'a' ? group : title, 'flame') ? 1 : 0" to 1.0,
            "score: includes(group == 'a' ? group : title, 'flame') ? 1 : 0" to 0.0,
            "score: includes(-pages, 'flame') ? 1 : 0" to 0.0,
            "let f = group\nscore: includes(f, 'flame') ? 1 : 0" to 1.0,
            "score: includes(group, 'flame') ? 1 : 0" to 1.0,
        )
        cases.forEach { (source, expected) ->
            val rules = SelExpr.compile(source, setOf("group", "title", "pages"))
            val bindings = mapOf<String, Any?>("group" to "Flame Scans", "title" to "Chapter", "pages" to 1.0)
            assertEquals("'$source'", expected, rules.score(bindings), 0.0)
        }
    }

    @Test
    fun `typed directives reject string list and null expressions`() {
        val cases = listOf(
            "hide: title" to "Expected a Boolean expression",
            "hide: tags" to "Expected a Boolean expression",
            "hide: null" to "Expected a Boolean expression",
            "score: null" to "Expected a numeric expression",
            "score: tags" to "Expected a numeric expression",
        )
        cases.forEach { (source, expected) ->
            val error = assertThrows(Exception::class.java) {
                SelExpr.compile(
                    source,
                    mapOf("title" to VariableType.STRING, "tags" to VariableType.LIST),
                )
            }
            assertTrue("'$source' -> ${error.message ?: "<no message>"}", error.message!!.contains(expected))
        }
    }

    @Test
    fun `fold attempts keep non constant comparisons intact`() {
        val rules = SelExpr.compile("score: 1 < 2 ? 1 : 0", setOf("x"))
        assertEquals(1.0, rules.score(emptyMap()), 0.0)
        val unfolded = SelExpr.compile("hide: group == 'a' and false", setOf("group"))
        assertFalse(unfolded.hides(mapOf("group" to "a")))
        val stringConcat = SelExpr.compile("score: ('a' + group) == 'aFlame' ? 1 : 0", setOf("group"))
        assertEquals(1.0, stringConcat.score(mapOf("group" to "Flame")), 0.0)
        // Numbers render as doubles, so 1 + "Flame" concatenates to "1.0Flame".
        val mixedConcat = SelExpr.compile("score: (1 + group) == '1.0Flame' ? 1 : 0", setOf("group"))
        assertEquals(1.0, mixedConcat.score(mapOf("group" to "Flame")), 0.0)
    }

    @Test
    fun `lexer handles signed exponents and rejects lone bit operators`() {
        assertEquals(100.0, SelExpr.compile("score: 1e+2", setOf("x")).score(emptyMap()), 0.0)
        assertEquals(0.01, SelExpr.compile("score: 1E-2", setOf("x")).score(emptyMap()), 0.0)
        val ampersand = assertThrows(Exception::class.java) { SelExpr.compile("score: 1 & 2", setOf("x")) }
        assertTrue(ampersand.message!!.contains("Unexpected character '&'"))
        val pipe = assertThrows(Exception::class.java) { SelExpr.compile("score: 1 | 2", setOf("x")) }
        assertTrue(pipe.message!!.contains("Unexpected character '|'"))
    }

    @Test
    fun `strings protect braces comment markers and escapes from statement scanning`() {
        val escaped = SelExpr.compile("score: title == 'it\\'s here' ? 1 : 0", setOf("title"))
        assertEquals(1.0, escaped.score(mapOf("title" to "it's here")), 0.0)

        val commentMarkers = SelExpr.compile("score: title == '/* x */ http://a' ? 1 : 0", setOf("title"))
        assertEquals(1.0, commentMarkers.score(mapOf("title" to "/* x */ http://a")), 0.0)

        val bracesInHeader = SelExpr.compile("when group == 'a{b' { score: 1 }", setOf("group"))
        assertEquals(1.0, bracesInHeader.score(mapOf("group" to "a{b")), 0.0)
        val closeBraceInHeader = SelExpr.compile("when group == 'a}b' { score: 1 }", setOf("group"))
        assertEquals(1.0, closeBraceInHeader.score(mapOf("group" to "a}b")), 0.0)
    }

    @Test
    fun `rule metadata descriptions are accepted in every legacy position`() {
        val parenDesc = SelExpr.compile("score('bonus') \"why not\": 5", setOf("x"))
        assertEquals(5.0, parenDesc.score(emptyMap()), 0.0)

        val legacyDesc = SelExpr.compile("veto(300, 'penalty') \"extra\": pages == null", setOf("pages"))
        val explanation = legacyDesc.explain(mapOf("pages" to null))
        val penalty = explanation.rules.single { it.id == "penalty" }
        assertEquals("extra", penalty.description)
        assertEquals(-300.0, penalty.contribution!!, 0.0)

        val tierDesc = SelExpr.compile("tier('elite', 2500) \"top tier\": true", setOf("x"))
        val tiered = tieredExplanation(tierDesc)
        assertEquals("top tier", tiered.first)
        assertEquals("elite", tiered.second)
    }

    private fun tieredExplanation(rules: Rules): Pair<String, String> {
        val explanation = rules.explain(emptyMap<String, Any?>())
        val tier = requireNotNull(explanation.winningTier)
        return requireNotNull(tier.description) to requireNotNull(tier.id)
    }

    @Test
    fun `hasGroup resolves runtime only needles through the fallback path`() {
        val rules = SelExpr.compile("score: hasGroup(group, title) ? 1 : 0", setOf("group", "title"))
        assertEquals(1.0, rules.score(mapOf("group" to "Flame Scans", "title" to "Flame")), 0.0)
        assertEquals(0.0, rules.score(mapOf("group" to "Flame Scans", "title" to "Hive")), 0.0)
    }

    @Test
    fun `blank allow names are rejected like every other rule name`() {
        val error = assertThrows(Exception::class.java) { SelExpr.compile("allow '': true", setOf("group")) }
        assertTrue(error.message!!.contains("Rule name must not be blank"))
    }

}