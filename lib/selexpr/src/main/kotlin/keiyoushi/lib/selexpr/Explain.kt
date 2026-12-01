package keiyoushi.lib.selexpr

/** The role a compiled rule played in one evaluation. */
public enum class RuleKind {
    /** `score:` rule whose numeric result is summed. */
    SCORE,

    /** Weighted rule (`10: expr`) that adds its weight when it holds. */
    FIXED,

    /** `tier(N):` rule; only the heaviest fired tier contributes. */
    TIER,

    /** `veto(N):` rule; its (negative) weight is added when it fires. */
    VETO,

    /** `hide:` rule. */
    HIDE,

    /** `keep:` rule (overrides `hide:`). */
    KEEP,

    /** `dedup:` selection rule. */
    DEDUP,

    /** `dedupKey:` grouping key rule. */
    DEDUP_KEY,

    /** `dedupUnit:` atomic split-cluster rule. */
    DEDUP_UNIT,

    /** `dedupSticky:` sticky-group score margin rule. */
    DEDUP_STICKY,

    /** `unitScore:` Pass-2 cluster score rule. */
    UNIT_SCORE,

    /** `candidate:` gate rule; all of them must hold for an item to be eligible. */
    CANDIDATE,

    /** `label 'Text':` rule. */
    LABEL,
}

/**
 * The outcome of a single compiled rule for one evaluated item.
 *
 * [contribution] is the amount the rule added to the final score (null for
 * rules that do not score). [fired] is true when the rule's compiled
 * condition held. [suppressed] is true when the rule's own condition held
 * but a `when` gate or an `allow` override kept it from applying.
 */
public data class RuleTrace(
    val id: String?,
    val description: String?,
    val kind: RuleKind,
    /** Label text; only set for [RuleKind.LABEL]. */
    val label: String?,
    /** Configured weight; only set for FIXED, TIER and VETO (veto weights are negative). */
    val weight: Double?,
    val contribution: Double?,
    val fired: Boolean,
    val suppressed: Boolean,
)

/** The tier that won and contributed its weight to the score. */
public data class TierTrace(
    val id: String?,
    val description: String?,
    val weight: Double,
)

/**
 * Step-by-step breakdown of one evaluation of a compiled rule set, for
 * debugging why an item received its score or hide decision. [rules]
 * preserves declaration order across every rule kind.
 */
public data class Explanation(
    val score: Double,
    val hidden: Boolean,
    val candidate: Boolean,
    val labels: List<String>,
    val winningTier: TierTrace?,
    val rules: List<RuleTrace>,
    val kept: Boolean = false,
    val dedup: Boolean = false,
    val dedupKey: Any? = null,
    val dedupUnit: Any? = null,
    val dedupSticky: Double? = null,
    val dedupStickyDwell: Int? = null,
    val unitScore: Double? = null,
)

internal fun normalizeDedupKey(value: Any?): Any? = when (value) {
    null -> null
    is Number -> Values.asNumber(value).let { number ->
        when {
            !number.isFinite() -> null
            number == 0.0 -> 0.0
            else -> number
        }
    }
    is List<*> -> value.map(::normalizeDedupKey)
    else -> value
}

internal fun normalizeDedupSticky(value: Any?): Double? = when (value) {
    null -> null
    is Number -> Values.asNumber(value).takeIf { it.isFinite() }?.let { maxOf(0.0, it) }
    else -> throw SelExprException("Expected a numeric dedupSticky margin")
}

internal fun normalizeUnitScore(value: Any?): Double? = when (value) {
    null -> null
    is Number -> Values.asNumber(value).takeIf { it.isFinite() }
    else -> throw SelExprException("Expected a numeric unitScore")
}

internal fun evaluateGatedKeyRules(
    rules: List<DedupKeyRule>,
    evaluate: (ExprNode) -> Any?,
    normalize: (Any?) -> Any?,
): Any? {
    var result: Any? = null
    for (rule in rules) {
        if (rule.gate == null || Values.isTruthy(evaluate(rule.gate))) {
            result = normalize(evaluate(rule.expression))
        }
    }
    return result
}

internal fun evaluateDedupSticky(
    rules: List<DedupKeyRule>,
    evaluate: (ExprNode) -> Any?,
): Pair<Double?, Int?> {
    var margin: Double? = null
    var dwell: Int? = null
    for (rule in rules) {
        if (rule.gate == null || Values.isTruthy(evaluate(rule.gate))) {
            margin = normalizeDedupSticky(evaluate(rule.expression))
            dwell = rule.dwell
        }
    }
    return margin to dwell
}

internal fun explainGatedRules(
    rules: List<DedupKeyRule>,
    kind: RuleKind,
    evaluate: (ExprNode) -> Any?,
    normalize: (Any?) -> Any?,
    traces: MutableList<RuleTrace>,
): Pair<Any?, Int?> {
    var result: Any? = null
    var dwell: Int? = null
    for (rule in rules) {
        val rawValue = normalize(evaluate(rule.rawExpression))
        val active = rule.gate == null || Values.isTruthy(evaluate(rule.gate))
        val activeValue = if (active) normalize(evaluate(rule.expression)) else null
        if (active) {
            result = activeValue
            dwell = rule.dwell
        }
        traces += RuleTrace(rule.id, rule.description, kind, null, null, null, active && activeValue != null, !active && rawValue != null)
    }
    return result to dwell
}

internal fun explainScoreRules(
    scoreRules: List<ScoreRule>,
    evaluate: (ExprNode) -> Any?,
    traces: MutableList<RuleTrace>,
): Pair<Double, TierTrace?> {
    var total = 0.0
    var winnerIndex = -1
    var winnerWeight = Double.NEGATIVE_INFINITY
    var winnerId: String? = null
    var winnerDescription: String? = null

    fun scoreValue(node: ExprNode): Double = when (val result = evaluate(node)) {
        null -> 0.0
        is Number -> Values.asNumber(result)
        else -> throw SelExprException("Expected a numeric score")
    }

    for (rule in scoreRules) {
        val rawHeld = when (rule.kind) {
            ScoreRuleKind.EXACT -> scoreValue(rule.rawExpression).let { !it.isNaN() && it != 0.0 }
            ScoreRuleKind.FIXED,
            ScoreRuleKind.TIER,
            ScoreRuleKind.VETO,
            -> Values.isTruthy(evaluate(rule.rawExpression))
        }
        val fired = Values.isTruthy(evaluate(rule.expression))
        val suppressed = rawHeld && !fired
        when (rule.kind) {
            ScoreRuleKind.EXACT -> {
                val contribution = scoreValue(rule.expression).let { if (it.isNaN()) 0.0 else it }
                total += contribution
                traces += RuleTrace(rule.id, rule.description, RuleKind.SCORE, null, null, contribution, contribution != 0.0, suppressed)
            }
            ScoreRuleKind.FIXED -> {
                val contribution = if (fired) rule.weight!! else 0.0
                total += contribution
                traces += RuleTrace(rule.id, rule.description, RuleKind.FIXED, null, rule.weight, contribution, fired, suppressed)
            }
            ScoreRuleKind.TIER -> {
                // Strict > keeps the earliest declared tier on weight ties, matching score().
                val isWinner = fired && rule.weight!! > winnerWeight
                if (isWinner) {
                    winnerWeight = rule.weight
                    winnerIndex = traces.size
                    winnerId = rule.id
                    winnerDescription = rule.description
                }
                traces += RuleTrace(rule.id, rule.description, RuleKind.TIER, null, rule.weight, if (isWinner) rule.weight else 0.0, fired, suppressed)
            }
            ScoreRuleKind.VETO -> {
                val contribution = if (fired) rule.weight!! else 0.0
                total += contribution
                traces += RuleTrace(rule.id, rule.description, RuleKind.VETO, null, rule.weight, contribution, fired, suppressed)
            }
        }
    }
    // A later, heavier tier displaces an earlier provisional winner.
    for (index in traces.indices) {
        val trace = traces[index]
        if (trace.kind == RuleKind.TIER && index != winnerIndex) {
            traces[index] = trace.copy(contribution = 0.0)
        }
    }
    if (winnerIndex >= 0) total += winnerWeight
    val score = if (total.isNaN()) 0.0 else total
    val winningTier = if (winnerIndex >= 0) TierTrace(winnerId, winnerDescription, winnerWeight) else null
    return score to winningTier
}
