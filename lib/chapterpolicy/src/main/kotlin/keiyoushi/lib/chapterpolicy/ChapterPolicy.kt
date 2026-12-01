package keiyoushi.lib.chapterpolicy

import keiyoushi.lib.selexpr.BucketFacts
import keiyoushi.lib.selexpr.BucketIndex
import keiyoushi.lib.selexpr.EvaluationFrame
import keiyoushi.lib.selexpr.Rules
import keiyoushi.lib.selexpr.VariableType
import keiyoushi.lib.selexpr.dedupSticky
import keiyoushi.lib.selexpr.dedupUnit
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.util.Locale

private const val MILLIS_PER_DAY = 86_400_000.0
private const val PARALLEL_EVAL_THRESHOLD = 64

/** Age in days, clamped at zero; null when the item carries no timestamp. */
public fun chapterAgeDays(nowMillis: Long, uploadedAtMillis: Long?): Double? = uploadedAtMillis?.let { ((nowMillis - it).coerceAtLeast(0L) / MILLIS_PER_DAY) }

/** The bucket-fact variable names rules may reference. */
public val BUCKET_FACT_VARIABLES: Set<String> = setOf(
    "isDecimal",
    "parts",
    "fullExists",
    "fullSameGroup",
    "fullExistsAnyVolume",
    "fullPages",
    "decimalPagesSum",
    "isCleanBody",
    "bucketParts",
    "bucketDecimalPagesSum",
    "fullSameGroupPages",
    "sameNumberCount",
    "sameNumberGroups",
    "hasPrevChapter",
    "hasNextChapter",
)

/** Policy-neutral series-level baseline statistics computed over candidate-eligible uploads. */
public val SERIES_BASELINE_VARIABLES: Set<String> = setOf(
    "seriesChapterCount",
    "seriesMedianPages",
    "seriesMedianWidth",
    "seriesMedianMbPerPage",
    "groupChapters",
)

/** Shared typed variable schema for extensions integrating `ChapterPolicy` and `SelExpr`. */
public val STANDARD_CHAPTER_RULE_VARIABLES: Map<String, VariableType> = mapOf(
    "group" to VariableType.STRING,
    "scanlator" to VariableType.STRING,
    "chapter" to VariableType.STRING,
    "slug" to VariableType.STRING,
    "source" to VariableType.STRING,
    "title" to VariableType.STRING,
    "type" to VariableType.STRING,
    "status" to VariableType.STRING,
    "originalLanguage" to VariableType.STRING,
    "seriesSlug" to VariableType.STRING,
    "number" to VariableType.NUMBER,
    "volume" to VariableType.NUMBER,
    "ageDays" to VariableType.NUMBER,
    "pages" to VariableType.NUMBER,
    "size" to VariableType.NUMBER,
    "width" to VariableType.NUMBER,
    "likes" to VariableType.NUMBER,
    "groupRank" to VariableType.NUMBER,
    "sourceRank" to VariableType.NUMBER,
    "year" to VariableType.NUMBER,
    "partial" to VariableType.BOOLEAN,
    "isAlt" to VariableType.BOOLEAN,
    "isVolume" to VariableType.BOOLEAN,
    "preferredGroups" to VariableType.LIST,
    "preferredScanlators" to VariableType.LIST,
    "preferredSources" to VariableType.LIST,
    "genres" to VariableType.LIST,
    "isDecimal" to VariableType.BOOLEAN,
    "parts" to VariableType.NUMBER,
    "fullExists" to VariableType.BOOLEAN,
    "fullSameGroup" to VariableType.BOOLEAN,
    "fullExistsAnyVolume" to VariableType.BOOLEAN,
    "fullPages" to VariableType.NUMBER,
    "decimalPagesSum" to VariableType.NUMBER,
    "isCleanBody" to VariableType.BOOLEAN,
    "bucketParts" to VariableType.NUMBER,
    "bucketDecimalPagesSum" to VariableType.NUMBER,
    "fullSameGroupPages" to VariableType.NUMBER,
    "sameNumberCount" to VariableType.NUMBER,
    "sameNumberGroups" to VariableType.NUMBER,
    "hasPrevChapter" to VariableType.BOOLEAN,
    "hasNextChapter" to VariableType.BOOLEAN,
    "seriesChapterCount" to VariableType.NUMBER,
    "seriesMedianPages" to VariableType.NUMBER,
    "seriesMedianWidth" to VariableType.NUMBER,
    "seriesMedianMbPerPage" to VariableType.NUMBER,
    "groupChapters" to VariableType.NUMBER,
)

/** Maps a policy-agnostic chapter type onto the fields the rules engine reads. */
public class ChapterAdapter<T>(
    public val id: (T) -> String,
    public val number: (T) -> Double?,
    public val volume: (T) -> String?,
    public val group: (T) -> String?,
    public val pages: (T) -> Int?,
    public val isPartial: (T) -> Boolean,
    public val uploadedAtMillis: (T) -> Long?,
    /** Binds every rule-facing field except ageDays, likes, bucket facts, and series baselines. */
    public val bindFields: (item: T, bind: (String, Any?) -> Unit) -> Unit,
    public val sizeMb: (T) -> Double? = { null },
    public val widthPx: (T) -> Int? = { null },
)

public class PolicyResult<T>(
    public val items: List<T>,
    public val hidden: Set<T>,
    public val scores: Map<T, Double>,
    public val labels: Map<T, List<String>>,
    public val likes: Map<String, Int>?,
    public val dedupKeys: Map<T, Any?>? = null,
    public val dedupUnits: Map<T, Any?>? = null,
    public val dedupStickyMargins: Map<T, Double>? = null,
) {
    public val visible: List<T> get() = items.filterNot { it in hidden }
}

/**
 * Evaluates a compiled rule set against a sequence of chapters: candidate
 * pre-filtering, bucket facts, hides/keeps, scores, labels, and policy dedup keys,
 * with likes fetched at most once when some rule needs them.
 */
public class ChapterPolicy<T>(
    /** Documented rule variables; the engine reads what the compiled rules actually use. */
    public val variables: Map<String, VariableType> = emptyMap(),
    private val adapter: ChapterAdapter<T>,
) {

    /** True when any rule part reads the likes variable. */
    public fun usesLikes(rules: Rules?): Boolean = rules != null && rules.policyDependsOn("likes")

    /**
     * @param fetchLikes invoked at most once, and only when needed
     * @param forceLikes fetches likes even without rules referencing them
     *   (policies that need likes for their own tie-breaking)
     */
    public fun evaluate(
        items: List<T>,
        rules: Rules?,
        nowMillis: Long,
        fetchLikes: (() -> Map<String, Int>?)? = null,
        forceLikes: Boolean = false,
    ): PolicyResult<T> {
        if (rules == null) {
            val likes = if (forceLikes && fetchLikes != null) fetchLikes() else null
            return PolicyResult(items, emptySet(), emptyMap(), emptyMap(), likes, null)
        }
        val likesNeeded = usesLikes(rules) || forceLikes
        val likes = if (likesNeeded && fetchLikes != null) fetchLikes() else null
        val context = prepareEvaluation(items, rules, nowMillis, likes)
        return evaluateSlice(context, context.eligible).toPolicyResult(context.eligible, likes)
    }

    /**
     * Coroutine-friendly counterpart to [evaluate] that fetches likes on the caller's
     * context (at most once) and runs candidate filtering, bucket indexing, and rule
     * evaluation on [dispatcher], chunking larger lists across worker coroutines.
     */
    public suspend fun evaluateAsync(
        items: List<T>,
        rules: Rules?,
        nowMillis: Long,
        fetchLikes: (suspend () -> Map<String, Int>?)? = null,
        forceLikes: Boolean = false,
        dispatcher: CoroutineDispatcher = Dispatchers.Default,
    ): PolicyResult<T> {
        if (rules == null) {
            val likes = if (forceLikes && fetchLikes != null) fetchLikes() else null
            return PolicyResult(items, emptySet(), emptyMap(), emptyMap(), likes, null)
        }
        val likesNeeded = usesLikes(rules) || forceLikes
        val likes = if (likesNeeded && fetchLikes != null) fetchLikes() else null
        return withContext(dispatcher) {
            val context = prepareEvaluation(items, rules, nowMillis, likes)
            val eligible = context.eligible
            if (eligible.size < PARALLEL_EVAL_THRESHOLD) {
                evaluateSlice(context, eligible).toPolicyResult(eligible, likes)
            } else {
                val workers = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
                val chunkSize = (eligible.size + workers - 1) / workers
                val slices = coroutineScope {
                    eligible.chunked(chunkSize).map { chunk ->
                        async { evaluateSlice(context, chunk) }
                    }.awaitAll()
                }
                mergeSlices(eligible, slices, likes, rules.hasDedupPolicy, rules.hasDedupUnitRules, rules.hasDedupStickyRules)
            }
        }
    }

    private class EvaluationContext<T>(
        val rules: Rules,
        val nowMillis: Long,
        val eligible: List<T>,
        val bucketIndex: BucketIndex<T>?,
        val seriesBaselines: SeriesBaselines?,
        val groupCounts: Map<String, Int>?,
        val likes: Map<String, Int>?,
        val bindLikes: Boolean,
        val hasLabels: Boolean,
    )

    private class SliceResult<T>(
        val hidden: HashSet<T> = HashSet(),
        val scores: HashMap<T, Double> = HashMap(),
        val labels: HashMap<T, List<String>> = HashMap(),
        val dedupKeys: HashMap<T, Any?>? = null,
        val dedupUnits: HashMap<T, Any?>? = null,
        val dedupStickyMargins: HashMap<T, Double>? = null,
    ) {
        fun toPolicyResult(eligible: List<T>, likes: Map<String, Int>?): PolicyResult<T> = PolicyResult(eligible, hidden, scores, labels, likes, dedupKeys, dedupUnits, dedupStickyMargins)
    }

    private fun prepareEvaluation(
        items: List<T>,
        rules: Rules,
        nowMillis: Long,
        likes: Map<String, Int>?,
    ): EvaluationContext<T> {
        val eligible = candidateEligible(items, rules, nowMillis)
        val needsFacts = rules.variables.any { it in BUCKET_FACT_VARIABLES }
        val bucketIndex = if (needsFacts) {
            BucketIndex(
                items = eligible,
                number = adapter.number,
                volume = adapter.volume,
                group = adapter.group,
                pages = adapter.pages,
                partial = adapter.isPartial,
            )
        } else {
            null
        }
        val needsSeriesBaselines = rules.variables.any { it in SERIES_BASELINE_VARIABLES && it != "groupChapters" }
        val seriesBaselines = if (needsSeriesBaselines) computeSeriesBaselines(eligible) else null
        val groupCounts = if ("groupChapters" in rules.variables) computeGroupCounts(eligible) else null
        return EvaluationContext(
            rules = rules,
            nowMillis = nowMillis,
            eligible = eligible,
            bucketIndex = bucketIndex,
            seriesBaselines = seriesBaselines,
            groupCounts = groupCounts,
            likes = likes,
            bindLikes = usesLikes(rules),
            hasLabels = rules.labels.isNotEmpty(),
        )
    }

    private fun evaluateSlice(context: EvaluationContext<T>, slice: List<T>): SliceResult<T> {
        val rules = context.rules
        val frame = rules.newFrame()
        val hidden = HashSet<T>()
        val scores = HashMap<T, Double>(slice.size)
        val labels = HashMap<T, List<String>>()
        val dedupKeys = if (rules.hasDedupPolicy) HashMap<T, Any?>() else null
        val dedupUnits = if (rules.hasDedupUnitRules) HashMap<T, Any?>() else null
        val dedupStickyMargins = if (rules.hasDedupStickyRules) HashMap<T, Double>() else null

        for (item in slice) {
            frame.clear()
            val bind = guardedBinder(frame, rules.variables)
            adapter.bindFields(item, bind)
            bind("ageDays", chapterAgeDays(context.nowMillis, adapter.uploadedAtMillis(item)))
            if (context.bindLikes) bind("likes", context.likes?.get(adapter.id(item)) ?: 0)
            context.bucketIndex?.let { bindFacts(it.facts(item), bind) }
            context.seriesBaselines?.let { bindSeriesBaselines(it, bind) }
            context.groupCounts?.let { counts ->
                bind("groupChapters", normalizedGroupKey(item)?.let(counts::get))
            }

            if (rules.hides(frame)) {
                hidden += item
            } else {
                scores[item] = rules.score(frame)
                if (context.hasLabels) labels[item] = rules.matchedLabels(frame)
                if (dedupKeys != null && rules.dedups(frame)) {
                    if (rules.hasDedupKeyRules) {
                        rules.dedupKey(frame)?.let { key -> dedupKeys[item] = key }
                    } else {
                        dedupKeys[item] = null
                    }
                }
                if (dedupUnits != null) {
                    rules.dedupUnit(frame)?.let { unit -> dedupUnits[item] = unit }
                }
                if (dedupStickyMargins != null) {
                    rules.dedupSticky(frame)?.let { margin -> dedupStickyMargins[item] = margin }
                }
            }
        }
        return SliceResult(hidden, scores, labels, dedupKeys, dedupUnits, dedupStickyMargins)
    }

    private fun mergeSlices(
        eligible: List<T>,
        slices: List<SliceResult<T>>,
        likes: Map<String, Int>?,
        hasDedupPolicy: Boolean,
        hasDedupUnits: Boolean,
        hasDedupSticky: Boolean,
    ): PolicyResult<T> {
        val hidden = HashSet<T>()
        val scores = HashMap<T, Double>(eligible.size)
        val labels = HashMap<T, List<String>>()
        val dedupKeys = if (hasDedupPolicy) HashMap<T, Any?>() else null
        val dedupUnits = if (hasDedupUnits) HashMap<T, Any?>() else null
        val dedupStickyMargins = if (hasDedupSticky) HashMap<T, Double>() else null
        for (slice in slices) {
            hidden.addAll(slice.hidden)
            scores.putAll(slice.scores)
            labels.putAll(slice.labels)
            if (dedupKeys != null && slice.dedupKeys != null) {
                dedupKeys.putAll(slice.dedupKeys)
            }
            if (dedupUnits != null && slice.dedupUnits != null) {
                dedupUnits.putAll(slice.dedupUnits)
            }
            if (dedupStickyMargins != null && slice.dedupStickyMargins != null) {
                dedupStickyMargins.putAll(slice.dedupStickyMargins)
            }
        }
        return PolicyResult(eligible, hidden, scores, labels, likes, dedupKeys, dedupUnits, dedupStickyMargins)
    }

    private fun normalizedGroupKey(item: T): String? = adapter.group(item)
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?.lowercase(Locale.ROOT)

    private fun computeGroupCounts(items: List<T>): Map<String, Int> {
        val counts = HashMap<String, Int>()
        for (item in items) {
            val key = normalizedGroupKey(item) ?: continue
            counts[key] = (counts[key] ?: 0) + 1
        }
        return counts
    }

    /** Filters items through the candidate rules, binding only candidate variables. */
    private fun candidateEligible(items: List<T>, rules: Rules, nowMillis: Long): List<T> {
        val frame = rules.newFrame()
        return items.filter { item ->
            frame.clear()
            val bind = guardedBinder(frame, rules.candidateVariables)
            adapter.bindFields(item, bind)
            bind("ageDays", chapterAgeDays(nowMillis, adapter.uploadedAtMillis(item)))
            rules.candidates(frame)
        }
    }

    private fun guardedBinder(frame: EvaluationFrame, allowed: Set<String>): (String, Any?) -> Unit = { name, value ->
        if (name in allowed) frame.set(name, value)
    }

    private fun bindFacts(facts: BucketFacts, bind: (String, Any?) -> Unit) {
        bind("isDecimal", facts.isDecimal)
        bind("parts", facts.parts)
        bind("fullExists", facts.fullExists)
        bind("fullSameGroup", facts.fullSameGroup)
        bind("fullExistsAnyVolume", facts.fullExistsAnyVolume)
        bind("fullPages", facts.fullPages)
        bind("decimalPagesSum", facts.decimalPagesSum)
        bind("isCleanBody", facts.isCleanBody)
        bind("bucketParts", facts.bucketParts)
        bind("bucketDecimalPagesSum", facts.bucketDecimalPagesSum)
        bind("fullSameGroupPages", facts.fullSameGroupPages)
        bind("sameNumberCount", facts.sameNumberCount)
        bind("sameNumberGroups", facts.sameNumberGroups)
        bind("hasPrevChapter", facts.hasPrevChapter)
        bind("hasNextChapter", facts.hasNextChapter)
    }

    private class SeriesBaselines(
        val chapterCount: Int,
        val medianPages: Double?,
        val medianWidth: Double?,
        val medianMbPerPage: Double?,
    )

    private fun computeSeriesBaselines(items: List<T>): SeriesBaselines {
        val pageCounts = ArrayList<Double>(items.size)
        val widths = ArrayList<Double>(items.size)
        val mbPerPages = ArrayList<Double>(items.size)
        for (item in items) {
            val pages = adapter.pages(item)?.takeIf { it > 0 }
            val size = adapter.sizeMb(item)?.takeIf { it > 0.0 }
            val width = adapter.widthPx(item)?.takeIf { it > 0 }
            if (pages != null) pageCounts.add(pages.toDouble())
            if (width != null) widths.add(width.toDouble())
            if (pages != null && size != null) mbPerPages.add(size / pages)
        }
        return SeriesBaselines(
            chapterCount = items.size,
            medianPages = medianOf(pageCounts),
            medianWidth = medianOf(widths),
            medianMbPerPage = medianOf(mbPerPages),
        )
    }

    private fun bindSeriesBaselines(baselines: SeriesBaselines, bind: (String, Any?) -> Unit) {
        bind("seriesChapterCount", baselines.chapterCount)
        bind("seriesMedianPages", baselines.medianPages)
        bind("seriesMedianWidth", baselines.medianWidth)
        bind("seriesMedianMbPerPage", baselines.medianMbPerPage)
    }

    private fun medianOf(values: MutableList<Double>): Double? {
        if (values.isEmpty()) return null
        values.sort()
        val middle = values.size / 2
        return if (values.size % 2 == 1) values[middle] else (values[middle - 1] + values[middle]) / 2.0
    }
}
