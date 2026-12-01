package keiyoushi.lib.selexpr

/** Raised for every user-facing SelExpr compile or evaluation error. */
public class SelExprException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Static type of a host variable used while compiling rules. */
public enum class VariableType {
    UNKNOWN,
    BOOLEAN,
    NUMBER,
    STRING,
    LIST,
}

/**
 * Compiler and evaluator for the small expression language used by chapter
 * ranking rules.
 */
public object SelExpr {
    /**
     * Compiles [source] against [knownVariables].
     *
     * Rules are line-oriented. A line may define a lexical binding with
     * `let name = expression`, reject ineligible uploads with
     * `candidate: expression`, hide matching items with `hide: expression`,
     * contribute a numeric expression with `score: expression`, or contribute
     * a fixed amount when a Boolean expression is true (`10: expression`,
     * `tier(10): expression`, and `veto(10): expression`).
     */
    public fun compile(source: String, knownVariables: Set<String>): Rules = compile(
        source = source,
        knownVariables = knownVariables.associateWith { VariableType.UNKNOWN },
    )

    /**
     * Compiles [source] against host variables with static [VariableType]s.
     * Typed variables let the compiler reject a numeric expression in a
     * Boolean position and a Boolean expression in a numeric position.
     */
    public fun compile(source: String, knownVariables: Map<String, VariableType>): Rules {
        if (containsLegacyHideComment(source)) {
            throw SelExprException("The legacy '/* hide */' rule is no longer supported; use 'hide: <expression>'")
        }
        val program = try {
            Syntax.Compiler(knownVariables).compile(source)
        } catch (error: StackOverflowError) {
            throw IllegalArgumentException("Rule expression nesting depth is too deep", error)
        }
        return Rules(program)
    }

    private fun containsLegacyHideComment(source: String): Boolean {
        var index = 0
        while (index < source.length) {
            when {
                source[index] == '\'' || source[index] == '"' -> {
                    val quote = source[index]
                    index++
                    while (index < source.length) {
                        if (source[index] == '\\') {
                            index += 2
                        } else if (source[index++] == quote) {
                            break
                        }
                    }
                }
                source.startsWith("//", index) -> {
                    index = source.indexOf('\n', index).let { if (it < 0) source.length else it }
                }
                source.startsWith("/*", index) -> {
                    val end = source.indexOf("*/", index + 2)
                    if (end < 0) return false
                    if (source.substring(index + 2, end).trim().equals("hide", ignoreCase = true)) return true
                    index = end + 2
                }
                else -> index++
            }
        }
        return false
    }
}

internal fun Rules.bindFrame(bindings: Map<String, Any?>): EvaluationFrame = newFrame().apply {
    program.variableSlots.forEach { (name, _) ->
        if (bindings.containsKey(name)) set(name, bindings[name])
    }
}

/** True when any keep rule matches [bindings]. */
public fun Rules.keeps(bindings: Map<String, Any?>): Boolean = keeps(bindFrame(bindings))

/** True when deduplication applies to [bindings]. */
public fun Rules.dedups(bindings: Map<String, Any?>): Boolean = dedups(bindFrame(bindings))

/** Evaluates the active `dedupKey:` rule for [bindings], or returns null. */
public fun Rules.dedupKey(bindings: Map<String, Any?>): Any? = dedupKey(bindFrame(bindings))

/** Evaluates the active `dedupUnit:` rule for [frame], or returns null. */
public fun Rules.dedupUnit(frame: EvaluationFrame): Any? = evaluateGatedKeyRules(
    rules = program.dedupUnitRules,
    evaluate = { evaluate(it, frame) },
    normalize = ::normalizeDedupKey,
)

/** Evaluates the active `dedupUnit:` rule for [bindings], or returns null. */
public fun Rules.dedupUnit(bindings: Map<String, Any?>): Any? = dedupUnit(bindFrame(bindings))

/** Evaluates the active `dedupSticky:` score margin for [frame], or returns null. */
public fun Rules.dedupSticky(frame: EvaluationFrame): Double? = dedupStickyWithDwell(frame).first

/** Evaluates the active `dedupSticky:` score margin for [bindings], or returns null. */
public fun Rules.dedupSticky(bindings: Map<String, Any?>): Double? = dedupSticky(bindFrame(bindings))

/** Evaluates the active `dedupSticky:` `(margin, dwell)` pair for [frame]. */
public fun Rules.dedupStickyWithDwell(frame: EvaluationFrame): Pair<Double?, Int?> = evaluateDedupSticky(
    rules = program.dedupStickyRules,
    evaluate = { evaluate(it, frame) },
)

/** Evaluates the active `dedupSticky:` dwell count for [frame], or returns null. */
public fun Rules.dedupStickyDwell(frame: EvaluationFrame): Int? = dedupStickyWithDwell(frame).second

/** Evaluates the active `dedupSticky:` dwell count for [bindings], or returns null. */
public fun Rules.dedupStickyDwell(bindings: Map<String, Any?>): Int? = dedupStickyDwell(bindFrame(bindings))

/** Evaluates the active `unitScore:` rule for [frame], or returns null. */
public fun Rules.unitScore(frame: EvaluationFrame): Double? = evaluateGatedKeyRules(
    rules = program.unitScoreRules,
    evaluate = { evaluate(it, frame) },
    normalize = ::normalizeUnitScore,
) as Double?
