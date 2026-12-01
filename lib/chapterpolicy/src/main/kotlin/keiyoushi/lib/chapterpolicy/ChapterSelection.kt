package keiyoushi.lib.chapterpolicy

import java.util.IdentityHashMap
import java.util.Locale

/**
 * Selection strategies shared by chapter policies. All functions are pure and
 * parameterized by lambdas so they work for any chapter type.
 */
public object ChapterSelection {

    /** Stable tie-free score ordering; NaN never wins or loses spuriously. */
    public fun compareScoresDescending(l: Double, r: Double): Int = when {
        l.isNaN() && r.isNaN() -> 0
        l.isNaN() -> 1
        r.isNaN() -> -1
        else -> r.compareTo(l)
    }

    /** Unranked items sort last. */
    public fun compareNullableRanks(l: Int?, r: Int?): Int = when {
        l == r -> 0
        l == null -> 1
        r == null -> -1
        else -> l.compareTo(r)
    }

    /** First matching preference wins; null when nothing matches. */
    public fun preferredRank(preferences: List<String>, matches: (String) -> Boolean): Int? = preferences.indexOfFirst(matches).takeIf { it >= 0 }
}

/** Score-ranked pick order: best score, complete uploads, preferred source, originals. */
public fun <T> scoredUploadComparator(
    score: (T) -> Double,
    sourceRank: (T) -> Int?,
    partial: (T) -> Boolean,
    isAlt: (T) -> Boolean,
): Comparator<T> = Comparator { l, r ->
    ChapterSelection.compareScoresDescending(score(l), score(r)).takeIf { it != 0 }
        ?: partial(l).compareTo(partial(r)).takeIf { it != 0 }
        ?: ChapterSelection.compareNullableRanks(sourceRank(l), sourceRank(r)).takeIf { it != 0 }
        ?: isAlt(l).compareTo(isAlt(r))
}

/** Fallback pick order when no rule scores exist: complete uploads, preferred source, originals. */
public fun <T> builtInUploadComparator(
    sourceRank: (T) -> Int?,
    partial: (T) -> Boolean,
    isAlt: (T) -> Boolean,
): Comparator<T> = Comparator { l, r ->
    partial(l).compareTo(partial(r)).takeIf { it != 0 }
        ?: ChapterSelection.compareNullableRanks(sourceRank(l), sourceRank(r)).takeIf { it != 0 }
        ?: isAlt(l).compareTo(isAlt(r))
}

/**
 * Keeps the best item per row: score-ranked when rule scores exist,
 * partial-then-source-ranked otherwise.
 */
public fun <T> selectPicks(
    uploads: List<T>,
    scores: Map<T, Double>?,
    partial: (T) -> Boolean,
    isAlt: (T) -> Boolean,
    rowKey: (T) -> Any?,
    sourceRank: (T) -> Int?,
): Set<T> {
    val comparator = if (scores == null) {
        builtInUploadComparator(sourceRank, partial, isAlt)
    } else {
        scoredUploadComparator({ scores.getValue(it) }, sourceRank, partial, isAlt)
    }
    return uploads.sortedWith(comparator).distinctBy(rowKey).toSet()
}

/**
 * One upload per series row: picks survive, but a partial pick gives way when a
 * complete pick covers the same row.
 */
public fun <T> filterOnePerGroup(
    visibleUploads: List<T>,
    picks: Set<T>,
    rowKeyNoGroup: (T) -> Any?,
    partial: (T) -> Boolean,
): List<T> {
    val completeRows = picks.filterNot(partial).mapTo(HashSet()) { rowKeyNoGroup(it) }
    return visibleUploads.filter { it in picks && (!partial(it) || rowKeyNoGroup(it) !in completeRows) }
}

/** Best pick per row by the given comparator. */
public fun <T> filterOnePerChapter(
    visibleUploads: List<T>,
    picks: Set<T>,
    rowKeyNoGroup: (T) -> Any?,
    winner: Comparator<T>,
): List<T> = visibleUploads.filter { it in picks }
    .groupBy(rowKeyNoGroup)
    .mapNotNull { (_, same) -> same.minWithOrNull(winner) }

/**
 * Drops non-pick uploads that are copies of an already-kept upload within the
 * same row.
 */
public fun <T> filterCopies(
    visibleUploads: List<T>,
    picks: Set<T>,
    rowKeyNoGroup: (T) -> Any?,
    size: (T) -> Double?,
    isCopyOf: (T, T) -> Boolean,
): List<T> {
    val copies = visibleUploads
        .groupBy(rowKeyNoGroup)
        .values
        .flatMapTo(HashSet()) { row ->
            val kept = ArrayList<T>()
            row.sortedWith(
                compareByDescending<T> { it in picks }.thenByDescending { size(it) ?: 0.0 },
            ).filter { upload ->
                val keep = upload in picks || kept.none { isCopyOf(upload, it) }
                if (keep) kept += upload
                !keep
            }
        }
    return visibleUploads.filterNot { it in copies }
}

/**
 * Deduplicates [items] by [keyOf], leaving items with a `null` key unmerged
 * while preserving original order and picking the best item per key using [winnerComparator].
 */
public fun <T> deduplicateByKey(
    items: List<T>,
    keyOf: (T) -> Any?,
    winnerComparator: Comparator<T>,
): List<T> = deduplicateClusters(items, keyOf, winnerComparator)

/** Sticky-group hysteresis configuration for [deduplicateClusters]. */
public class ClusterStickyConfig<T>(
    public val scoreOf: (T) -> Double,
    public val groupOf: (T) -> String?,
    public val marginOf: (T) -> Double?,
    public val orderKeyOf: (T) -> Double? = { null },
)

private class ClusterUnit<T>(
    val items: List<T>,
    val best: T,
    val weakest: T,
    val groupKey: String?,
    val unitScore: Double,
)

private class ClusterSlot<T>(
    val units: List<ClusterUnit<T>>,
    val orderKey: Double?,
)

/**
 * Atomic split-cluster deduplication with optional sticky-group hysteresis.
 *
 * Items with a `null` [keyOf] are left unmerged in their original positions.
 * Non-null slots are partitioned into atomic units by [unitOf] (with `null`
 * treating each item as its own single-item unit). The winning unit keeps all
 * of its items in original order while competing units in the slot are dropped.
 */
public fun <T> deduplicateClusters(
    items: List<T>,
    keyOf: (T) -> Any?,
    winnerComparator: Comparator<T>,
    unitOf: (T) -> Any? = { null },
    sticky: ClusterStickyConfig<T>? = null,
): List<T> {
    if (items.size <= 1) return items
    val survivors = IdentityHashMap<T, Boolean>(items.size)
    val slotBuckets = LinkedHashMap<Any, MutableList<T>>(items.size)
    for (item in items) {
        val key = keyOf(item)
        if (key == null) {
            survivors[item] = true
        } else {
            slotBuckets.getOrPut(key) { ArrayList(2) }.add(item)
        }
    }
    if (slotBuckets.isEmpty()) return items

    val unitComparator = Comparator<ClusterUnit<T>> { a, b ->
        if (sticky != null) {
            val scoreCmp = ChapterSelection.compareScoresDescending(a.unitScore, b.unitScore)
            if (scoreCmp != 0) return@Comparator scoreCmp
        }
        winnerComparator.compare(a.weakest, b.weakest).takeIf { it != 0 }
            ?: winnerComparator.compare(a.best, b.best)
    }

    val slots = slotBuckets.values.map { slotItems ->
        val unitBuckets = LinkedHashMap<Any, MutableList<T>>(slotItems.size)
        for (item in slotItems) {
            val unitKey = unitOf(item)
            if (unitKey == null) {
                unitBuckets[Any()] = mutableListOf(item)
            } else {
                unitBuckets.getOrPut(unitKey) { ArrayList(2) }.add(item)
            }
        }
        val units = unitBuckets.values.map { unitItems ->
            val best = unitItems.minWith(winnerComparator)
            val weakest = if (unitItems.size == 1) best else unitItems.maxWith(winnerComparator)
            val unitScore = if (sticky == null) 0.0 else unitItems.minOf(sticky.scoreOf)
            val groupKey = if (sticky == null) {
                null
            } else {
                unitItems.map { normalizeClusterGroup(sticky.groupOf(it)) }.distinct().singleOrNull()
            }
            ClusterUnit(unitItems, best, weakest, groupKey, unitScore)
        }
        val orderKey = sticky?.let { cfg -> slotItems.mapNotNull(cfg.orderKeyOf).minOrNull() }
        ClusterSlot(units, orderKey)
    }

    val orderedSlots = if (sticky == null) {
        slots
    } else {
        slots.withIndex().sortedWith { l, r ->
            val lo = l.value.orderKey
            val ro = r.value.orderKey
            when {
                lo == ro -> l.index.compareTo(r.index)
                lo == null -> 1
                ro == null -> -1
                else -> lo.compareTo(ro)
            }
        }.map { it.value }
    }

    var activeGroup: String? = null
    for (slot in orderedSlots) {
        val topUnit = slot.units.minWith(unitComparator)
        val chosen = if (sticky != null && activeGroup != null) {
            val activeUnit = slot.units.filter { it.groupKey == activeGroup }.minWithOrNull(unitComparator)
            if (activeUnit != null && activeUnit !== topUnit && shouldStick(topUnit, activeUnit, sticky.marginOf)) {
                activeUnit
            } else {
                topUnit
            }
        } else {
            topUnit
        }
        if (sticky != null) activeGroup = chosen.groupKey
        for (item in chosen.items) survivors[item] = true
    }

    return items.filter { it in survivors }
}

private fun normalizeClusterGroup(group: String?): String? = group?.trim()?.takeIf(String::isNotEmpty)?.lowercase(Locale.ROOT)

private fun <T> shouldStick(
    topUnit: ClusterUnit<T>,
    activeUnit: ClusterUnit<T>,
    marginOf: (T) -> Double?,
): Boolean {
    val topMargin = topUnit.items.mapNotNull(marginOf).minOrNull()
    val activeMargin = activeUnit.items.mapNotNull(marginOf).minOrNull()
    val margin = when {
        topMargin != null && activeMargin != null -> minOf(topMargin, activeMargin)
        topMargin != null -> topMargin
        activeMargin != null -> activeMargin
        else -> 0.0
    }
    return margin > 0.0 &&
        topUnit.unitScore.isFinite() &&
        activeUnit.unitScore.isFinite() &&
        (topUnit.unitScore - activeUnit.unitScore) <= margin
}
