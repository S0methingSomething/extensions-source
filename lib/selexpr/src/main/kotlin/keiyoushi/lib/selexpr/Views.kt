package keiyoushi.lib.selexpr

import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

public class SeriesViewItem internal constructor(internal val data: ItemViewData) {
    public fun setScore(score: Double) {
        data.score = score
    }
}

internal class ItemViewData(
    val numeric: DoubleArray,
    val booleans: BooleanArray,
    val objects: Array<Any?>,
    val presence: ByteArray,
    val chapterNumber: Double? = null,
    val volume: String? = null,
    val group: String? = null,
) {
    var score: Double = 0.0
    var index: Int = -1
}

private data class ExactViewKey(val scopeKey: Long, val numberBits: Long)
private data class IntLongCacheKey(val nodeId: Int, val key: Long)
private data class IntStringCacheKey(val nodeId: Int, val key: String)
private data class IntExactCacheKey(val nodeId: Int, val key: ExactViewKey)

private val NULL_SENTINEL = Any()

public class SeriesViewContext internal constructor(
    internal val items: List<ItemViewData>,
    private val program: Program,
) {
    public val hasVolumeCollision: Boolean
    private val volumeIdsByItem = IntArray(items.size)
    private val scopeKeys = LongArray(items.size) { -1L }
    private val exactKeys = arrayOfNulls<ExactViewKey>(items.size)
    private val groupKeys = arrayOfNulls<String>(items.size)
    private val bucketGroupKeys = LongArray(items.size) { -1L }

    private val byBucket = HashMap<Long, MutableList<ItemViewData>>()
    private val byExact = HashMap<ExactViewKey, MutableList<ItemViewData>>()
    private val byGroup = HashMap<String, MutableList<ItemViewData>>()
    private val byBucketGroup = HashMap<Long, MutableList<ItemViewData>>()

    private val seriesCache = ConcurrentHashMap<Int, Any>()
    private val bucketCache = ConcurrentHashMap<IntLongCacheKey, Any>()
    private val exactCache = ConcurrentHashMap<IntExactCacheKey, Any>()
    private val groupCache = ConcurrentHashMap<IntStringCacheKey, Any>()
    private val bucketGroupCache = ConcurrentHashMap<IntLongCacheKey, Any>()
    private val windowPartitions = ConcurrentHashMap<Int, Map<Any, List<ItemViewData>>>()

    init {
        val normalizedVolumes = HashMap<String, String>()
        val normalizedGroups = HashMap<String, String>()
        val volumeIdMap = HashMap<String, Int>()
        val groupIdMap = HashMap<String, Int>()
        var nextVolumeId = 1
        var nextGroupId = 1

        fun resolveVolumeId(raw: String?): Int? {
            val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val norm = normalizedVolumes.getOrPut(trimmed) { trimmed.lowercase(Locale.ROOT) }
            return volumeIdMap.getOrPut(norm) { nextVolumeId++ }
        }

        val itemVolumeIds = IntArray(items.size)
        val firstVolumeByInt = HashMap<Int, Int>()
        var collision = false
        items.forEachIndexed { index, item ->
            val vid = resolveVolumeId(item.volume) ?: 0
            itemVolumeIds[index] = vid
            val ch = item.chapterNumber
            if (vid != 0 && ch != null && ch.isFinite() && ch >= 0.0) {
                val intPart = ch.toInt()
                val first = firstVolumeByInt[intPart]
                if (first == null) {
                    firstVolumeByInt[intPart] = vid
                } else if (first != vid) {
                    collision = true
                }
            }
        }
        hasVolumeCollision = collision

        val scopeIdMap = HashMap<Long, Long>()
        var nextScopeId = 1L

        items.forEachIndexed { index, item ->
            item.index = index
            val vid = if (hasVolumeCollision) itemVolumeIds[index] else 0
            volumeIdsByItem[index] = vid

            val rawGroup = item.group?.trim()?.takeIf { it.isNotEmpty() }
            val groupNorm = rawGroup?.let { normalizedGroups.getOrPut(it) { it.lowercase(Locale.ROOT) } }
            groupKeys[index] = groupNorm
            val gid = groupNorm?.let { groupIdMap.getOrPut(it) { nextGroupId++ } } ?: 0
            if (groupNorm != null) {
                byGroup.getOrPut(groupNorm) { mutableListOf() }.add(item)
            }

            val ch = item.chapterNumber
            if (ch != null && ch.isFinite() && ch >= 0.0) {
                val intPart = ch.toInt()
                val scopeKey = vid.toLong() shl 32 or (intPart.toLong() and 0xffff_ffffL)
                scopeKeys[index] = scopeKey
                byBucket.getOrPut(scopeKey) { mutableListOf() }.add(item)

                val cleanCh = if (ch == 0.0) 0.0 else ch
                val exactKey = ExactViewKey(scopeKey, cleanCh.toBits())
                exactKeys[index] = exactKey
                byExact.getOrPut(exactKey) { mutableListOf() }.add(item)

                if (gid != 0) {
                    val scopeId = scopeIdMap.getOrPut(scopeKey) { nextScopeId++ }
                    val bgKey = scopeId shl 32 or gid.toLong()
                    bucketGroupKeys[index] = bgKey
                    byBucketGroup.getOrPut(bgKey) { mutableListOf() }.add(item)
                }
            }
        }
    }

    internal fun bucketItems(itemIndex: Int): List<ItemViewData> {
        val key = scopeKeys.getOrNull(itemIndex)?.takeIf { it >= 0L } ?: return emptyList()
        return byBucket[key] ?: emptyList()
    }

    internal fun bucketAt(itemIndex: Int, chapterNumber: Double): List<ItemViewData> {
        if (!chapterNumber.isFinite() || chapterNumber < 0.0) return emptyList()
        val vid = volumeIdsByItem.getOrElse(itemIndex) { 0 }
        val key = vid.toLong() shl 32 or (chapterNumber.toInt().toLong() and 0xffff_ffffL)
        return byBucket[key] ?: emptyList()
    }

    internal fun sameNumberItems(itemIndex: Int): List<ItemViewData> {
        val key = exactKeys.getOrNull(itemIndex) ?: return emptyList()
        return byExact[key] ?: emptyList()
    }

    internal fun sameGroupItems(itemIndex: Int): List<ItemViewData> {
        val key = groupKeys.getOrNull(itemIndex) ?: return emptyList()
        return byGroup[key] ?: emptyList()
    }

    internal fun sameBucketGroupItems(itemIndex: Int): List<ItemViewData> {
        val key = bucketGroupKeys.getOrNull(itemIndex)?.takeIf { it >= 0L } ?: return emptyList()
        return byBucketGroup[key] ?: emptyList()
    }

    internal fun windowItems(
        rules: Rules,
        keyExpr: ExprNode,
        frame: EvaluationFrame,
    ): List<ItemViewData> {
        val partition = windowPartitions.getOrPut(keyExpr.id) { buildWindowPartition(rules, keyExpr) }
        val rawKey = rules.evaluate(keyExpr, frame)
        val key = normalizeDedupKey(rawKey) ?: return emptyList()
        return partition[key] ?: emptyList()
    }

    private fun buildWindowPartition(rules: Rules, keyExpr: ExprNode): Map<Any, List<ItemViewData>> {
        val evalFrame = EvaluationFrame(
            slots = program.variableSlots,
            variableNames = program.variableNames,
            nodeCount = program.nodeCount,
            matcherCount = program.matcherCount,
        )
        val result = HashMap<Any, MutableList<ItemViewData>>()
        items.forEach { item ->
            evalFrame.clear()
            for (slot in item.presence.indices) {
                when (item.presence[slot]) {
                    EvaluationFrame.PRESENCE_NUMERIC -> evalFrame.setBySlot(slot, item.numeric[slot].takeUnless { it.isNaN() })
                    EvaluationFrame.PRESENCE_BOOLEAN -> evalFrame.setBySlot(slot, item.booleans[slot])
                    EvaluationFrame.PRESENCE_OBJECT -> evalFrame.setBySlot(slot, item.objects[slot])
                }
            }
            val key = normalizeDedupKey(rules.evaluate(keyExpr, evalFrame))
            if (key != null) {
                result.getOrPut(key) { mutableListOf() }.add(item)
            }
        }
        return result
    }

    internal fun cachedAggregate(node: AggregateNode, itemIndex: Int): Pair<Boolean, Any?> {
        val meta = node.nodeMeta()
        if (meta.lambdaMask != 0 || meta.outerHostVariables.isNotEmpty() || itemIndex < 0) {
            return false to null
        }
        val raw = when (node.view.kind) {
            ViewKind.SERIES -> seriesCache[node.id]
            ViewKind.BUCKET -> scopeKeys.getOrNull(itemIndex)?.takeIf { it >= 0L }
                ?.let { bucketCache[IntLongCacheKey(node.id, it)] }
            ViewKind.SAME_NUMBER -> exactKeys.getOrNull(itemIndex)
                ?.let { exactCache[IntExactCacheKey(node.id, it)] }
            ViewKind.SAME_GROUP -> groupKeys.getOrNull(itemIndex)
                ?.let { groupCache[IntStringCacheKey(node.id, it)] }
            ViewKind.SAME_BUCKET_GROUP -> bucketGroupKeys.getOrNull(itemIndex)?.takeIf { it >= 0L }
                ?.let { bucketGroupCache[IntLongCacheKey(node.id, it)] }
            ViewKind.BUCKET_AT, ViewKind.WINDOW, ViewKind.UNIT, ViewKind.SLOT -> null
        } ?: return false to null
        return true to if (raw === NULL_SENTINEL) null else raw
    }

    internal fun putCachedAggregate(node: AggregateNode, itemIndex: Int, value: Any?) {
        val meta = node.nodeMeta()
        if (meta.lambdaMask != 0 || meta.outerHostVariables.isNotEmpty() || itemIndex < 0) return
        val wrapped = value ?: NULL_SENTINEL
        when (node.view.kind) {
            ViewKind.SERIES -> seriesCache.putIfAbsent(node.id, wrapped)
            ViewKind.BUCKET -> scopeKeys.getOrNull(itemIndex)?.takeIf { it >= 0L }
                ?.let { bucketCache.putIfAbsent(IntLongCacheKey(node.id, it), wrapped) }
            ViewKind.SAME_NUMBER -> exactKeys.getOrNull(itemIndex)
                ?.let { exactCache.putIfAbsent(IntExactCacheKey(node.id, it), wrapped) }
            ViewKind.SAME_GROUP -> groupKeys.getOrNull(itemIndex)
                ?.let { groupCache.putIfAbsent(IntStringCacheKey(node.id, it), wrapped) }
            ViewKind.SAME_BUCKET_GROUP -> bucketGroupKeys.getOrNull(itemIndex)?.takeIf { it >= 0L }
                ?.let { bucketGroupCache.putIfAbsent(IntLongCacheKey(node.id, it), wrapped) }
            ViewKind.BUCKET_AT, ViewKind.WINDOW, ViewKind.UNIT, ViewKind.SLOT -> Unit
        }
    }
}

internal fun EvaluationFrame.setBySlot(slot: Int, value: Any?) {
    setSlot(slot, value)
}

internal fun evaluateLambdaField(rules: Rules, node: LambdaFieldNode, frame: EvaluationFrame): Any? {
    val item = frame.lambdaItems?.getOrNull(node.depth)
        ?: throw SelExprException("No item bound for lambda parameter '${node.paramName}'")
    if (node.variableName == SCORE_PSEUDO_VAR) return item.score
    val slot = rules.program.variableSlots[node.variableName]
        ?: throw SelExprException("Unknown variable '${node.variableName}'")
    return frame.snapshotValue(item, slot)
}

internal fun evaluateView(rules: Rules, node: ViewNode, frame: EvaluationFrame): List<ItemViewData> {
    val context = frame.viewContext
    val idx = frame.currentViewItemIndex
    return when (node.kind) {
        ViewKind.SERIES -> context?.items ?: listOf(frame.captureSnapshot())
        ViewKind.BUCKET -> if (context != null && idx >= 0) context.bucketItems(idx) else listOf(frame.captureSnapshot())
        ViewKind.SAME_NUMBER -> if (context != null && idx >= 0) context.sameNumberItems(idx) else listOf(frame.captureSnapshot())
        ViewKind.SAME_GROUP -> if (context != null && idx >= 0) context.sameGroupItems(idx) else emptyList()
        ViewKind.SAME_BUCKET_GROUP -> if (context != null && idx >= 0) context.sameBucketGroupItems(idx) else emptyList()
        ViewKind.BUCKET_AT -> evaluateBucketAtView(rules, node, frame, context, idx)
        ViewKind.WINDOW -> evaluateWindowView(rules, node, frame, context, idx)
        ViewKind.UNIT -> frame.clusterUnitItems ?: emptyList()
        ViewKind.SLOT -> frame.clusterSlotItems ?: emptyList()
    }
}

private fun evaluateBucketAtView(
    rules: Rules,
    node: ViewNode,
    frame: EvaluationFrame,
    context: SeriesViewContext?,
    idx: Int,
): List<ItemViewData> {
    if (context == null || idx < 0) return emptyList()
    val arg = node.argument ?: return emptyList()
    val target = rules.evaluate(arg, frame) ?: return emptyList()
    return context.bucketAt(idx, Values.asNumber(target))
}

private fun evaluateWindowView(
    rules: Rules,
    node: ViewNode,
    frame: EvaluationFrame,
    context: SeriesViewContext?,
    idx: Int,
): List<ItemViewData> {
    if (context == null || idx < 0) return emptyList()
    val keyExpr = node.argument ?: return emptyList()
    return context.windowItems(rules, keyExpr, frame)
}

internal fun evaluateAggregate(rules: Rules, node: AggregateNode, frame: EvaluationFrame): Any? {
    val context = frame.viewContext
    val itemIndex = frame.currentViewItemIndex
    if (context != null) {
        val (hit, cached) = context.cachedAggregate(node, itemIndex)
        if (hit) return cached
    }
    val items = evaluateView(rules, node.view, frame)
    val body = node.body
    val result: Any? = if (body == null) {
        items.size.toDouble()
    } else {
        computeAggregateWithBody(rules, node, items, body, frame)
    }
    context?.putCachedAggregate(node, itemIndex, result)
    return result
}

private fun computeAggregateWithBody(
    rules: Rules,
    node: AggregateNode,
    items: List<ItemViewData>,
    body: ExprNode,
    frame: EvaluationFrame,
): Any? {
    val lambdaItems = frame.ensureLambdaItems()
    val previous = lambdaItems[node.lambdaDepth]
    try {
        return when (node.name) {
            "count" -> {
                var total = 0
                for (item in items) {
                    lambdaItems[node.lambdaDepth] = item
                    if (Values.isTruthy(rules.evaluate(body, frame))) total++
                }
                total.toDouble()
            }
            "any" -> {
                var found = false
                for (item in items) {
                    lambdaItems[node.lambdaDepth] = item
                    if (Values.isTruthy(rules.evaluate(body, frame))) {
                        found = true
                        break
                    }
                }
                found
            }
            "all" -> {
                var matched = true
                for (item in items) {
                    lambdaItems[node.lambdaDepth] = item
                    if (!Values.isTruthy(rules.evaluate(body, frame))) {
                        matched = false
                        break
                    }
                }
                matched
            }
            "distinctCount" -> {
                val seen = HashSet<Any>()
                for (item in items) {
                    lambdaItems[node.lambdaDepth] = item
                    val normalized = normalizeDedupKey(rules.evaluate(body, frame))
                    if (normalized != null) seen.add(normalized)
                }
                seen.size.toDouble()
            }
            else -> computeNumericAggregate(rules, node.name, items, body, node.lambdaDepth, lambdaItems, frame)
        }
    } finally {
        lambdaItems[node.lambdaDepth] = previous
    }
}

private fun computeNumericAggregate(
    rules: Rules,
    name: String,
    items: List<ItemViewData>,
    body: ExprNode,
    depth: Int,
    lambdaItems: Array<ItemViewData?>,
    frame: EvaluationFrame,
): Any? {
    var sum = 0.0
    var count = 0
    var min = Double.POSITIVE_INFINITY
    var max = Double.NEGATIVE_INFINITY
    val values = if (name == "median") ArrayList<Double>(items.size) else null
    for (item in items) {
        lambdaItems[depth] = item
        val raw = rules.evaluate(body, frame) ?: continue
        val number = Values.asNumber(raw)
        if (!number.isFinite()) continue
        sum += number
        count++
        if (number < min) min = number
        if (number > max) max = number
        values?.add(number)
    }
    return when (name) {
        "sum" -> if (count == 0) 0.0 else sum
        "avg" -> if (count == 0) null else sum / count
        "minOf" -> if (count == 0) null else min
        "maxOf" -> if (count == 0) null else max
        "median" -> if (values == null || values.isEmpty()) {
            null
        } else {
            values.sort()
            val mid = values.size / 2
            if (values.size % 2 == 1) values[mid] else (values[mid - 1] + values[mid]) / 2.0
        }
        else -> throw SelExprException("Unknown aggregate '$name'")
    }
}

public fun EvaluationFrame.captureViewItem(
    chapterNumber: Double?,
    volume: String?,
    group: String?,
): SeriesViewItem = SeriesViewItem(captureSnapshot(chapterNumber, volume, group))

public fun Rules.createSeriesViewContext(items: List<SeriesViewItem>): SeriesViewContext = SeriesViewContext(items.map { it.data }, program)

public fun EvaluationFrame.bindSeriesView(context: SeriesViewContext, index: Int) {
    viewContext = context
    currentViewItemIndex = index
}

public fun Rules.evaluateUnitScore(
    frame: EvaluationFrame,
    unitItems: List<SeriesViewItem>,
    slotItems: List<SeriesViewItem>,
): Double? {
    val rep = unitItems.firstOrNull()?.data
    if (rep != null) {
        frame.loadSnapshot(rep)
        frame.currentViewItemIndex = rep.index
    }
    frame.clusterUnitItems = unitItems.map { it.data }
    frame.clusterSlotItems = slotItems.map { it.data }
    return try {
        evaluateGatedKeyRules(
            rules = program.unitScoreRules,
            evaluate = { evaluate(it, frame) },
            normalize = ::normalizeUnitScore,
        ) as Double?
    } finally {
        frame.clusterUnitItems = null
        frame.clusterSlotItems = null
    }
}
