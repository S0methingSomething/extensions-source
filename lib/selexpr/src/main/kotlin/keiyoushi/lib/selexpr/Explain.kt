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
)
