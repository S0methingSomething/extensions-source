package keiyoushi.lib.chapterpolicy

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
): List<T> {
    if (items.size <= 1) return items
    val buckets = LinkedHashMap<Any, MutableList<T>>(items.size)
    for (item in items) {
        val key = keyOf(item)
        if (key == null) {
            buckets[Any()] = mutableListOf(item)
        } else {
            buckets.getOrPut(key) { ArrayList(2) }.add(item)
        }
    }
    return buckets.values.mapNotNull { group ->
        if (group.size == 1) group[0] else group.minWithOrNull(winnerComparator)
    }
}
