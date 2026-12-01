package keiyoushi.lib.selexpr

import java.util.Collections
import java.util.Locale
import java.util.WeakHashMap

internal enum class ValueType {
    UNKNOWN,
    NUMBER,
    BOOLEAN,
    STRING,
    LIST,
    NULL,
}

// Builtin names repeat across matcher planning, evaluation, and cost
// analysis; single constants keep them from drifting apart.
internal const val INCLUDES = "includes"
internal const val HAS_WORD = "hasWord"
internal const val HAS_GROUP = "hasGroup"
internal const val HAS_COMPACT = "hasCompact"
internal const val MATCHES = "matches"
internal const val EXTRACT = "extract"
internal const val EXTRACT_NUM = "extractNum"
internal const val TO_NUM = "toNum"
internal const val SCORE_PSEUDO_VAR = "score"

internal enum class ViewKind {
    SERIES,
    BUCKET,
    SAME_NUMBER,
    SAME_GROUP,
    SAME_BUCKET_GROUP,
    BUCKET_AT,
    WINDOW,
    UNIT,
    SLOT,
}

internal sealed interface ExprNode {
    val id: Int
    val type: ValueType
}

internal class LiteralNode(
    override val id: Int,
    val value: Any?,
    override val type: ValueType,
) : ExprNode

internal class VariableNode(
    override val id: Int,
    val name: String,
    override val type: ValueType,
) : ExprNode

internal class LambdaFieldNode(
    override val id: Int,
    val paramName: String,
    val depth: Int,
    val variableName: String,
    override val type: ValueType,
) : ExprNode

internal class ViewNode(
    override val id: Int,
    val kind: ViewKind,
    val argument: ExprNode? = null,
) : ExprNode {
    override val type: ValueType = ValueType.LIST
}

internal class AggregateNode(
    override val id: Int,
    val name: String,
    val view: ViewNode,
    val paramName: String? = null,
    val lambdaDepth: Int = 0,
    val body: ExprNode? = null,
    override val type: ValueType,
) : ExprNode

internal class BindingNode(
    override val id: Int,
    val expression: ExprNode,
) : ExprNode {
    override val type: ValueType get() = expression.type
}

internal class UnaryNode(
    override val id: Int,
    val operator: String,
    val child: ExprNode,
    override val type: ValueType,
) : ExprNode

internal class BinaryNode(
    override val id: Int,
    val operator: String,
    val left: ExprNode,
    val right: ExprNode,
    override val type: ValueType,
) : ExprNode

internal class TernaryNode(
    override val id: Int,
    val condition: ExprNode,
    val thenBranch: ExprNode,
    val elseBranch: ExprNode,
    override val type: ValueType,
) : ExprNode

internal class ArrayNode(
    override val id: Int,
    val items: List<ExprNode>,
) : ExprNode {
    override val type: ValueType = ValueType.LIST
}

internal class CallNode(
    override val id: Int,
    val name: String,
    val arguments: List<ExprNode>,
    override val type: ValueType,
    val matcherPlan: LiteralMatcherPlan? = null,
    val matcherBindings: List<LiteralMatcherBinding> = emptyList(),
    val regex: Regex? = null,
    val groupNeedles: Set<String>? = null,
) : ExprNode

internal class LiteralMatcherBinding(
    val segmentIndex: Int,
    val patternMask: Long,
) {
    var matcher: AhoCorasickMatcher? = null
    var matcherIndex: Int = -1
}

internal class NodeFactory {
    private val canonical = HashMap<NodeKey, ExprNode>()
    private val nodes = mutableListOf<ExprNode>()
    private val matcherPlans = mutableListOf<LiteralMatcherPlan>()
    private val matcherPlansByField = mutableMapOf<MatcherFieldKey, LiteralMatcherPlan>()
    private var matcherCount = 0

    val nodeCount: Int get() = nodes.size

    fun literal(value: Any?): LiteralNode {
        val key = LiteralKey(value)
        canonical[key]?.let { return it as LiteralNode }
        val type = when (value) {
            null -> ValueType.NULL
            is Number -> ValueType.NUMBER
            is Boolean -> ValueType.BOOLEAN
            is String -> ValueType.STRING
            is List<*> -> ValueType.LIST
            else -> ValueType.UNKNOWN
        }
        return intern(key) { id -> LiteralNode(id, value, type) }
    }

    fun variable(name: String, type: ValueType = ValueType.UNKNOWN): VariableNode {
        val key = VariableKey(name)
        canonical[key]?.let { return it as VariableNode }
        return intern(key) { id -> VariableNode(id, name, type) }
    }

    fun lambdaField(paramName: String, depth: Int, variableName: String, type: ValueType): LambdaFieldNode {
        val key = LambdaFieldKey(paramName, depth, variableName)
        canonical[key]?.let { return it as LambdaFieldNode }
        return intern(key) { id -> LambdaFieldNode(id, paramName, depth, variableName, type) }
    }

    fun view(kind: ViewKind, argument: ExprNode? = null): ViewNode {
        val key = ViewKey(kind, argument?.id ?: -1)
        canonical[key]?.let { return it as ViewNode }
        return intern(key) { id -> ViewNode(id, kind, argument) }
    }

    fun aggregate(
        name: String,
        view: ViewNode,
        paramName: String? = null,
        lambdaDepth: Int = 0,
        body: ExprNode? = null,
        type: ValueType,
    ): AggregateNode {
        val key = AggregateKey(name, view.id, lambdaDepth, body?.id ?: -1)
        canonical[key]?.let { return it as AggregateNode }
        return intern(key) { id -> AggregateNode(id, name, view, paramName, lambdaDepth, body, type) }
    }

    fun binding(expression: ExprNode): BindingNode {
        val key = BindingKey(expression.id)
        canonical[key]?.let { return it as BindingNode }
        return intern(key) { id -> BindingNode(id, expression) }
    }

    fun unary(operator: String, child: ExprNode): ExprNode {
        val type = if (operator == "!") ValueType.BOOLEAN else ValueType.NUMBER
        if (operator == "!" && child is LiteralNode && child.value is Boolean) {
            return literal(!child.value)
        }
        val key = UnaryKey(operator, child.id)
        canonical[key]?.let { return it }
        return intern(key) { id -> UnaryNode(id, operator, child, type) }
    }

    fun binary(operator: String, left: ExprNode, right: ExprNode): ExprNode {
        val folded = foldBinary(operator, left, right)
        if (folded != null) return folded

        val orderedLeft: ExprNode
        val orderedRight: ExprNode
        if ((operator == "and" || operator == "or") && left.evaluationCost() > right.evaluationCost()) {
            orderedLeft = right
            orderedRight = left
        } else {
            orderedLeft = left
            orderedRight = right
        }
        val type = when (operator) {
            "and", "or", "==", "!=", "<", "<=", ">", ">=", "in" -> ValueType.BOOLEAN
            "??" -> ValueType.UNKNOWN
            else -> binaryType(operator, orderedLeft, orderedRight)
        }
        val key = BinaryKey(operator, orderedLeft.id, orderedRight.id)
        canonical[key]?.let { return it }
        return intern(key) { id -> BinaryNode(id, operator, orderedLeft, orderedRight, type) }
    }

    fun ternary(condition: ExprNode, thenBranch: ExprNode, elseBranch: ExprNode): ExprNode {
        if (condition is LiteralNode && condition.value is Boolean) {
            return if (condition.value) thenBranch else elseBranch
        }
        val type = when {
            thenBranch.type == elseBranch.type -> thenBranch.type
            thenBranch.type == ValueType.NULL -> elseBranch.type
            elseBranch.type == ValueType.NULL -> thenBranch.type
            else -> ValueType.UNKNOWN
        }
        val key = TernaryKey(condition.id, thenBranch.id, elseBranch.id)
        canonical[key]?.let { return it }
        return intern(key) { id -> TernaryNode(id, condition, thenBranch, elseBranch, type) }
    }

    fun array(items: List<ExprNode>): ExprNode {
        val key = ArrayKey(items.map { it.id })
        canonical[key]?.let { return it }
        return intern(key) { id -> ArrayNode(id, items) }
    }

    fun call(name: String, arguments: List<ExprNode>): ExprNode {
        val type = callType(name)
        val key = CallKey(name, arguments.map { it.id })
        canonical[key]?.let { return it }

        var matcherPlan: LiteralMatcherPlan? = null
        var matcherBindings: List<LiteralMatcherBinding> = emptyList()
        var regex: Regex? = null
        var groupNeedles: Set<String>? = null
        if ((name == INCLUDES || name == HAS_WORD) && arguments.size >= 2) {
            val resolved = arguments.drop(1).map { needleStrings(it) }
            if (resolved.all { it != null }) {
                val needles = resolved.filterNotNull().flatten()
                val patterns = needles.mapNotNull { needle ->
                    if (name == HAS_WORD) {
                        // Index the token-corpus form: punctuation boundaries
                        // must behave like runtime hasWord. Blank corpora (a
                        // needle with no word tokens) can never match.
                        val corpus = Values.wordCorpus(needle).orEmpty()
                        if (corpus.isEmpty()) null else " $corpus "
                    } else {
                        needle
                    }
                }
                val field = arguments.first().literalField()
                matcherPlan = if (field == null) {
                    LiteralMatcherPlan().also { matcherPlans += it }
                } else {
                    matcherPlansByField.getOrPut(MatcherFieldKey(name, field)) {
                        LiteralMatcherPlan().also { matcherPlans += it }
                    }
                }
                matcherBindings = matcherPlan.addPatterns(patterns)
            }
        } else if (name == HAS_GROUP && arguments.size >= 2) {
            val resolved = arguments.drop(1).map { needleStrings(it) }
            if (resolved.all { it != null }) {
                groupNeedles = resolved.filterNotNull().flatten()
                    .flatMapTo(HashSet()) { Values.canonicalGroupVariants(it) }
            }
        } else if (name == MATCHES || name == EXTRACT || name == EXTRACT_NUM) {
            val pattern = (arguments.getOrNull(1) as? LiteralNode)?.value as? String
            regex = pattern?.let { compileRegex(it) }
        }

        val node = intern(key) { id ->
            CallNode(id, name, arguments, type, matcherPlan, matcherBindings, regex = regex, groupNeedles = groupNeedles)
        }
        matcherPlan?.register(node)
        return node
    }

    fun finishMatchers() {
        var matcherIndex = 0
        matcherPlans.forEach { plan ->
            val matchers = plan.build()
            plan.calls.forEach { call ->
                call.matcherBindings.forEach { binding ->
                    binding.matcher = matchers[binding.segmentIndex]
                    binding.matcherIndex = matcherIndex + binding.segmentIndex
                }
            }
            matcherIndex += matchers.size
        }
        matcherCount = matcherIndex
    }

    fun matcherCount(): Int = matcherCount

    internal fun callNodes(): List<CallNode> = nodes.filterIsInstance<CallNode>()

    /**
     * Compile-time needles of one matcher argument: a string literal, a list
     * literal, or a let-bound list of string literals. Returns null when the
     * argument can only be resolved at runtime.
     */
    private fun needleStrings(node: ExprNode): List<String>? = when (node) {
        is LiteralNode -> when (val value = node.value) {
            is String -> listOf(value)
            is List<*> -> if (value.all { it is String }) value.filterIsInstance<String>() else null
            else -> null
        }
        is BindingNode -> needleStrings(node.expression)
        is ArrayNode -> buildList {
            for (item in node.items) {
                val resolved = needleStrings(item) ?: return null
                addAll(resolved)
            }
        }
        is VariableNode,
        is LambdaFieldNode,
        is ViewNode,
        is AggregateNode,
        is UnaryNode,
        is BinaryNode,
        is TernaryNode,
        is CallNode,
        -> null
    }

    private fun <T : ExprNode> intern(key: NodeKey, create: (Int) -> T): T {
        val node = create(nodes.size)
        nodes += node
        canonical[key] = node
        return node
    }

    private fun foldBinary(operator: String, left: ExprNode, right: ExprNode): ExprNode? {
        if (left !is LiteralNode || right !is LiteralNode) return null
        val a = left.value
        val b = right.value
        return when (operator) {
            "==" -> literal(Values.valuesEqual(a, b))
            "!=" -> literal(!Values.valuesEqual(a, b))
            "and" -> literal(Values.isTruthy(a) && Values.isTruthy(b))
            "or" -> literal(Values.isTruthy(a) || Values.isTruthy(b))
            else -> null
        }
    }

    private fun binaryType(operator: String, left: ExprNode, right: ExprNode): ValueType = when (operator) {
        "+" -> if (left.type == ValueType.STRING || right.type == ValueType.STRING) ValueType.STRING else ValueType.NUMBER
        "-", "*", "/" -> ValueType.NUMBER
        else -> ValueType.UNKNOWN
    }

    private fun callType(name: String): ValueType = when (name) {
        INCLUDES, MATCHES, HAS_WORD, HAS_GROUP, HAS_COMPACT, "empty", "between" -> ValueType.BOOLEAN
        "min", "max", "abs", "clamp", "exp", "ln", "sigmoid", "sqrt", "pow", "tanh", "log1p", "log10", "softplus", "len", "floor", "ceil", "round", "frac", EXTRACT_NUM, TO_NUM -> ValueType.NUMBER
        "norm", EXTRACT -> ValueType.STRING
        "coalesce" -> ValueType.UNKNOWN
        else -> ValueType.UNKNOWN
    }

    private sealed interface NodeKey

    private data class LiteralKey(val value: Any?) : NodeKey
    private data class VariableKey(val name: String) : NodeKey
    private data class LambdaFieldKey(val paramName: String, val depth: Int, val variableName: String) : NodeKey
    private data class ViewKey(val kind: ViewKind, val argumentId: Int) : NodeKey
    private data class AggregateKey(val name: String, val viewId: Int, val lambdaDepth: Int, val bodyId: Int) : NodeKey
    private data class BindingKey(val expressionId: Int) : NodeKey
    private data class UnaryKey(val operator: String, val childId: Int) : NodeKey
    private data class BinaryKey(val operator: String, val leftId: Int, val rightId: Int) : NodeKey
    private data class TernaryKey(val conditionId: Int, val thenId: Int, val elseId: Int) : NodeKey
    private data class ArrayKey(val itemIds: List<Int>) : NodeKey
    private data class CallKey(val name: String, val argumentIds: List<Int>) : NodeKey
}

internal class LiteralMatcherPlan {
    private val segments = mutableListOf<LiteralMatcherSegment>()
    private val patternSegments = mutableMapOf<String, Int>()
    private val patternMasks = mutableMapOf<String, Long>()
    val calls = mutableListOf<CallNode>()

    fun addPatterns(values: List<String>): List<LiteralMatcherBinding> {
        val bindings = linkedMapOf<Int, Long>()
        values.forEach { value ->
            val segmentIndex = segmentIndexFor(value)
            val mask = patternMasks.getValue(value)
            bindings[segmentIndex] = (bindings[segmentIndex] ?: 0L) or mask
        }
        return bindings.map { (segmentIndex, mask) -> LiteralMatcherBinding(segmentIndex, mask) }
    }

    private fun segmentIndexFor(value: String): Int {
        patternSegments[value]?.let { return it }
        val segment = segments.lastOrNull()?.takeIf { it.size < Long.SIZE_BITS }
            ?: LiteralMatcherSegment().also { segments += it }
        val mask = segment.add(value)
        val index = segments.lastIndex
        patternSegments[value] = index
        patternMasks[value] = mask
        return index
    }

    fun register(call: CallNode) {
        calls += call
    }

    fun build(): List<AhoCorasickMatcher> = segments.map { AhoCorasickMatcher(it.patterns) }
}

private class LiteralMatcherSegment {
    val patterns = mutableListOf<String>()
    val size: Int get() = patterns.size

    fun add(pattern: String): Long {
        val index = patterns.size
        patterns += pattern
        return 1L shl index
    }
}

private data class MatcherFieldKey(val function: String, val field: String)

internal fun ExprNode.literalField(): String? = when (this) {
    is VariableNode -> name
    is BindingNode -> expression.literalField()
    is LiteralNode,
    is UnaryNode,
    is BinaryNode,
    is TernaryNode,
    is ArrayNode,
    is CallNode,
    is LambdaFieldNode,
    is ViewNode,
    is AggregateNode,
    -> null
}

// Nodes are hash-consed, so identity is canonical; WeakHashMap keeps finished
// programs collectable when only the CompiledRulesCache holds them.
private val evaluationCostCache = Collections.synchronizedMap(WeakHashMap<ExprNode, Int>())

internal fun ExprNode.evaluationCost(): Int {
    evaluationCostCache[this]?.let { return it }
    val cost = when (this) {
        is BinaryNode -> when (operator) {
            "==", "!=", "<", "<=", ">", ">=", "in" -> 0
            "and", "or" -> maxOf(left.evaluationCost(), right.evaluationCost())
            else -> 0
        }
        is CallNode -> when (name) {
            INCLUDES, HAS_WORD, HAS_COMPACT -> 1
            HAS_GROUP -> 2
            MATCHES, EXTRACT, EXTRACT_NUM -> 2
            else -> 0
        }
        is UnaryNode -> child.evaluationCost()
        is BindingNode -> expression.evaluationCost()
        is AggregateNode -> 3
        is ViewNode -> 2
        is LiteralNode,
        is VariableNode,
        is LambdaFieldNode,
        is TernaryNode,
        is ArrayNode,
        -> 0
    }
    evaluationCostCache[this] = cost
    return cost
}

internal enum class ScoreRuleKind {
    EXACT,
    FIXED,
    TIER,
    VETO,
}

internal class ScoreRule(
    val expression: ExprNode,
    val weight: Double?,
    val kind: ScoreRuleKind = if (weight == null) ScoreRuleKind.EXACT else ScoreRuleKind.FIXED,
    val id: String? = null,
    val description: String? = null,
    // The condition before when-gates/allow suppression were compiled in; explain()
    // uses it to tell "condition failed" apart from "condition held but was suppressed".
    val rawExpression: ExprNode = expression,
)

internal class HideRule(
    val expression: ExprNode,
    val id: String? = null,
    val description: String? = null,
    val rawExpression: ExprNode = expression,
)

internal class KeepRule(
    val expression: ExprNode,
    val id: String? = null,
    val description: String? = null,
    val rawExpression: ExprNode = expression,
)

internal class DedupRule(
    val expression: ExprNode,
    val id: String? = null,
    val description: String? = null,
    val rawExpression: ExprNode = expression,
)

internal class DedupKeyRule(
    val gate: ExprNode?,
    val expression: ExprNode,
    val id: String? = null,
    val description: String? = null,
    val rawExpression: ExprNode = expression,
    val dwell: Int? = null,
)

internal class CandidateRule(
    val expression: ExprNode,
    val id: String? = null,
    val description: String? = null,
    val rawExpression: ExprNode = expression,
)

internal class LabelRule(
    val label: String,
    val expression: ExprNode,
    val rawExpression: ExprNode = expression,
)

private const val MATCHER_CACHE_ENTRIES = 64

internal class PolicyDirectives(
    val keepRules: List<KeepRule> = emptyList(),
    val dedupRules: List<DedupRule> = emptyList(),
    val dedupKeyRules: List<DedupKeyRule> = emptyList(),
    val dedupUnitRules: List<DedupKeyRule> = emptyList(),
    val dedupStickyRules: List<DedupKeyRule> = emptyList(),
    val unitScoreRules: List<DedupKeyRule> = emptyList(),
)

internal class Program(
    val factory: NodeFactory,
    val bindings: List<BindingNode>,
    val scoreRules: List<ScoreRule>,
    val hideRules: List<HideRule>,
    val candidateRules: List<CandidateRule>,
    val labelRules: List<LabelRule> = emptyList(),
    val variables: Set<String>,
    val directives: PolicyDirectives = PolicyDirectives(),
) {
    val keepRules: List<KeepRule> get() = directives.keepRules
    val dedupRules: List<DedupRule> get() = directives.dedupRules
    val dedupKeyRules: List<DedupKeyRule> get() = directives.dedupKeyRules
    val dedupUnitRules: List<DedupKeyRule> get() = directives.dedupUnitRules
    val dedupStickyRules: List<DedupKeyRule> get() = directives.dedupStickyRules
    val unitScoreRules: List<DedupKeyRule> get() = directives.unitScoreRules
    val nodeCount: Int get() = factory.nodeCount
    val matcherCount: Int get() = factory.matcherCount()
    val variableNames: Array<String> = variables.sorted().toTypedArray()
    val variableSlots: Map<String, Int> = variableNames.withIndex().associate { (index, name) -> name to index }
    val usesViews: Boolean = scoreRules.any { it.expression.nodeMeta().usesViews } ||
        hideRules.any { it.expression.nodeMeta().usesViews } ||
        keepRules.any { it.expression.nodeMeta().usesViews } ||
        dedupRules.any { it.expression.nodeMeta().usesViews } ||
        (dedupKeyRules + dedupUnitRules + dedupStickyRules + unitScoreRules).any {
            it.expression.nodeMeta().usesViews || it.gate?.nodeMeta()?.usesViews == true
        } ||
        labelRules.any { it.expression.nodeMeta().usesViews }
}

/** A dense, reusable binding frame for one compiled rule set. */
public class EvaluationFrame internal constructor(
    private val slots: Map<String, Int>,
    private val variableNames: Array<String>,
    nodeCount: Int,
    matcherCount: Int,
) {
    private val numeric = DoubleArray(slots.size) { Double.NaN }
    private val booleans = BooleanArray(slots.size)
    private val objects = arrayOfNulls<Any?>(slots.size)
    private val presence = ByteArray(slots.size)
    private val nodeValues = arrayOfNulls<Any?>(nodeCount)
    private val nodeStates = IntArray(nodeCount)
    private val matcherValues = Array(matcherCount) {
        object : LinkedHashMap<String, Long>(MATCHER_CACHE_ENTRIES, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean = size > MATCHER_CACHE_ENTRIES
        }
    }
    private var generation = 1
    internal var viewContext: SeriesViewContext? = null
    internal var currentViewItemIndex: Int = -1
    internal var clusterUnitItems: List<ItemViewData>? = null
    internal var clusterSlotItems: List<ItemViewData>? = null
    internal var lambdaItems: Array<ItemViewData?>? = null

    internal fun ensureLambdaItems(): Array<ItemViewData?> = lambdaItems ?: arrayOfNulls<ItemViewData>(MAX_LAMBDA_DEPTH).also { lambdaItems = it }

    internal fun captureSnapshot(
        chapterNumber: Double? = null,
        volume: String? = null,
        group: String? = null,
        score: Double = 0.0,
    ): ItemViewData = ItemViewData(
        numeric = numeric.copyOf(),
        booleans = booleans.copyOf(),
        objects = objects.copyOf(),
        presence = presence.copyOf(),
        chapterNumber = chapterNumber,
        volume = volume,
        group = group,
    ).also { it.score = score }

    internal fun loadSnapshot(snapshot: ItemViewData) {
        invalidate()
        snapshot.numeric.copyInto(numeric)
        snapshot.booleans.copyInto(booleans)
        snapshot.objects.copyInto(objects)
        snapshot.presence.copyInto(presence)
    }

    internal fun snapshotValue(snapshot: ItemViewData, slot: Int): Any? = when (snapshot.presence[slot]) {
        PRESENCE_NUMERIC -> snapshot.numeric[slot].takeUnless { it.isNaN() }
        PRESENCE_BOOLEAN -> snapshot.booleans[slot]
        PRESENCE_OBJECT -> snapshot.objects[slot]
        else -> throw SelExprException("No value provided for variable '${variableNames[slot]}'")
    }

    /** Sets or replaces a variable in this frame. */
    public fun set(name: String, value: Any?) {
        val slot = slots[name] ?: throw IllegalArgumentException("Unknown variable '$name'")
        setSlot(slot, value)
    }

    internal fun setSlot(slot: Int, value: Any?) {
        invalidate()
        when (value) {
            null -> {
                presence[slot] = PRESENCE_NUMERIC
                numeric[slot] = Double.NaN
                booleans[slot] = false
                objects[slot] = null
            }
            is Boolean -> {
                presence[slot] = PRESENCE_BOOLEAN
                booleans[slot] = value
                numeric[slot] = Double.NaN
                objects[slot] = null
            }
            is Number -> {
                presence[slot] = PRESENCE_NUMERIC
                numeric[slot] = Values.asNumber(value)
                booleans[slot] = false
                objects[slot] = null
            }
            else -> {
                presence[slot] = PRESENCE_OBJECT
                objects[slot] = value
                numeric[slot] = Double.NaN
                booleans[slot] = false
            }
        }
    }

    /** Clears all values and expression results while retaining allocated storage. */
    public fun clear() {
        invalidate()
        presence.fill(0)
        numeric.fill(Double.NaN)
        booleans.fill(false)
        objects.fill(null)
        viewContext = null
        currentViewItemIndex = -1
        clusterUnitItems = null
        clusterSlotItems = null
        lambdaItems?.fill(null)
    }

    internal fun value(slot: Int): Any? = when (presence[slot]) {
        PRESENCE_NUMERIC -> numeric[slot].takeUnless { it.isNaN() }
        PRESENCE_BOOLEAN -> booleans[slot]
        PRESENCE_OBJECT -> objects[slot]
        else -> throw SelExprException("No value provided for variable '${variableNames[slot]}'")
    }

    internal fun numericValue(slot: Int): Double? {
        if (presence[slot] != PRESENCE_NUMERIC) return null
        return numeric[slot].takeUnless { it.isNaN() }
    }

    internal fun boundValue(slot: Int): Any? = if (presence[slot] == 0.toByte()) null else value(slot)

    internal fun isPresent(slot: Int): Boolean = presence[slot] != 0.toByte()

    internal fun memoized(nodeId: Int): Any? {
        if (nodeStates[nodeId] != generation) return null
        return nodeValues[nodeId]
    }

    internal fun hasMemoized(nodeId: Int): Boolean = nodeStates[nodeId] == generation

    internal fun memoize(nodeId: Int, value: Any?) {
        nodeValues[nodeId] = value
        nodeStates[nodeId] = generation
    }

    private fun invalidate() {
        generation++
        if (generation == Int.MAX_VALUE) {
            generation = 1
            nodeStates.fill(0)
        }
    }

    internal fun matcherMask(matcherIndex: Int, text: String, matcher: AhoCorasickMatcher): Long {
        val cache = matcherValues[matcherIndex]
        val key = text.lowercase(Locale.ROOT)
        return cache.getOrPut(key) { matcher.matchLowercase(key) }
    }

    internal companion object {
        const val PRESENCE_NUMERIC = 1.toByte()
        const val PRESENCE_BOOLEAN = 2.toByte()
        const val PRESENCE_OBJECT = 3.toByte()
        const val MAX_LAMBDA_DEPTH = 8
    }
}

/** Result of evaluating a complete rule set. */
public data class EvaluationResult(
    val score: Double,
    val hides: Boolean,
)

/** Compiled rules. */
public class Rules internal constructor(internal val program: Program) {
    /** Host variables referenced by the rules. */
    public val variables: Set<String> get() = program.variables

    /** Host variables referenced by candidate rules. */
    public val candidateVariables: Set<String>
        get() = program.candidateRules.flatMapTo(mutableSetOf()) { it.expression.hostVariables }

    /** True when any `dedup:` rule is compiled into this policy. */
    public val hasDedupRules: Boolean get() = program.dedupRules.isNotEmpty()

    /** True when any `dedupKey:` rule is compiled into this policy. */
    public val hasDedupKeyRules: Boolean get() = program.dedupKeyRules.isNotEmpty()

    /** True when any `dedupUnit:` rule is compiled into this policy. */
    public val hasDedupUnitRules: Boolean get() = program.dedupUnitRules.isNotEmpty()

    /** True when any `dedupSticky:` rule is compiled into this policy. */
    public val hasDedupStickyRules: Boolean get() = program.dedupStickyRules.isNotEmpty()

    /** True when any `unitScore:` rule is compiled into this policy. */
    public val hasUnitScoreRules: Boolean get() = program.unitScoreRules.isNotEmpty()

    /** True when any rule references a view or lambda aggregate. */
    public val usesViews: Boolean get() = program.usesViews

    /** True when policy-driven deduplication (`dedup:` or `dedupKey:`) is configured. */
    public val hasDedupPolicy: Boolean get() = hasDedupRules || hasDedupKeyRules

    /** Creates a reusable frame with dense slots for the referenced variables. */
    public fun newFrame(): EvaluationFrame = EvaluationFrame(
        slots = program.variableSlots,
        variableNames = program.variableNames,
        nodeCount = program.nodeCount,
        matcherCount = program.matcherCount,
    )

    /** Scores an item from a map of bindings. */
    public fun score(bindings: Map<String, Any?>): Double {
        val frame = newFrame()
        program.variableSlots.forEach { (name, _) ->
            if (bindings.containsKey(name)) frame.set(name, bindings[name])
        }
        return score(frame)
    }

    /** Scores an item from a reusable [frame]. */
    public fun score(frame: EvaluationFrame): Double {
        var total = 0.0
        var highestTier: Double? = null
        for (rule in program.scoreRules) {
            val result = evaluate(rule.expression, frame)
            when (rule.kind) {
                ScoreRuleKind.EXACT -> {
                    val value = (result as? Number)?.toDouble()
                        ?: if (result == null) 0.0 else throw SelExprException("Expected a numeric score")
                    // Host data can carry NaN; it would poison the sum, so it contributes nothing.
                    total += if (value.isNaN()) 0.0 else value
                }
                ScoreRuleKind.FIXED -> {
                    if (Values.isTruthy(result)) total += rule.weight!!
                }
                ScoreRuleKind.TIER -> {
                    if (Values.isTruthy(result)) {
                        val weight = rule.weight!!
                        highestTier = maxOf(highestTier ?: weight, weight)
                    }
                }
                ScoreRuleKind.VETO -> {
                    if (Values.isTruthy(result)) total += rule.weight!!
                }
            }
        }
        val finalScore = total + (highestTier ?: 0.0)
        // Opposite infinities across rules cancel to NaN; keep scores orderable.
        return if (finalScore.isNaN()) 0.0 else finalScore
    }

    /** Evaluates the complete rule set from a map of bindings. */
    public fun eval(bindings: Map<String, Any?>): EvaluationResult {
        val frame = newFrame()
        program.variableSlots.forEach { (name, _) ->
            if (bindings.containsKey(name)) frame.set(name, bindings[name])
        }
        return eval(frame)
    }

    /** Evaluates the complete rule set from a reusable [frame]. */
    public fun eval(frame: EvaluationFrame): EvaluationResult = EvaluationResult(
        score = score(frame),
        hides = hides(frame),
    )

    /** True when any hide rule matches the bindings. */
    public fun hides(bindings: Map<String, Any?>): Boolean {
        val frame = newFrame()
        program.variableSlots.forEach { (name, _) ->
            if (bindings.containsKey(name)) frame.set(name, bindings[name])
        }
        return hides(frame)
    }

    /** True when any hide rule matches and no keep rule overrides it. */
    public fun hides(frame: EvaluationFrame): Boolean = program.hideRules.any { Values.isTruthy(evaluate(it.expression, frame)) } && !keeps(frame)

    /** True when any keep rule matches the frame. */
    public fun keeps(frame: EvaluationFrame): Boolean = program.keepRules.any { Values.isTruthy(evaluate(it.expression, frame)) }

    /** True when policy deduplication applies to the frame. */
    public fun dedups(frame: EvaluationFrame): Boolean = when {
        program.dedupRules.isNotEmpty() -> program.dedupRules.any { Values.isTruthy(evaluate(it.expression, frame)) }
        program.dedupKeyRules.isNotEmpty() -> dedupKey(frame) != null
        else -> false
    }

    /** Evaluates the last active `dedupKey:` rule for the frame, or returns null. */
    public fun dedupKey(frame: EvaluationFrame): Any? = evaluateGatedKeyRules(
        rules = program.dedupKeyRules,
        evaluate = { evaluate(it, frame) },
        normalize = ::normalizeDedupKey,
    )

    /** True when all candidate rules match the bindings. */
    public fun candidates(bindings: Map<String, Any?>): Boolean {
        val frame = newFrame()
        program.variableSlots.forEach { (name, _) ->
            if (bindings.containsKey(name)) frame.set(name, bindings[name])
        }
        return candidates(frame)
    }

    /** True when all candidate rules match the frame. */
    public fun candidates(frame: EvaluationFrame): Boolean = program.candidateRules.all { Values.isTruthy(evaluate(it.expression, frame)) }

    /** Labels declared by label rules, in declaration order. */
    public val labels: List<String> get() = program.labelRules.map { it.label }

    /** Labels whose rules match the bindings, in declaration order. */
    public fun matchedLabels(bindings: Map<String, Any?>): List<String> {
        val frame = newFrame()
        program.variableSlots.forEach { (name, _) ->
            if (bindings.containsKey(name)) frame.set(name, bindings[name])
        }
        return matchedLabels(frame)
    }

    /** Labels whose rules match the frame, in declaration order. */
    public fun matchedLabels(frame: EvaluationFrame): List<String> = program.labelRules
        .filter { Values.isTruthy(evaluate(it.expression, frame)) }
        .map { it.label }

    /** Explains the complete rule set outcome from a map of bindings. */
    public fun explain(bindings: Map<String, Any?>): Explanation {
        val frame = newFrame()
        program.variableSlots.forEach { (name, _) ->
            if (bindings.containsKey(name)) frame.set(name, bindings[name])
        }
        return explain(frame)
    }

    /**
     * Explains the complete rule set outcome from a reusable [frame]: the final
     * score/hide/keep/dedup/candidate/label results, the winning tier, every rule's
     * outcome (with id, description and weight) and its score contribution.
     * Debugging aid — the hot-path score()/hides() calls stay allocation-free.
     */
    public fun explain(frame: EvaluationFrame): Explanation {
        val traces = mutableListOf<RuleTrace>()
        val (score, winningTier) = explainScoreRules(program.scoreRules, { evaluate(it, frame) }, traces)
        var rawHidden = false
        var kept = false
        var dedupMatched = false
        var candidate = true
        val matched = mutableListOf<String>()

        for (rule in program.hideRules) {
            val rawHeld = Values.isTruthy(evaluate(rule.rawExpression, frame))
            val fired = Values.isTruthy(evaluate(rule.expression, frame))
            if (fired) rawHidden = true
            traces += RuleTrace(rule.id, rule.description, RuleKind.HIDE, null, null, null, fired, rawHeld && !fired)
        }
        for (rule in program.keepRules) {
            val rawHeld = Values.isTruthy(evaluate(rule.rawExpression, frame))
            val fired = Values.isTruthy(evaluate(rule.expression, frame))
            if (fired) kept = true
            traces += RuleTrace(rule.id, rule.description, RuleKind.KEEP, null, null, null, fired, rawHeld && !fired)
        }
        for (rule in program.dedupRules) {
            val rawHeld = Values.isTruthy(evaluate(rule.rawExpression, frame))
            val fired = Values.isTruthy(evaluate(rule.expression, frame))
            if (fired) dedupMatched = true
            traces += RuleTrace(rule.id, rule.description, RuleKind.DEDUP, null, null, null, fired, rawHeld && !fired)
        }
        val (dedupKey, _) = explainGatedRules(program.dedupKeyRules, RuleKind.DEDUP_KEY, { evaluate(it, frame) }, ::normalizeDedupKey, traces)
        val (dedupUnit, _) = explainGatedRules(program.dedupUnitRules, RuleKind.DEDUP_UNIT, { evaluate(it, frame) }, ::normalizeDedupKey, traces)
        val (dedupStickyRaw, dedupStickyDwell) = explainGatedRules(
            program.dedupStickyRules,
            RuleKind.DEDUP_STICKY,
            { evaluate(it, frame) },
            ::normalizeDedupSticky,
            traces,
        )
        val dedupSticky = dedupStickyRaw as Double?
        val unitScoreValue = if (frame.clusterUnitItems != null) {
            explainGatedRules(
                program.unitScoreRules,
                RuleKind.UNIT_SCORE,
                { evaluate(it, frame) },
                ::normalizeUnitScore,
                traces,
            ).first as Double?
        } else {
            program.unitScoreRules.forEach { rule ->
                traces += RuleTrace(rule.id, rule.description, RuleKind.UNIT_SCORE, null, null, null, false, false)
            }
            null
        }
        for (rule in program.candidateRules) {
            val rawHeld = Values.isTruthy(evaluate(rule.rawExpression, frame))
            val passed = Values.isTruthy(evaluate(rule.expression, frame))
            if (!passed) candidate = false
            traces += RuleTrace(rule.id, rule.description, RuleKind.CANDIDATE, null, null, null, passed, rawHeld && !passed)
        }
        for (rule in program.labelRules) {
            val rawHeld = Values.isTruthy(evaluate(rule.rawExpression, frame))
            val fired = Values.isTruthy(evaluate(rule.expression, frame))
            if (fired) matched += rule.label
            traces += RuleTrace(null, null, RuleKind.LABEL, rule.label, null, null, fired, rawHeld && !fired)
        }

        val dedup = when {
            program.dedupRules.isNotEmpty() -> dedupMatched
            program.dedupKeyRules.isNotEmpty() -> dedupKey != null
            else -> false
        }
        return Explanation(
            score = score,
            hidden = rawHidden && !kept,
            candidate = candidate,
            labels = matched,
            winningTier = winningTier,
            rules = traces,
            kept = kept,
            dedup = dedup,
            dedupKey = dedupKey,
            dedupUnit = dedupUnit,
            dedupSticky = dedupSticky,
            dedupStickyDwell = dedupStickyDwell,
            unitScore = unitScoreValue,
        )
    }

    /** True when any score expression references [variable]. */
    public fun scoreDependsOn(variable: String): Boolean = program.scoreRules.any { variable in it.expression.hostVariables }

    /** True when any hide expression references [variable]. */
    public fun hideDependsOn(variable: String): Boolean = program.hideRules.any { variable in it.expression.hostVariables }

    /** True when any label expression references [variable]. */
    public fun labelDependsOn(variable: String): Boolean = program.labelRules.any { variable in it.expression.hostVariables }

    /** True when any non-candidate rule expression references [variable]. */
    public fun policyDependsOn(variable: String): Boolean = scoreDependsOn(variable) ||
        hideDependsOn(variable) ||
        labelDependsOn(variable) ||
        program.keepRules.any { variable in it.expression.hostVariables } ||
        program.dedupRules.any { variable in it.expression.hostVariables } ||
        (program.dedupKeyRules + program.dedupUnitRules + program.dedupStickyRules + program.unitScoreRules).any {
            variable in it.expression.hostVariables || it.gate?.let { gate -> variable in gate.hostVariables } == true
        }

    /** Partially evaluates constants and folds branches that become constant. */
    public fun specialize(constants: Map<String, Any?>): Rules {
        val factory = NodeFactory()
        val bindingMap = HashMap<Int, BindingNode>()
        val specializer = Specializer(factory, constants, bindingMap)
        fun specializeGated(old: DedupKeyRule): DedupKeyRule {
            val gate = old.gate?.let(specializer::specialize)
            val expression = specializer.specialize(old.expression)
            val raw = if (old.rawExpression === old.expression) expression else specializer.specialize(old.rawExpression)
            return DedupKeyRule(gate, expression, old.id, old.description, raw, old.dwell)
        }
        val bindings = program.bindings.map { old ->
            val expression = specializer.specialize(old.expression)
            factory.binding(expression).also { bindingMap[old.id] = it }
        }
        val scoreRules = program.scoreRules.map { old ->
            val expression = specializer.specialize(old.expression)
            val raw = if (old.rawExpression === old.expression) expression else specializer.specialize(old.rawExpression)
            ScoreRule(expression, old.weight, old.kind, old.id, old.description, raw)
        }
        val hideRules = program.hideRules.map { old ->
            val expression = specializer.specialize(old.expression)
            val raw = if (old.rawExpression === old.expression) expression else specializer.specialize(old.rawExpression)
            HideRule(expression, old.id, old.description, raw)
        }
        val keepRules = program.keepRules.map { old ->
            val expression = specializer.specialize(old.expression)
            val raw = if (old.rawExpression === old.expression) expression else specializer.specialize(old.rawExpression)
            KeepRule(expression, old.id, old.description, raw)
        }
        val dedupRules = program.dedupRules.map { old ->
            val expression = specializer.specialize(old.expression)
            val raw = if (old.rawExpression === old.expression) expression else specializer.specialize(old.rawExpression)
            DedupRule(expression, old.id, old.description, raw)
        }
        val dedupKeyRules = program.dedupKeyRules.map(::specializeGated)
        val dedupUnitRules = program.dedupUnitRules.map(::specializeGated)
        val dedupStickyRules = program.dedupStickyRules.map(::specializeGated)
        val unitScoreRules = program.unitScoreRules.map(::specializeGated)
        val candidateRules = program.candidateRules.map { old ->
            val expression = specializer.specialize(old.expression)
            val raw = if (old.rawExpression === old.expression) expression else specializer.specialize(old.rawExpression)
            CandidateRule(expression, old.id, old.description, raw)
        }
        val labelRules = program.labelRules.map { old ->
            val expression = specializer.specialize(old.expression)
            val raw = if (old.rawExpression === old.expression) expression else specializer.specialize(old.rawExpression)
            LabelRule(old.label, expression, raw)
        }
        val variables = buildSet {
            scoreRules.forEach { addAll(it.expression.hostVariables) }
            hideRules.forEach { addAll(it.expression.hostVariables) }
            keepRules.forEach { addAll(it.expression.hostVariables) }
            dedupRules.forEach { addAll(it.expression.hostVariables) }
            (dedupKeyRules + dedupUnitRules + dedupStickyRules + unitScoreRules).forEach {
                it.gate?.let { gate -> addAll(gate.hostVariables) }
                addAll(it.expression.hostVariables)
            }
            candidateRules.forEach { addAll(it.expression.hostVariables) }
            labelRules.forEach { addAll(it.expression.hostVariables) }
        }
        factory.finishMatchers()
        return Rules(
            Program(
                factory = factory,
                bindings = bindings,
                scoreRules = scoreRules,
                hideRules = hideRules,
                candidateRules = candidateRules,
                labelRules = labelRules,
                variables = variables,
                directives = PolicyDirectives(keepRules, dedupRules, dedupKeyRules, dedupUnitRules, dedupStickyRules, unitScoreRules),
            ),
        )
    }

    internal fun evaluate(node: ExprNode, frame: EvaluationFrame): Any? {
        val canMemoize = node.nodeMeta().lambdaMask == 0
        if (canMemoize && frame.hasMemoized(node.id)) return frame.memoized(node.id)
        val result = when (node) {
            is LiteralNode -> node.value
            is VariableNode -> frame.value(program.variableSlots[node.name]!!)
            is LambdaFieldNode -> evaluateLambdaField(this, node, frame)
            is ViewNode -> evaluateView(this, node, frame)
            is AggregateNode -> evaluateAggregate(this, node, frame)
            is BindingNode -> evaluate(node.expression, frame)
            is UnaryNode -> when (node.operator) {
                "!" -> !Values.isTruthy(evaluate(node.child, frame))
                "-" -> -Values.asNumber(evaluate(node.child, frame))
                else -> throw SelExprException("Unknown unary operator '${node.operator}'")
            }
            is BinaryNode -> evaluateBinary(node, frame)
            is TernaryNode -> if (Values.isTruthy(evaluate(node.condition, frame))) {
                evaluate(node.thenBranch, frame)
            } else {
                evaluate(node.elseBranch, frame)
            }
            is ArrayNode -> node.items.map { evaluate(it, frame) }
            is CallNode -> evaluateCall(node, frame)
        }
        if (canMemoize) frame.memoize(node.id, result)
        return result
    }

    private fun evaluateBinary(node: BinaryNode, frame: EvaluationFrame): Any? = when (node.operator) {
        "and" -> Values.isTruthy(evaluate(node.left, frame)) && Values.isTruthy(evaluate(node.right, frame))
        "or" -> Values.isTruthy(evaluate(node.left, frame)) || Values.isTruthy(evaluate(node.right, frame))
        "??" -> {
            val left = evaluate(node.left, frame)
            val leftMissing = when (left) {
                null -> true
                is Number -> left.toDouble().isNaN()
                else -> false
            }
            if (leftMissing) evaluate(node.right, frame) else left
        }
        else -> {
            val left = evaluate(node.left, frame)
            val right = evaluate(node.right, frame)
            when (node.operator) {
                "==" -> Values.valuesEqual(left, right)
                "!=" -> !Values.valuesEqual(left, right)
                "<", "<=", ">", ">=" -> when (val comparison = Values.compareOrdered(left, right)) {
                    // A null/NaN operand has no order; the comparison is simply false.
                    null -> false
                    else -> when (node.operator) {
                        "<" -> comparison < 0
                        "<=" -> comparison <= 0
                        ">" -> comparison > 0
                        else -> comparison >= 0
                    }
                }
                "in" -> Values.contains(right, left)
                "+" -> if (left is String || right is String) {
                    // append(Any?) renders null as "null", matching the old
                    // string-concatenation behaviour of this operator.
                    buildString {
                        append(left)
                        append(right)
                    }
                } else {
                    Values.asNumber(left) + Values.asNumber(right)
                }
                "-" -> Values.asNumber(left) - Values.asNumber(right)
                "*" -> Values.asNumber(left) * Values.asNumber(right)
                "/" -> {
                    val divisor = Values.asNumber(right)
                    if (divisor == 0.0) 0.0 else Values.asNumber(left) / divisor
                }
                else -> throw SelExprException("Unknown binary operator '${node.operator}'")
            }
        }
    }

    private fun evaluateCall(node: CallNode, frame: EvaluationFrame): Any? {
        if (node.name == "coalesce") {
            for (argument in node.arguments) {
                val value = evaluate(argument, frame)
                if (value != null && !(value is Number && value.toDouble().isNaN())) return value
            }
            return null
        }

        val arguments = node.arguments.map { evaluate(it, frame) }
        return evaluateTextCall(node, arguments, frame)
    }
}

/**
 * Evaluates a string-predicate call node, reusing the compiled Aho-Corasick
 * matchers and precompiled regex instead of per-call needle scans/regex compiles.
 * Shared with the bounds analyzer, which evaluates known-argument calls directly.
 */
internal fun evaluateTextCall(node: CallNode, arguments: List<Any?>, frame: EvaluationFrame): Any? = when (node.name) {
    INCLUDES -> if (node.matcherBindings.isEmpty()) {
        Values.call(INCLUDES, arguments)
    } else {
        val haystack = arguments.firstOrNull() ?: return false
        literalIncludes(haystack, arguments.drop(1), node, frame)
    }
    HAS_WORD -> if (node.matcherBindings.isEmpty()) {
        Values.call(HAS_WORD, arguments)
    } else {
        val haystack = arguments.firstOrNull() ?: return false
        literalHasWord(haystack, arguments.drop(1), node, frame)
    }
    HAS_GROUP -> {
        val needles = node.groupNeedles
        if (needles != null) {
            when (val haystack = arguments.getOrNull(0)) {
                is String -> Values.hasGroupMatches(haystack, needles)
                is List<*> -> haystack.any { item -> item is String && Values.hasGroupMatches(item, needles) }
                else -> false
            }
        } else {
            Values.call(HAS_GROUP, arguments)
        }
    }
    MATCHES -> {
        val regex = node.regex
        if (regex != null) {
            val value = arguments.getOrNull(0) as? String ?: return false
            regex.containsMatchIn(value)
        } else {
            Values.call(MATCHES, arguments)
        }
    }
    EXTRACT -> {
        val regex = node.regex
        if (regex != null) {
            val value = arguments.getOrNull(0) as? String ?: return null
            val match = regex.find(value) ?: return null
            match.groups.drop(1).firstOrNull { it != null }?.value ?: match.value
        } else {
            Values.call(EXTRACT, arguments)
        }
    }
    EXTRACT_NUM -> {
        val regex = node.regex
        if (regex != null) {
            val value = arguments.getOrNull(0) as? String ?: return null
            val match = regex.find(value) ?: return null
            val captured = match.groups.drop(1).firstOrNull { it != null }?.value ?: match.value
            captured.trim().toDoubleOrNull()?.takeUnless { it.isNaN() || it.isInfinite() }
        } else {
            Values.call(EXTRACT_NUM, arguments)
        }
    }
    else -> Values.call(node.name, arguments)
}

internal fun literalIncludes(haystack: Any?, needles: List<Any?>, node: CallNode, frame: EvaluationFrame): Boolean = when (haystack) {
    is String -> containsText(haystack, needles, node, frame)
    is List<*> -> haystack.any { item -> item is String && containsText(item, needles, node, frame) }
    else -> false
}

internal fun containsText(text: String, needles: List<Any?>, node: CallNode, frame: EvaluationFrame): Boolean {
    for (binding in node.matcherBindings) {
        val matcher = binding.matcher ?: continue
        val mask = frame.matcherMask(binding.matcherIndex, text, matcher)
        if (mask and binding.patternMask != 0L) return true
    }
    return needles.any { it is String && text.contains(it, ignoreCase = true) }
}

internal fun literalHasWord(haystack: Any?, needles: List<Any?>, node: CallNode, frame: EvaluationFrame): Boolean {
    fun matchesText(text: String): Boolean {
        // The indexed corpus form carries the same token boundaries as runtime
        // hasWord, so punctuation like `[Asura]` or `Asura/Flame` still matches.
        val padded = " ${Values.wordCorpus(text).orEmpty()} "
        for (binding in node.matcherBindings) {
            val matcher = binding.matcher ?: continue
            val mask = frame.matcherMask(binding.matcherIndex, padded, matcher)
            if (mask and binding.patternMask != 0L) return true
        }
        return needles.any { Values.hasWord(text, it as? String ?: "") }
    }
    return when (haystack) {
        is String -> matchesText(haystack)
        is List<*> -> haystack.any { item -> item is String && matchesText(item) }
        else -> false
    }
}

private class Specializer(
    private val factory: NodeFactory,
    private val constants: Map<String, Any?>,
    private val bindingMap: HashMap<Int, BindingNode>,
) {
    fun specialize(node: ExprNode): ExprNode = when (node) {
        is LiteralNode -> factory.literal(node.value)
        is VariableNode -> if (constants.containsKey(node.name)) {
            factory.literal(constants[node.name])
        } else {
            factory.variable(node.name, node.type)
        }
        is LambdaFieldNode -> if (node.variableName != SCORE_PSEUDO_VAR && constants.containsKey(node.variableName)) {
            factory.literal(constants[node.variableName])
        } else {
            factory.lambdaField(node.paramName, node.depth, node.variableName, node.type)
        }
        is ViewNode -> factory.view(node.kind, node.argument?.let(::specialize))
        is AggregateNode -> factory.aggregate(
            name = node.name,
            view = specialize(node.view) as ViewNode,
            paramName = node.paramName,
            lambdaDepth = node.lambdaDepth,
            body = node.body?.let(::specialize),
            type = node.type,
        )
        is BindingNode -> bindingMap[node.id] ?: throw IllegalStateException("Unresolved let binding")
        is UnaryNode -> factory.unary(node.operator, specialize(node.child))
        is BinaryNode -> factory.binary(node.operator, specialize(node.left), specialize(node.right))
        is TernaryNode -> factory.ternary(specialize(node.condition), specialize(node.thenBranch), specialize(node.elseBranch))
        is ArrayNode -> factory.array(node.items.map(::specialize))
        is CallNode -> factory.call(node.name, node.arguments.map(::specialize))
    }
}

internal class NodeMeta(
    val hostVariables: Set<String>,
    val outerHostVariables: Set<String>,
    val lambdaMask: Int,
    val usesViews: Boolean,
    val usesClusterViews: Boolean,
)

// Nodes are hash-consed per Program, so a memo keyed by identity turns the
// fan-out let DAG into a linear walk; without it, each query re-derives the
// referenced bindings' subtrees (exponential on chained fan-out rules).
private val nodeMetaCache = Collections.synchronizedMap(
    WeakHashMap<ExprNode, NodeMeta>(),
)

internal fun ExprNode.nodeMeta(): NodeMeta = nodeMetaCache[this] ?: computeNodeMeta().also { nodeMetaCache[this] = it }

internal val ExprNode.hostVariables: Set<String>
    get() = nodeMeta().hostVariables

private fun ExprNode.computeNodeMeta(): NodeMeta = when (this) {
    is LiteralNode -> NodeMeta(emptySet(), emptySet(), 0, usesViews = false, usesClusterViews = false)
    is VariableNode -> NodeMeta(setOf(name), setOf(name), 0, usesViews = false, usesClusterViews = false)
    is LambdaFieldNode -> NodeMeta(
        hostVariables = if (variableName == SCORE_PSEUDO_VAR) emptySet() else setOf(variableName),
        outerHostVariables = emptySet(),
        lambdaMask = 1 shl depth,
        usesViews = false,
        usesClusterViews = variableName == SCORE_PSEUDO_VAR,
    )
    is ViewNode -> {
        val argMeta = argument?.nodeMeta()
        val isCluster = kind == ViewKind.UNIT || kind == ViewKind.SLOT || argMeta?.usesClusterViews == true
        NodeMeta(
            hostVariables = argMeta?.hostVariables ?: emptySet(),
            outerHostVariables = argMeta?.outerHostVariables ?: emptySet(),
            lambdaMask = argMeta?.lambdaMask ?: 0,
            usesViews = true,
            usesClusterViews = isCluster,
        )
    }
    is AggregateNode -> {
        val viewMeta = view.nodeMeta()
        val bodyMeta = body?.nodeMeta()
        val boundBit = if (paramName != null) (1 shl lambdaDepth).inv() else -1
        NodeMeta(
            hostVariables = viewMeta.hostVariables + (bodyMeta?.hostVariables ?: emptySet()),
            outerHostVariables = viewMeta.outerHostVariables + (bodyMeta?.outerHostVariables ?: emptySet()),
            lambdaMask = viewMeta.lambdaMask or ((bodyMeta?.lambdaMask ?: 0) and boundBit),
            usesViews = true,
            usesClusterViews = viewMeta.usesClusterViews || bodyMeta?.usesClusterViews == true,
        )
    }
    is BindingNode -> expression.nodeMeta()
    is UnaryNode -> child.nodeMeta()
    is BinaryNode -> {
        val l = left.nodeMeta()
        val r = right.nodeMeta()
        NodeMeta(
            hostVariables = l.hostVariables + r.hostVariables,
            outerHostVariables = l.outerHostVariables + r.outerHostVariables,
            lambdaMask = l.lambdaMask or r.lambdaMask,
            usesViews = l.usesViews || r.usesViews,
            usesClusterViews = l.usesClusterViews || r.usesClusterViews,
        )
    }
    is TernaryNode -> {
        val c = condition.nodeMeta()
        val t = thenBranch.nodeMeta()
        val e = elseBranch.nodeMeta()
        NodeMeta(
            hostVariables = c.hostVariables + t.hostVariables + e.hostVariables,
            outerHostVariables = c.outerHostVariables + t.outerHostVariables + e.outerHostVariables,
            lambdaMask = c.lambdaMask or t.lambdaMask or e.lambdaMask,
            usesViews = c.usesViews || t.usesViews || e.usesViews,
            usesClusterViews = c.usesClusterViews || t.usesClusterViews || e.usesClusterViews,
        )
    }
    is ArrayNode -> combineNodeMeta(items)
    is CallNode -> combineNodeMeta(arguments)
}

private fun combineNodeMeta(children: List<ExprNode>): NodeMeta {
    if (children.isEmpty()) return NodeMeta(emptySet(), emptySet(), 0, usesViews = false, usesClusterViews = false)
    val hostVars = mutableSetOf<String>()
    val outerHostVars = mutableSetOf<String>()
    var mask = 0
    var views = false
    var clusterViews = false
    children.forEach { child ->
        val meta = child.nodeMeta()
        hostVars.addAll(meta.hostVariables)
        outerHostVars.addAll(meta.outerHostVariables)
        mask = mask or meta.lambdaMask
        if (meta.usesViews) views = true
        if (meta.usesClusterViews) clusterViews = true
    }
    return NodeMeta(hostVars, outerHostVars, mask, views, clusterViews)
}
