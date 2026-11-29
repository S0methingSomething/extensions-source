package keiyoushi.lib.selexpr

import java.util.IdentityHashMap
import java.util.Locale

internal class BucketExtras(
    val bucketParts: Int = 0,
    val fullSameGroupPages: Int? = null,
    val sameNumberCount: Int = 0,
    val sameNumberGroups: Int = 0,
    val hasPrevChapter: Boolean = false,
    val hasNextChapter: Boolean = false,
)

private val EMPTY_BUCKET_EXTRAS = BucketExtras()

/**
 * Facts about the whole-number chapter bucket that contains an upload.
 *
 * `fullExists` is volume-local. [fullExistsAnyVolume] also reports a matching
 * full chapter from another volume. Page totals are group-local and count each
 * decimal chapter number once.
 */
public class BucketFacts internal constructor(
    public val isDecimal: Boolean,
    public val parts: Int,
    public val fullExists: Boolean,
    public val fullSameGroup: Boolean,
    public val fullExistsAnyVolume: Boolean,
    public val fullPages: Int?,
    public val decimalPagesSum: Int,
    private val extras: BucketExtras = EMPTY_BUCKET_EXTRAS,
) {
    public val bucketParts: Int get() = extras.bucketParts
    public val fullSameGroupPages: Int? get() = extras.fullSameGroupPages
    public val sameNumberCount: Int get() = extras.sameNumberCount
    public val sameNumberGroups: Int get() = extras.sameNumberGroups
    public val hasPrevChapter: Boolean get() = extras.hasPrevChapter
    public val hasNextChapter: Boolean get() = extras.hasNextChapter

    /** Whether the group's decimal body conserves to the full chapter's page count. */
    public val isCleanBody: Boolean
        get() = parts > 0 &&
            fullPages != null &&
            decimalPagesSum >= 0.75 * fullPages &&
            decimalPagesSum <= 1.25 * fullPages
}

/**
 * O(N) index for facts shared by every upload in a chapter list.
 */
public class BucketIndex<T>(
    items: List<T>,
    private val number: (T) -> Double?,
    private val volume: (T) -> String?,
    private val group: (T) -> String?,
    private val pages: (T) -> Int?,
    private val partial: (T) -> Boolean,
) {
    private class LocalBucket(val id: Int) {
        var fullExists: Boolean = false
        var fullPages: Int? = null
        var distinctDecimals: HashSet<Double>? = null

        fun addDecimal(value: Double) {
            val decimals = distinctDecimals ?: HashSet<Double>().also { distinctDecimals = it }
            decimals.add(value)
        }
    }

    private class GroupBucket {
        var fullExists: Boolean = false
        var fullPages: Int? = null
        var decimalPagesSum: Int = 0
        var parts: Int = 0
        var firstDecimal: Double? = null
        var firstDecimalPages: Int = 0
        var additionalDecimals: HashMap<Double, Int>? = null

        fun addDecimal(value: Double, pageCount: Int) {
            val first = firstDecimal
            if (first == null) {
                firstDecimal = value
                firstDecimalPages = pageCount
                decimalPagesSum += pageCount
                parts++
                return
            }
            if (first == value) {
                if (pageCount > firstDecimalPages) {
                    decimalPagesSum += pageCount - firstDecimalPages
                    firstDecimalPages = pageCount
                }
                return
            }
            val decimals = additionalDecimals ?: HashMap<Double, Int>().also { additionalDecimals = it }
            val previousPages = decimals[value]
            if (previousPages == null || pageCount > previousPages) {
                if (previousPages == null) parts++
                decimals[value] = pageCount
                decimalPagesSum += pageCount - (previousPages ?: 0)
            }
        }
    }

    private class ExactNumberBucket {
        var uploadCount: Int = 0
        private var firstGroupId: Int? = null
        private var groupIds: HashSet<Int>? = null

        fun record(groupId: Int?) {
            uploadCount++
            if (groupId == null) return
            val first = firstGroupId
            if (first == null) {
                firstGroupId = groupId
            } else if (first != groupId) {
                val ids = groupIds ?: HashSet<Int>().also {
                    it.add(first)
                    groupIds = it
                }
                ids.add(groupId)
            }
        }

        val distinctGroups: Int
            get() = groupIds?.size ?: if (firstGroupId != null) 1 else 0
    }

    private data class ExactKey(val scopeKey: Long, val numberBits: Long)

    private class ItemMeta(
        val local: LocalBucket,
        val group: GroupBucket,
        val exact: ExactNumberBucket,
        val integerPart: Int,
        val isDecimal: Boolean,
        var fullExistsAnyVolume: Boolean,
        var hasPrevChapter: Boolean,
        var hasNextChapter: Boolean,
    )

    private val localBuckets = HashMap<Long, LocalBucket>(capacity(items.size))
    private val groupBuckets = HashMap<Long, GroupBucket>(capacity(items.size))
    private val exactBuckets = HashMap<ExactKey, ExactNumberBucket>(capacity(items.size))
    private val fullsByChapter = HashSet<Int>(capacity(items.size))
    private val bucketIntegers = HashSet<Int>(capacity(items.size))
    private val itemMeta = IdentityHashMap<T, ItemMeta>(items.size)

    init {
        val normalizedVolumes = HashMap<String, String>()
        val normalizedGroups = HashMap<String, String>()
        val volumeIds = HashMap<String, Int>()
        val groupIds = HashMap<String, Int>()
        var nextVolumeId = 1
        var nextGroupId = 1

        fun addUpload(item: T) {
            val chapterNumber = number(item) ?: return
            if (!chapterNumber.isFinite() || chapterNumber < 0.0) return
            val integerPart = chapterNumber.toInt()

            val volumeId = volume(item)?.let { raw ->
                val trimmed = raw.trim()
                if (trimmed.isEmpty()) {
                    null
                } else {
                    val normalized = normalizedVolumes.getOrPut(trimmed) { trimmed.lowercase(Locale.ROOT) }
                    volumeIds.getOrPut(normalized) { nextVolumeId++ }
                }
            }
            val groupId = group(item)?.let { raw ->
                val trimmed = raw.trim()
                if (trimmed.isEmpty()) {
                    null
                } else {
                    val normalized = normalizedGroups.getOrPut(trimmed) { trimmed.lowercase(Locale.ROOT) }
                    groupIds.getOrPut(normalized) { nextGroupId++ }
                }
            }

            val scopeKey = (volumeId?.toLong() ?: 0L) shl 32 or
                (integerPart.toLong() and 0xffff_ffffL)
            val local = localBuckets.getOrPut(scopeKey) { LocalBucket(localBuckets.size) }
            val groupKey = local.id.toLong() shl 32 or (groupId?.toLong() ?: 0L)
            val groupBucket = groupBuckets.getOrPut(groupKey) { GroupBucket() }
            val exactBucket = exactBuckets.getOrPut(ExactKey(scopeKey, chapterNumber.toBits())) { ExactNumberBucket() }
            exactBucket.record(groupId)
            bucketIntegers.add(integerPart)

            val isFull = chapterNumber == integerPart.toDouble() && !partial(item)
            val isDecimal = chapterNumber != integerPart.toDouble()

            if (isFull) {
                local.fullExists = true
                groupBucket.fullExists = true
                val pageCount = pages(item)
                if (pageCount != null) {
                    val currentFullPages = local.fullPages
                    if (currentFullPages == null || pageCount > currentFullPages) local.fullPages = pageCount
                    val currentGroupFullPages = groupBucket.fullPages
                    if (currentGroupFullPages == null || pageCount > currentGroupFullPages) groupBucket.fullPages = pageCount
                }
                fullsByChapter.add(integerPart)
            }
            if (isDecimal) {
                local.addDecimal(chapterNumber)
                groupBucket.addDecimal(chapterNumber, pages(item) ?: 0)
            }
            itemMeta[item] = ItemMeta(
                local = local,
                group = groupBucket,
                exact = exactBucket,
                integerPart = integerPart,
                isDecimal = isDecimal,
                fullExistsAnyVolume = false,
                hasPrevChapter = false,
                hasNextChapter = false,
            )
        }

        items.forEach { addUpload(it) }
        itemMeta.values.forEach { meta ->
            meta.fullExistsAnyVolume = meta.integerPart in fullsByChapter
            meta.hasPrevChapter = meta.integerPart - 1 in bucketIntegers
            meta.hasNextChapter = meta.integerPart + 1 in bucketIntegers
        }
    }

    public fun facts(item: T): BucketFacts {
        val meta = itemMeta[item] ?: return emptyFacts()
        return BucketFacts(
            isDecimal = meta.isDecimal,
            parts = meta.group.parts,
            fullExists = meta.local.fullExists,
            fullSameGroup = meta.group.fullExists,
            fullExistsAnyVolume = meta.fullExistsAnyVolume,
            fullPages = meta.local.fullPages,
            decimalPagesSum = meta.group.decimalPagesSum,
            extras = BucketExtras(
                bucketParts = meta.local.distinctDecimals?.size ?: 0,
                fullSameGroupPages = meta.group.fullPages,
                sameNumberCount = meta.exact.uploadCount,
                sameNumberGroups = meta.exact.distinctGroups,
                hasPrevChapter = meta.hasPrevChapter,
                hasNextChapter = meta.hasNextChapter,
            ),
        )
    }

    private fun emptyFacts() = BucketFacts(
        isDecimal = false,
        parts = 0,
        fullExists = false,
        fullSameGroup = false,
        fullExistsAnyVolume = false,
        fullPages = null,
        decimalPagesSum = 0,
    )

    private companion object {
        fun capacity(expectedSize: Int): Int = (expectedSize * 1.5).toInt().coerceAtLeast(16)
    }
}
